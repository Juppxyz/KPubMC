package xyz.jupp.minecraft.town;

import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.database.PlayerRepository;
import xyz.jupp.minecraft.economy.Taxes;
import xyz.jupp.minecraft.inventory.Items;
import xyz.jupp.minecraft.inventory.MainThread;
import xyz.jupp.minecraft.utils.Tasks;
import xyz.jupp.minecraft.utils.Text;

import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The counter of a town shop, three rows: account / about / close, today's offers, a word with the keeper.
 * A click buys one bundle; the booking runs on a worker ({@link TownRepository#buy}), the item is handed out on the
 * main thread afterwards, and a purchase whose item cannot be handed out any more is undone.
 */
public final class TownShopView implements InventoryHolder {

    private static final int SIZE = 27;
    private static final int SLOT_BALANCE = 0;
    private static final int SLOT_INFO = 4;
    private static final int SLOT_CLOSE = 8;
    private static final int SLOT_TALK = 22;
    // where one, two or three offers sit in the middle row
    private static final int[][] OFFER_SLOTS = {{13}, {12, 14}, {11, 13, 15}};
    // clicks right after a booking or a new layout are ignored (double clicks, scroll mods)
    private static final long CLICK_COOLDOWN_MILLIS = 300;

    private final Resident keeper;
    private final Shop shop;
    private final Inventory inventory;
    private LocalDate day;
    private List<Offer> offers;
    private Map<String, Integer> bought;
    // net and tax per offer as the counter shows them: that is what a click agrees to
    private final Map<String, int[]> shown = new java.util.HashMap<>();
    private int balance;
    private boolean busy;
    private long ignoreClicksUntil;

    private TownShopView(Resident keeper, Shop shop, LocalDate day, Map<String, Integer> bought, int balance) {
        this.keeper = keeper;
        this.shop = shop;
        this.day = day;
        this.offers = shop.picks(day);
        this.bought = bought;
        this.balance = balance;
        this.inventory = Bukkit.createInventory(this, SIZE, Text.section(keeper.color() + "§l" + keeper.name() + " §8» §7" + shop.title()));
    }

    @Override
    public @NotNull Inventory getInventory() {
        return inventory;
    }

    private record State(LocalDate day, Map<String, Integer> bought, int balance) {}


    /* open / render (main thread) */

    /** Whether the player has this keeper's counter open (main thread). */
    static boolean openWith(@NotNull Player player, @NotNull Resident keeper) {
        return player.getOpenInventory().getTopInventory().getHolder(false) instanceof TownShopView view && view.keeper == keeper;
    }

    /** Closing time: shuts the counter for everyone who has it open with this keeper (main thread). */
    static void closeFor(@NotNull Resident keeper) {
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (!openWith(player, keeper)) continue;
            player.closeInventory();
            player.sendMessage(keeper.prefix() + "Feierabend! Morgen früh ist wieder offen.");
        }
    }

    public static void open(@NotNull Player player, @NotNull Resident keeper) {
        Shop shop = Shops.get(keeper.shop());
        if (shop == null) return;
        if (TownNpcs.offDuty(keeper)) {
            // after closing time a keeper only talks
            Talk.speak(player, keeper, null);
            return;
        }
        if (TownRepository.closed()) {
            player.sendMessage(keeper.prefix() + "Heute bleibt der Laden zu. Komm ein andermal wieder.");
            player.playSound(player.getLocation(), Sound.ENTITY_VILLAGER_NO, 1f, 1f);
            return;
        }
        UUID uuid = player.getUniqueId();
        Tasks.supplyAsync(() -> new State(Shop.day(), TownRepository.boughtToday(uuid, shop), PlayerRepository.getMoney(uuid)), state -> {
            if (!player.isOnline() || TownNpcs.offDuty(keeper)) return;
            TownShopView view = new TownShopView(keeper, shop, state.day(), state.bought(), state.balance());
            view.render();
            player.openInventory(view.inventory);
            player.playSound(player.getLocation(), Sound.ENTITY_VILLAGER_TRADE, 1f, 1f);
            Talk.quip(player, keeper, TownTexts.Kind.SHOP);
        });
    }

    // other counters of the same shop show the new stock
    private static void refreshOthers(Shop shop, TownShopView except) {
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (player.getOpenInventory().getTopInventory().getHolder(false) instanceof TownShopView view
                    && view != except && view.shop == shop) {
                view.render();
            }
        }
    }

    private void done() {
        busy = false;
        ignoreClicksUntil = System.currentTimeMillis() + CLICK_COOLDOWN_MILLIS;
    }

    private void render() {
        ItemStack frame = Items.pane(Material.BLACK_STAINED_GLASS_PANE);
        for (int slot = 0; slot < SIZE; slot++) inventory.setItem(slot, frame);

        inventory.setItem(SLOT_BALANCE, Items.named(Material.GOLD_NUGGET, "§fDein Konto: " + Main.getCurrencyName(balance), List.of()));
        List<String> about = new ArrayList<>(shop.about());
        about.add("");
        about.add("§7Jeden Tag andere Ware, und nur so viel,");
        about.add("§7wie da ist: für alle zusammen.");
        about.add("§7Neue Ware in §f" + duration(Shop.untilRotation()));
        inventory.setItem(SLOT_INFO, Items.named(shop.icon(), keeper.color() + shop.title(), about));
        inventory.setItem(SLOT_CLOSE, Items.named(Material.BARRIER, "§cSchließen", List.of()));
        inventory.setItem(SLOT_TALK, Items.named(Material.WRITABLE_BOOK, "§ePlaudern",
                List.of("§7Auf ein Wort mit " + keeper.name() + ".", "§7Geht auch mit Schleichen + Rechtsklick.")));

        if (offers.isEmpty()) return;
        int[] slots = OFFER_SLOTS[Math.min(offers.size(), OFFER_SLOTS.length) - 1];
        for (int i = 0; i < slots.length; i++) inventory.setItem(slots[i], offerItem(offers.get(i)));
    }

    private ItemStack offerItem(Offer offer) {
        int net = offer.net();
        int tax = offer.taxOn(net);
        shown.put(offer.key(), new int[]{net, tax});
        int left = Math.max(0, offer.stock() - TownRepository.soldToday(shop, offer));
        int mine = Math.max(0, offer.perPlayer() - bought.getOrDefault(offer.key(), 0));

        List<String> lines = new ArrayList<>();
        lines.add("");
        if (offer.tax() == null) {
            lines.add("§7Preis: §f" + net + " Schilling §8· §asteuerfrei");
        } else {
            lines.add("§7Preis: §f" + net + " Schilling §7+ " + tax + " Steuer §7(" + percent(Taxes.rate(offer.tax())) + ")");
            lines.add("§7Zusammen: " + Main.getCurrencyName(net + tax));
        }
        lines.add("§7Heute noch da: §f" + left + " §7von " + offer.stock());
        lines.add("§7Für dich heute: §fnoch " + mine + " §7von " + offer.perPlayer());
        lines.add("");
        if (left == 0) {
            lines.add("§cAusverkauft. Morgen gibt es neue Ware.");
        } else if (mine == 0) {
            lines.add("§cHeute hast du genug davon.");
        } else if (balance < net + tax) {
            lines.add("§cDafür fehlen dir Schilling.");
        } else {
            lines.add("§e» Linksklick: kaufen");
        }

        ItemStack shown = offer.stack();
        ItemMeta meta = shown.getItemMeta();
        List<Component> lore = meta.lore() == null ? new ArrayList<>() : new ArrayList<>(meta.lore());
        lore.addAll(Text.lore(lines));
        meta.lore(lore);
        shown.setItemMeta(meta);
        return shown;
    }

    private static String percent(double rate) {
        return Math.round(rate * 100) + "%";
    }

    private static String duration(Duration duration) {
        long minutes = Math.max(1, duration.toMinutes());
        return minutes >= 60 ? minutes / 60 + " Std " + minutes % 60 + " Min" : minutes + " Min";
    }


    /* clicks (main thread) */

    public void handleClick(@NotNull InventoryClickEvent event, @NotNull Player player) {
        event.setCancelled(true);
        if (event.getClickedInventory() != inventory || busy) return;
        if (System.currentTimeMillis() < ignoreClicksUntil) return;
        if (TownNpcs.offDuty(keeper)) {
            Tasks.sync(player::closeInventory);
            return;
        }
        // only a plain left click: no shift, double, number key, drop or swap clicks
        if (event.getClick() != ClickType.LEFT) return;
        int slot = event.getRawSlot();

        if (slot == SLOT_CLOSE) {
            Tasks.sync(player::closeInventory);
        } else if (slot == SLOT_TALK) {
            Tasks.sync(() -> {
                player.closeInventory();
                Talk.speak(player, keeper, null);
            });
        } else {
            Offer offer = offerAt(slot);
            if (offer != null) buy(player, offer);
        }
    }

    private @Nullable Offer offerAt(int slot) {
        if (offers.isEmpty()) return null;
        int[] slots = OFFER_SLOTS[Math.min(offers.size(), OFFER_SLOTS.length) - 1];
        for (int i = 0; i < slots.length; i++) {
            if (slots[i] == slot) return offers.get(i);
        }
        return null;
    }

    private void buy(Player player, Offer offer) {
        // the counter stayed open over midnight: yesterday's ware is gone
        if (!Shop.day().equals(day)) {
            newDay(player);
            return;
        }
        int[] price = shown.get(offer.key());
        if (price == null) return;
        // what the counter already knows needs no booking attempt (the booking itself checks all of it again); the
        // balance is not among it: money may have come in since the counter was opened
        if (TownRepository.soldToday(shop, offer) >= offer.stock()) {
            fail(player, "§fDas ist für heute ausverkauft. Morgen gibt es neue Ware.");
            return;
        }
        if (bought.getOrDefault(offer.key(), 0) >= offer.perPlayer()) {
            fail(player, "§fDavon gibt es für dich heute nichts mehr §7(höchstens " + offer.perPlayer() + " am Tag)§f.");
            return;
        }
        if (!fits(player, offer.item())) {
            fail(player, "§fDafür ist in deinem Inventar nicht genug Platz.");
            return;
        }
        UUID uuid = player.getUniqueId();
        LocalDate bookedDay = day;
        busy = true;
        Tasks.async(() -> {
            TownRepository.Result result;
            try {
                result = TownRepository.buy(uuid, shop, offer, bookedDay, price[0], price[1]);
            } catch (RuntimeException e) {
                Main.getInstance().getSLF4JLogger().warn("Town shop {}: purchase of {} failed: {}", shop.key(), player.getName(), e.toString());
                MainThread.run(() -> {
                    done();
                    fail(player, "§f" + keeper.name() + " ist gerade nicht bei der Sache, bitte versuche es gleich nochmal.");
                });
                return;
            }
            boolean ok = result.outcome() == TownRepository.Outcome.OK;
            Integer money = moneyOrNull(uuid);
            Runnable onMain = () -> {
                done();
                balance = money != null ? money : balance - (ok ? result.total() : 0);
                switch (result.outcome()) {
                    case OK -> {
                        bought.merge(offer.key(), 1, Integer::sum);
                        deliver(uuid, offer, bookedDay, result);
                    }
                    case INSUFFICIENT_FUNDS -> fail(player, "§fDafür fehlen dir Schilling §7(benötigt: " + result.total() + ")§f.");
                    case SOLD_OUT -> fail(player, "§fDas ist für heute ausverkauft. Morgen gibt es neue Ware.");
                    case PLAYER_LIMIT -> fail(player, "§fDavon gibt es für dich heute nichts mehr §7(höchstens " + offer.perPlayer() + " am Tag)§f.");
                    case PRICE_CHANGED -> fail(player, "§fDer Preis hat sich gerade geändert, bitte prüfe den neuen Preis.");
                    case CLOSED -> {
                        fail(player, "§fDer Laden hat gerade geschlossen.");
                        player.closeInventory();
                        return;
                    }
                    case STALE -> {
                        newDay(player);
                        return;
                    }
                }
                render();
                refreshOthers(shop, this);
            };
            // the server is stopping and the item can no longer be handed out: the booking is undone right here
            if (!MainThread.run(onMain) && ok) refund(uuid, offer, bookedDay, result);
        });
    }

    // main thread: the day changed while the counter was open
    private void newDay(Player player) {
        done();
        day = Shop.day();
        offers = shop.picks(day);
        bought = new java.util.HashMap<>();
        render();
        player.sendMessage(keeper.prefix() + "Neuer Tag, neue Ware. Schau dich um.");
        player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 1f, 1.4f);
    }

    // main thread: the goods go to the player who is online now (the Player object from before a logout is stale)
    private void deliver(UUID uuid, Offer offer, LocalDate bookedDay, TownRepository.Result result) {
        Player online = Bukkit.getPlayer(uuid);
        if (online == null) {
            Tasks.asyncOrNow(() -> refund(uuid, offer, bookedDay, result));
            return;
        }
        online.getInventory().addItem(offer.stack()).values()
                .forEach(rest -> online.getWorld().dropItemNaturally(online.getLocation(), rest));
        String taxNote = result.tax() > 0 ? " §7(davon " + result.tax() + " Steuer)" : "";
        online.sendMessage(Main.getChatPrefix() + "§fGekauft: §e" + offer.counted() + " §ffür " + Main.getCurrencyName(result.total()) + taxNote);
        online.playSound(online.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 1f, 1.2f);
        Talk.quip(online, keeper, TownTexts.Kind.THANKS);
    }

    // worker thread (or the main thread at shutdown)
    private void refund(UUID uuid, Offer offer, LocalDate bookedDay, TownRepository.Result result) {
        try {
            TownRepository.refund(uuid, shop, offer, bookedDay, result.net(), result.tax());
        } catch (RuntimeException e) {
            Main.getInstance().getSLF4JLogger().error("Town shop {}: {} paid {} for {} but got neither the item nor the money back",
                    shop.key(), uuid, result.total(), offer.key(), e);
        }
    }

    private static @Nullable Integer moneyOrNull(UUID uuid) {
        try {
            return PlayerRepository.getMoney(uuid);
        } catch (RuntimeException e) {
            return null;
        }
    }

    // room for the whole bundle: free slots and stacks of the same item that are not full
    static boolean fits(Player player, ItemStack item) {
        int need = item.getAmount();
        int maxStack = item.getMaxStackSize();
        for (ItemStack stack : player.getInventory().getStorageContents()) {
            if (stack == null || stack.getType().isAir()) {
                need -= maxStack;
            } else if (stack.isSimilar(item)) {
                need -= Math.max(0, maxStack - stack.getAmount());
            }
            if (need <= 0) return true;
        }
        return false;
    }

    private static void fail(Player player, String message) {
        player.sendMessage(Main.getChatPrefix() + message);
        player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_BASS, 2f, 2f);
    }

}

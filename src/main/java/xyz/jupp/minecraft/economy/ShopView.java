package xyz.jupp.minecraft.economy;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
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
import xyz.jupp.minecraft.utils.PlayerSaves;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.config.ConfigManager;
import xyz.jupp.minecraft.database.PlayerRepository;
import xyz.jupp.minecraft.inventory.MainThread;
import xyz.jupp.minecraft.utils.Tasks;
import org.bukkit.plugin.IllegalPluginAccessException;
import xyz.jupp.minecraft.utils.Text;

import java.time.Duration;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * The shop GUI of the "Händler".
 * <p>
 * Overview: one tab per category in the top row (the active one is marked below and named in the title), the goods in
 * the middle. A click on a good only opens its detail page; buying and selling happen there with explicit quantity
 * buttons, so stray clicks (e.g. from scroll mods) in the overview can never buy anything.
 * All state lives in this holder and is only used on the main thread.
 */
public final class ShopView implements InventoryHolder {

    public enum Tab {
        DAILY("§6Tagesangebote", Material.SUNFLOWER, null),
        FARMING(Category.FARMING),
        BLOCKS(Category.BLOCKS),
        ORES(Category.ORES),
        FOOD(Category.FOOD),
        MISC(Category.MISC),
        SERVICES("§dEffekte & Dienste", Material.BREWING_STAND, null),
        INFO("§fSo funktioniert's", Material.BOOK, null);

        private final String label;
        private final Material icon;
        private final @Nullable Category category;

        Tab(Category category) {
            this(category.label(), category.icon(), category);
        }

        Tab(String label, Material icon, @Nullable Category category) {
            this.label = label;
            this.icon = icon;
            this.category = category;
        }
    }

    private enum Page { OVERVIEW, DETAIL, RANDOM, SERVICE }

    private record Action(boolean buy, int bundles) {}

    private static final int SIZE = 54;
    private static final int SLOT_CLOSE = 8;
    private static final int MARKER_ROW = 9;
    private static final int CONTENT_START = 18;
    private static final int CONTENT_SIZE = 27;
    private static final int SLOT_PREVIOUS = 45;
    private static final int SLOT_EMERGENCY = 46;
    private static final int SLOT_RANDOM = 47;
    private static final int SLOT_BALANCE = 49;
    private static final int SLOT_TREASURY = 51;
    private static final int SLOT_NEXT = 53;
    // detail page
    private static final int SLOT_BACK = 0;
    private static final int SLOT_GOOD = 4;
    private static final int SLOT_BUY_LABEL = 18;
    private static final int SLOT_SELL_LABEL = 27;
    // one centred button, or up to three: 1 Paket, 1 Stack, Max
    private static final int[] BUY_SLOTS = {21, 22, 23};
    private static final int[] SELL_SLOTS = {30, 32};
    private static final int CENTER_BUY_SLOT = 22;
    private static final int CENTER_SELL_SLOT = 31;
    // changed behaviour: for years spawn eggs could change spawners, now they cannot (see AntiBugListener)
    private static final String SPAWN_EGG_WARNING = "§c⚠ Kann keine Spawner umstellen!";

    // clicks right after a re-render are ignored (double clicks, scroll mods)
    private static final long CLICK_COOLDOWN_MILLIS = 300;

    private final Player viewer;
    private final Map<Integer, Material> contentSlots = new HashMap<>();
    private final Map<Integer, String> serviceSlots = new HashMap<>();
    private final Map<Integer, Action> actions = new HashMap<>();
    private Inventory inventory;
    private Tab tab = Tab.DAILY;
    private int page;
    private Page view = Page.OVERVIEW;
    private @Nullable Material detail;
    private @Nullable String service;
    private int balance;
    private boolean busy;
    private long ignoreClicksUntil;

    private ShopView(Player viewer, int balance) {
        this.viewer = viewer;
        this.balance = balance;
    }

    @Override
    public @NotNull Inventory getInventory() {
        return inventory;
    }


    /* open / refresh (main thread) */

    public static void open(@NotNull Player player) {
        Tasks.supplyAsync(() -> PlayerRepository.getMoney(player), money -> {
            if (!player.isOnline()) return;
            ShopView shop = new ShopView(player, money);
            shop.reopen();
            player.playSound(player.getLocation(), Sound.BLOCK_SHULKER_BOX_OPEN, 2f, 2f);
        });
    }

    // a booking came back: free for the next click after a moment (the second click of a double click would book twice)
    private void done() {
        busy = false;
        ignoreClicksUntil = System.currentTimeMillis() + CLICK_COOLDOWN_MILLIS;
    }

    private static boolean refreshQueued;

    /**
     * Main thread: re-renders every open shop in place, e.g. after a trade or a price decay; Hondo shows the same
     * prices. Trades in the same tick share one redraw on the next tick. A redraw locks the clicks for a moment only
     * where the page changed: a click aimed at the old price must not book the new one.
     */
    public static void refreshAll() {
        if (refreshQueued) return;
        refreshQueued = true;
        try {
            Tasks.sync(ShopView::refreshNow);
        } catch (IllegalPluginAccessException e) {
            // server stop: nothing to redraw any more
            refreshQueued = false;
        }
    }

    private static void refreshNow() {
        refreshQueued = false;
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (player.getOpenInventory().getTopInventory().getHolder(false) instanceof ShopView shop) shop.redraw();
        }
        HondoView.refreshAll();
    }

    // a redraw for new prices: another player's trade of another good must not swallow this player's clicks; the
    // overview only opens pages, so a redraw there never locks
    private void redraw() {
        if (view == Page.OVERVIEW) {
            render(false);
            return;
        }
        ItemStack[] before = snapshot(inventory);
        render(false);
        if (!Arrays.equals(before, snapshot(inventory))) ignoreClicksUntil = System.currentTimeMillis() + CLICK_COOLDOWN_MILLIS;
    }

    /** Copies of what an inventory shows, to tell whether a redraw changed anything. */
    static ItemStack[] snapshot(@NotNull Inventory inventory) {
        ItemStack[] contents = inventory.getContents();
        for (int i = 0; i < contents.length; i++) {
            if (contents[i] != null) contents[i] = contents[i].clone();
        }
        return contents;
    }

    // a new window, because the title (current tab or good) cannot be changed on an open inventory
    private void reopen() {
        inventory = Bukkit.createInventory(this, SIZE, title());
        render();
        viewer.openInventory(inventory);
    }

    private Component title() {
        Component prefix = Text.section("§8§lHändler §8» ");
        return switch (view) {
            case OVERVIEW -> prefix.append(Text.section(tab.label));
            case RANDOM -> prefix.append(Text.section("§5Zufall"));
            case SERVICE -> {
                ServiceOffer offer = service == null ? null : Services.get(service);
                yield offer == null ? prefix : prefix.append(Services.name(offer));
            }
            case DETAIL -> {
                MarketItem item = detail == null ? null : Market.get(detail);
                yield item == null ? prefix : prefix.append(name(item));
            }
        };
    }

    private void render() {
        render(true);
    }

    // lockClicks: a click right after a new layout would hit the wrong button; a price refresh keeps the layout
    private void render(boolean lockClicks) {
        inventory.clear();
        contentSlots.clear();
        serviceSlots.clear();
        actions.clear();
        if (lockClicks) ignoreClicksUntil = System.currentTimeMillis() + CLICK_COOLDOWN_MILLIS;
        ItemStack frame = pane(Material.BLACK_STAINED_GLASS_PANE);
        for (int slot = 0; slot < SIZE; slot++) inventory.setItem(slot, frame);

        switch (view) {
            case OVERVIEW -> renderOverview();
            case DETAIL -> renderDetail();
            case RANDOM -> renderRandom();
            case SERVICE -> renderService();
        }

        inventory.setItem(SLOT_BALANCE, named(Material.GOLD_NUGGET, "§fDein Konto: " + Main.getCurrencyName(balance), List.of()));
        if (Bankruptcy.isBroke()) {
            inventory.setItem(SLOT_TREASURY, named(Material.REDSTONE_BLOCK, "§4§lStaatspleite!", List.of(
                    "§cDie Steuern sind erhöht.",
                    "§7Mehr Rabatt auf Tagesangebote,",
                    "§7Notverkauf unten links,",
                    "§7Staatsanleihen bei Basil.",
                    "§7/staatskasse")));
            List<Component> sale = new ArrayList<>();
            sale.add(Text.of("§7Der Staat verkauft heute günstiger:"));
            sale.addAll(EmergencySaleView.summary());
            sale.add(Component.empty());
            sale.add(Text.of("§e» Klicken zum Kaufen"));
            ItemStack bell = named(Material.BELL, "§4§lNotverkauf", List.of());
            ItemMeta bellMeta = bell.getItemMeta();
            bellMeta.lore(sale);
            bell.setItemMeta(bellMeta);
            inventory.setItem(SLOT_EMERGENCY, bell);
        } else {
            inventory.setItem(SLOT_TREASURY, named(Material.GOLD_BLOCK, "§6Staatskasse: " + Main.getCurrencyName((int) Math.min(Integer.MAX_VALUE, Treasury.balance())),
                    List.of("§7Hier landen alle Steuern.",
                            "§7Steuern gerade: " + Economy.levelWord(),
                            "§7/staatskasse")));
        }
    }


    /* overview */

    private void renderOverview() {
        Tab[] tabs = Tab.values();
        for (int i = 0; i < tabs.length; i++) inventory.setItem(i, tabItem(tabs[i]));
        inventory.setItem(SLOT_CLOSE, named(Material.BARRIER, "§cSchließen", List.of()));
        inventory.setItem(MARKER_ROW + tab.ordinal(), named(Material.LIME_STAINED_GLASS_PANE, "§a▲ " + tab.label, List.of("§7Aktuelle Kategorie")));

        if (tab == Tab.INFO) {
            renderInfo();
            return;
        }
        if (tab == Tab.SERVICES) {
            renderServiceOverview();
            return;
        }
        List<MarketItem> goods = goods(tab);
        int pages = Math.max(1, (goods.size() + CONTENT_SIZE - 1) / CONTENT_SIZE);
        page = Math.min(page, pages - 1);
        List<MarketItem> shown = goods.subList(page * CONTENT_SIZE, Math.min(goods.size(), (page + 1) * CONTENT_SIZE));
        for (int slot = CONTENT_START; slot < CONTENT_START + CONTENT_SIZE; slot++) inventory.setItem(slot, null);
        // the offers of the day stand in the middle of the window, a category fills its rows from the left
        int[] centred = tab == Tab.DAILY ? centred(shown.size()) : null;
        for (int i = 0; i < shown.size(); i++) {
            int slot = centred == null ? CONTENT_START + i : centred[i];
            inventory.setItem(slot, overviewItem(shown.get(i)));
            contentSlots.put(slot, shown.get(i).material());
        }
        if (goods.isEmpty()) inventory.setItem(31, named(Material.BARRIER, "§7Hier gibt es gerade nichts.", List.of()));

        if (page > 0) inventory.setItem(SLOT_PREVIOUS, named(Material.ARROW, "§f◀ Vorherige Seite", List.of("§7Seite " + page + " von " + pages)));
        if (page < pages - 1) inventory.setItem(SLOT_NEXT, named(Material.ARROW, "§fNächste Seite ▶", List.of("§7Seite " + (page + 2) + " von " + pages)));
        if (tab == Tab.DAILY && Market.randomItemPrice() > 0) {
            inventory.setItem(SLOT_RANDOM, named(Material.EXPERIENCE_BOTTLE, "§5§oZufall", List.of("§7Ein zufälliges Tagesangebot,", "§7günstiger als im Schnitt.", "§7Ein Versuch pro Tag.", "", "§e» Klicken für Details")));
        }
    }

    /**
     * The slots for a few goods that stand in the middle of the content rows: as few rows as it takes, as even as they
     * get, each one centred. An even number leaves the middle column free, so both halves are the same. One row is the
     * middle one of the three, two rows are the upper two.
     */
    static int[] centred(int count) {
        int rows = count <= 9 ? 1 : count <= 18 ? 2 : 3;
        int[] slots = new int[count];
        int next = 0;
        for (int row = 0; row < rows; row++) {
            int inRow = count / rows + (row < count % rows ? 1 : 0);
            int first = CONTENT_START + 9 * (rows == 1 ? 1 : row);
            for (int i = 0; i < inRow; i++) {
                int column = inRow % 2 == 1 ? (9 - inRow) / 2 + i : i < inRow / 2 ? 4 - inRow / 2 + i : 5 + i - inRow / 2;
                slots[next++] = first + column;
            }
        }
        return slots;
    }

    private static List<MarketItem> goods(Tab tab) {
        List<MarketItem> goods = tab == Tab.DAILY ? Market.dailyOffers() : Market.category(tab.category);
        return goods.stream().filter(item -> item.material().isItem()).toList();
    }

    private ItemStack tabItem(Tab candidate) {
        boolean selected = candidate == tab;
        List<String> lore = new ArrayList<>();
        switch (candidate) {
            case INFO -> lore.add("§7Preise und Steuern erklärt");
            case SERVICES -> {
                lore.add("§7Tränke-Effekte und Dienste");
                lore.add("§7" + Services.all().size() + " Angebote");
            }
            default -> {
                lore.add("§7Kategorie");
                lore.add("§7" + goods(candidate).size() + " Items");
            }
        }
        lore.add("");
        lore.add(selected ? "§a✔ Geöffnet" : "§e» Klicken zum Öffnen");
        ItemStack item = named(candidate.icon, (selected ? "§a§l" : "§f§l") + Text.strip(candidate.label), lore);
        ItemMeta meta = item.getItemMeta();
        meta.setEnchantmentGlintOverride(selected);
        item.setItemMeta(meta);
        return item;
    }

    private ItemStack overviewItem(MarketItem item) {
        ItemStack stack = displayStack(item);
        ItemMeta meta = stack.getItemMeta();
        List<String> lore = new ArrayList<>(priceLines(item));
        lore.add("");
        lore.add("§e» Klicken zum Kaufen/Verkaufen");
        meta.lore(Text.lore(lore));
        stack.setItemMeta(meta);
        return stack;
    }

    private List<String> priceLines(MarketItem item) {
        boolean daily = isDailyPrice(item);
        List<String> lore = new ArrayList<>();
        if (item.amount() > 1) lore.add("§7Paket: §f" + item.amount() + " Stück");
        if (item.buyable()) {
            int net = item.buyTotal(1, daily ? Market.dailyDiscount() : 0);
            int tax = Taxes.taxOn(net, item.taxClass());
            lore.add("§7Kaufen: " + Main.getCurrencyName(net + tax) + " §7(inkl. " + tax + " Steuer)");
        } else {
            lore.add("§7Kaufen: §7nicht hier" + (item.description() != null ? " §7(" + item.description() + ")" : ""));
        }
        lore.add(!item.sellable() || item.sellPriceAt(0) == 0 ? "§7Verkaufen: §7wird nicht angekauft"
                : item.saturated() ? "§7Verkaufen: §cgesättigt §7" + saturatedText(item)
                : "§7Verkaufen: " + Main.getCurrencyName(item.sellPrice()));
        if (item.sellable() && item.sellDecay() > 1 && item.sellPriceAt(0) > 0) lore.add("§7Farm-Ware: der Ankauf fällt schneller");
        String trend = trendLine(item);
        if (trend != null) lore.add(trend);
        if (daily && item.buyable()) lore.add("§6★ Tagesangebot §a-" + percent(Market.dailyDiscount()));
        if (isSpawnEgg(item.material())) {
            lore.add(SPAWN_EGG_WARNING);
        } else if (item.buyable() && item.description() != null && !item.description().isBlank()) {
            lore.add("§7§o" + item.description());
        }
        return lore;
    }

    private boolean isDailyPrice(MarketItem item) {
        return (view == Page.OVERVIEW ? tab == Tab.DAILY : Market.isDailyOffer(item.material())) && Market.isDailyOffer(item.material());
    }

    // only when the price is noticeably off its usual level
    private static @Nullable String trendLine(MarketItem item) {
        double trend = item.trend();
        if (trend >= 0.05) return "§c▲ gerade teurer als sonst";
        if (trend <= -0.05) return "§a▼ gerade günstiger als sonst";
        return null;
    }

    private void renderInfo() {
        inventory.setItem(20, named(Material.WRITABLE_BOOK, "§ePreise", List.of(
                "§7Was oft gekauft wird, wird teurer.",
                "§7Was oft verkauft wird, wird billiger,",
                "§7Farm-Waren noch schneller.",
                "§7Nach ein paar Stunden pendeln sich",
                "§7die Preise wieder ein.")));

        List<String> taxes = new ArrayList<>(List.of(
                "§7Beim Kaufen zahlst du Steuern:",
                "§7  Essen & Farm-Sachen: §a" + percent(Taxes.rate(TaxClass.BASIC)),
                "§7  Normale Waren: §a" + percent(Taxes.rate(TaxClass.STANDARD)),
                "§7  Seltenes & Luxus: §a" + percent(Taxes.rate(TaxClass.LUXURY)),
                "§7Beim Sterben: §a" + percent(Taxes.deathRate()) + " §7deines Geldes §7(über 250)",
                "§7Beim Nether-Portal: je mehr Geld",
                "§7du hast, desto mehr §7(bis " + percent(Taxes.topNetherRate()) + ")",
                "",
                "§7Steuern gerade: " + Economy.levelWord(),
                "§7Ist viel Geld im Umlauf, steigen sie etwas,",
                "§7sonst sinken sie wieder."));
        inventory.setItem(22, named(Material.PAPER, "§cSteuern", taxes));

        ZonedDateTime now = ZonedDateTime.now(Market.ZONE);
        Duration untilReset = Duration.between(now, LocalDate.now(Market.ZONE).plusDays(1).atStartOfDay(Market.ZONE));
        inventory.setItem(24, named(Material.CLOCK, "§6Tagesangebote", List.of(
                "§7Jeden Tag um 0 Uhr neu, mit Rabatt.",
                "§7Neue Angebote in: §f" + untilReset.toHours() + " h " + untilReset.toMinutesPart() + " min")));

        inventory.setItem(31, named(Material.GOLD_BLOCK, "§6Staatskasse", List.of(
                "§7Alle Steuern landen hier.",
                "§7Stand: " + Main.getCurrencyName((int) Math.min(Integer.MAX_VALUE, Treasury.balance())),
                "§7/staatskasse")));
    }


    /* detail page of one good */

    private void renderDetail() {
        MarketItem item = detail == null ? null : Market.get(detail);
        inventory.setItem(SLOT_BACK, named(Material.ARROW, "§f◀ Zurück", List.of("§7zu " + tab.label)));
        if (item == null || !item.enabled()) {
            inventory.setItem(22, named(Material.BARRIER, "§7Dieses Item gibt es gerade nicht.", List.of()));
            return;
        }

        int owned = countPlain(viewer, item.material());
        ItemStack good = displayStack(item);
        ItemMeta meta = good.getItemMeta();
        List<String> lore = new ArrayList<>(priceLines(item));
        lore.add("§7Im Inventar: §f" + owned + " Stück");
        if (item.buyable()) lore.add("§7Höchstens " + Market.hourlyLimitItems(item) + " Stück pro Stunde kaufen");
        meta.lore(Text.lore(lore));
        good.setItemMeta(meta);
        inventory.setItem(SLOT_GOOD, good);

        // buy row
        inventory.setItem(SLOT_BUY_LABEL, item.buyable()
                ? named(Material.LIME_CONCRETE, "§a§lKaufen", List.of())
                : named(Material.GRAY_CONCRETE, "§7§lKaufen", List.of()));
        if (!item.buyable()) {
            inventory.setItem(CENTER_BUY_SLOT, named(Material.GRAY_STAINED_GLASS_PANE, "§7Hier nicht kaufbar",
                    item.description() != null ? List.of("§7" + item.description()) : List.of()));
        } else {
            List<BuyOption> options = buyOptions(item);
            if (options.isEmpty()) {
                inventory.setItem(CENTER_BUY_SLOT, named(Material.GRAY_STAINED_GLASS_PANE, "§7Kein Platz im Inventar", List.of()));
            }
            double discount = isDailyPrice(item) ? Market.dailyDiscount() : 0;
            int[] slots = options.size() == 1 ? new int[]{CENTER_BUY_SLOT} : BUY_SLOTS;
            for (int i = 0; i < options.size(); i++) {
                BuyOption option = options.get(i);
                int quantity = option.bundles() * item.amount();
                int net = item.buyTotal(option.bundles(), discount);
                int tax = Taxes.taxOn(net, item.taxClass());
                List<String> buttonLore = new ArrayList<>();
                buttonLore.add("§7Preis: " + Main.getCurrencyName(net + tax) + " §7(inkl. " + tax + " Steuer)");
                if (net + tax > balance) buttonLore.add("§cDir fehlen " + (net + tax - balance) + " Schilling");
                buttonLore.add("");
                if (isSpawnEgg(item.material())) buttonLore.add(SPAWN_EGG_WARNING);
                buttonLore.add("§e» Linksklick zum Kaufen");
                String name = options.size() == 1
                        ? "§a§lKaufen" + (quantity > 1 ? " §8» §f" + quantity + "×" : "")
                        : "§a§l" + option.label() + " §8» §f" + quantity + "×";
                inventory.setItem(slots[i], named(Material.LIME_STAINED_GLASS_PANE, name, buttonLore));
                actions.put(slots[i], new Action(true, option.bundles()));
            }
        }

        // sell row
        inventory.setItem(SLOT_SELL_LABEL, item.sellable()
                ? named(Material.RED_CONCRETE, "§c§lVerkaufen", List.of("§7Nur unbenannte Items", "§7aus deinem Inventar."))
                : named(Material.GRAY_CONCRETE, "§7§lVerkaufen", List.of()));
        if (!item.sellable()) {
            inventory.setItem(SELL_SLOTS[0], named(Material.GRAY_STAINED_GLASS_PANE, "§7Wird nicht angekauft", List.of()));
            return;
        }
        int ownedBundles = owned / item.amount();
        if (ownedBundles == 0) {
            inventory.setItem(SELL_SLOTS[0], named(Material.GRAY_STAINED_GLASS_PANE, "§7Du hast nicht genug davon",
                    List.of("§7Mindestens " + item.amount() + " Stück nötig.")));
            return;
        }
        // saturated: the shop takes none of it until the market has recovered
        if (item.saturated()) {
            inventory.setItem(CENTER_SELL_SLOT, named(Material.GRAY_STAINED_GLASS_PANE, "§7Gesättigt",
                    List.of("§7Der Händler kauft gerade nichts davon an,", "§7es wurde zu viel verkauft.", "§7Wieder " + saturatedText(item) + ".")));
            return;
        }
        // 1 Paket and Alles (one button if both are the same); "Alles" only as far as the shop still pays
        int paying = item.payingBundles(ownedBundles);
        if (paying == 0) {
            inventory.setItem(CENTER_SELL_SLOT, named(Material.GRAY_STAINED_GLASS_PANE, "§7Wird gerade nicht angekauft", List.of()));
            return;
        }
        List<Integer> sellOptions = paying > 1 ? List.of(1, paying) : List.of(1);
        int[] slots = sellOptions.size() == 1 ? new int[]{CENTER_SELL_SLOT} : SELL_SLOTS;
        for (int i = 0; i < sellOptions.size(); i++) {
            int bundles = sellOptions.get(i);
            String name = (i == 1 ? (paying < ownedBundles ? "§c§lVerkaufen §8» §f" : "§c§lAlles verkaufen §8» §f")
                    : "§c§lVerkaufen §8» §f") + bundles * item.amount() + "×";
            List<String> sellLore = new ArrayList<>(List.of("§7Du erhältst: " + Main.getCurrencyName(item.sellTotal(bundles))));
            if (item.sellPriceAt(item.demandAfterSelling(bundles)) == 0) {
                sellLore.add("§cDanach ist der Markt " + Math.round(AdminSettings.saturatedHours()) + " Stunden gesättigt.");
                if (bundles < ownedBundles) sellLore.add("§7Mehr nimmt der Händler gerade nicht.");
            }
            sellLore.add("");
            sellLore.add("§e» Linksklick zum Verkaufen");
            inventory.setItem(slots[i], named(Material.RED_STAINED_GLASS_PANE, name, sellLore));
            actions.put(slots[i], new Action(false, bundles));
        }
    }

    // "ab ca. 21:40", "ab morgen ca. 07:10", "ab übermorgen ca. 07:10" or "ab 16.11. ca. 15:00"
    static String saturatedText(MarketItem item) {
        java.time.Instant until = item.saturatedUntil(ConfigManager.getManager().getDemandHalfLifeHours());
        if (until == null) return "jetzt";
        java.time.ZonedDateTime at = until.atZone(Market.ZONE);
        long days = java.time.temporal.ChronoUnit.DAYS.between(java.time.LocalDate.now(Market.ZONE), at.toLocalDate());
        String day = days <= 0 ? "" : days == 1 ? "morgen " : days == 2 ? "übermorgen "
                : java.time.format.DateTimeFormatter.ofPattern("dd.MM. ").format(at);
        return "ab " + day + "ca. " + java.time.format.DateTimeFormatter.ofPattern("HH:mm").format(at);
    }

    private record BuyOption(String label, int bundles) {}

    // luxury goods and single items are bought one at a time
    private static boolean isSingleBuy(MarketItem item) {
        return item.taxClass() == TaxClass.LUXURY || item.category() == Category.RARE
                || item.material().getMaxStackSize() == 1 || isSpawnEgg(item.material());
    }

    // 1 Paket, 1 Stack and Max (what fits into the inventory and the hourly limit) without duplicates; single items only 1 Paket
    private List<BuyOption> buyOptions(MarketItem item) {
        int fitting = Math.min(64, freeSpace(viewer, item.material()) / item.amount());
        if (fitting < 1) return List.of();
        // an option above the hourly limit could never be bought
        int most = Math.min(fitting, Market.hourlyLimit(item));
        List<BuyOption> options = new ArrayList<>();
        options.add(new BuyOption("1 Paket", 1));
        if (isSingleBuy(item)) return options;
        int stack = Math.max(1, item.material().getMaxStackSize() / item.amount());
        if (stack > 1 && stack <= most) options.add(new BuyOption("1 Stack", stack));
        if (most > options.getLast().bundles()) options.add(new BuyOption("Max", most));
        return options;
    }

    private void renderRandom() {
        inventory.setItem(SLOT_BACK, named(Material.ARROW, "§f◀ Zurück", List.of("§7zu " + tab.label)));
        int net = Market.randomItemPrice();
        int tax = Taxes.taxOn(net, TaxClass.STANDARD);
        inventory.setItem(SLOT_GOOD, named(Material.EXPERIENCE_BOTTLE, "§5§oZufall", List.of(
                "§7Du bekommst ein zufälliges Paket",
                "§7aus den heutigen Tagesangeboten.",
                "§7Seltene Waren sind nicht dabei.",
                "§7Ein Versuch pro Tag.",
                "§7Preis: " + Main.getCurrencyName(net + tax) + " §7(inkl. " + tax + " Steuer)")));
        if (net <= 0) return;
        List<String> lore = new ArrayList<>(List.of("§7Preis: " + Main.getCurrencyName(net + tax) + " §7(inkl. " + tax + " Steuer)"));
        if (net + tax > balance) lore.add("§cDir fehlen " + (net + tax - balance) + " Schilling");
        lore.add("");
        lore.add("§e» Linksklick zum Kaufen");
        inventory.setItem(CENTER_BUY_SLOT, named(Material.LIME_STAINED_GLASS_PANE, "§a§lZufall kaufen", lore));
        actions.put(CENTER_BUY_SLOT, new Action(true, 1));
    }


    /* effects & services */

    private void renderServiceOverview() {
        int slot = CONTENT_START;
        for (ServiceOffer offer : Services.all()) {
            if (slot >= CONTENT_START + CONTENT_SIZE) break;
            List<String> lore = new ArrayList<>(serviceLines(offer));
            lore.add("");
            lore.add("§e» Klicken zum Kaufen");
            inventory.setItem(slot, named(offer.icon(), offer.displayName(), lore));
            serviceSlots.put(slot, offer.key());
            slot++;
        }
        for (; slot < CONTENT_START + CONTENT_SIZE; slot++) inventory.setItem(slot, null);
    }

    private List<String> serviceLines(ServiceOffer offer) {
        List<String> lore = new ArrayList<>();
        int net = offer.price();
        int tax = Taxes.taxOn(net, offer.taxClass());
        String price = "§7Preis: " + Main.getCurrencyName(net + tax) + " §7(inkl. " + tax + " Steuer)";
        switch (offer.kind()) {
            case EFFECT -> {
                lore.add("§7Wirkt §f" + minutes(offer.durationSeconds()));
                lore.add("§7Nochmal kaufen verlängert (max. " + minutes(offer.maxSeconds()) + ")");
                lore.add(price);
            }
            case REPAIR -> {
                lore.add("§7Repariert das Item in deiner Hand.");
                lore.add("§7Preis: je nach Schaden §7(ab " + (net + tax) + ")");
            }
            case WEATHER -> {
                lore.add("§7Beendet Regen und Gewitter");
                lore.add("§7für alle Spieler.");
                lore.add(price);
            }
            case DAY -> {
                lore.add("§7Macht es sofort Tag");
                lore.add("§7für alle Spieler.");
                lore.add(price);
            }
        }
        if (offer.trend() >= 0.05) lore.add("§c▲ gerade teurer als sonst");
        String reason = Services.unavailableReason(viewer, offer);
        if (reason != null) lore.add("§c" + reason);
        return lore;
    }

    private void renderService() {
        inventory.setItem(SLOT_BACK, named(Material.ARROW, "§f◀ Zurück", List.of("§7zu " + tab.label)));
        ServiceOffer offer = service == null ? null : Services.get(service);
        if (offer == null || !offer.enabled()) {
            inventory.setItem(22, named(Material.BARRIER, "§7Das gibt es gerade nicht.", List.of()));
            return;
        }
        inventory.setItem(SLOT_GOOD, named(offer.icon(), offer.displayName(), serviceLines(offer)));
        inventory.setItem(SLOT_BUY_LABEL, named(Material.LIME_CONCRETE, "§a§lKaufen", List.of()));

        String reason = Services.unavailableReason(viewer, offer);
        if (reason != null) {
            inventory.setItem(CENTER_BUY_SLOT, named(Material.GRAY_STAINED_GLASS_PANE, "§7" + reason, List.of()));
            return;
        }
        List<String> lore = new ArrayList<>();
        int net = offer.price();
        if (offer.kind() == ServiceOffer.Kind.REPAIR) {
            ItemStack hand = viewer.getInventory().getItemInMainHand();
            int damage = Services.repairDamage(hand);
            net = offer.repairPrice(damage);
            int max = hand.getType().getMaxDurability();
            if (max > 0) lore.add("§7Schaden: §f" + Math.round(100.0 * damage / max) + " %");
        }
        int tax = Taxes.taxOn(net, offer.taxClass());
        lore.add("§7Preis: " + Main.getCurrencyName(net + tax) + " §7(inkl. " + tax + " Steuer)");
        if (net + tax > balance) lore.add("§cDir fehlen " + (net + tax - balance) + " Schilling");
        lore.add("");
        lore.add("§e» Linksklick zum Kaufen");
        inventory.setItem(CENTER_BUY_SLOT, named(Material.LIME_STAINED_GLASS_PANE, "§a§lKaufen", lore));
        actions.put(CENTER_BUY_SLOT, new Action(true, 1));
    }

    private void buyService(Player player) {
        ServiceOffer offer = service == null ? null : Services.get(service);
        if (offer == null) return;
        String reason = Services.unavailableReason(player, offer);
        if (reason != null) {
            fail(player, "§f" + reason + ".");
            render();
            return;
        }
        ItemStack target = null;
        int damage = 0;
        if (offer.kind() == ServiceOffer.Kind.REPAIR) {
            ItemStack hand = player.getInventory().getItemInMainHand();
            damage = Services.repairDamage(hand);
            target = hand.clone();
        }
        int expected = offer.kind() == ServiceOffer.Kind.REPAIR ? offer.repairPrice(damage) : offer.price();
        int finalDamage = damage;
        ItemStack repairTarget = target;
        busy = true;
        Tasks.async(() -> {
            Services.Purchase purchase;
            try {
                purchase = Services.buy(player.getUniqueId(), offer.key(), finalDamage, expected);
            } catch (RuntimeException e) {
                unavailable(player, e, null, 0);
                return;
            }
            Integer money = HondoView.moneyOrNull(player.getUniqueId());
            Runnable onMain = () -> {
                done();
                if (money != null) balance = money;
                switch (purchase.outcome()) {
                    case OK -> {
                        if (Services.apply(player, Objects.requireNonNull(purchase.offer()), repairTarget)) {
                            player.sendMessage(Text.section(Main.getChatPrefix() + "§fGekauft: ").append(Services.name(offer))
                                    .append(Text.section(" §ffür " + Main.getCurrencyName(purchase.total()) + " §7(davon " + purchase.tax() + " Steuer)")));
                            player.playSound(player.getLocation(), Sound.BLOCK_BREWING_STAND_BREW, 1f, 1.2f);
                        } else {
                            // right away while the server stops (this may run from MainThread.runPending then)
                            Tasks.asyncOrNow(() -> Services.refund(player.getUniqueId(), purchase));
                            balance += purchase.total();
                            fail(player, "§fDas ging gerade nicht, du bekommst dein Geld zurück.");
                        }
                    }
                    case INSUFFICIENT_FUNDS -> fail(player, "§fDafür fehlen dir Schilling §7(benötigt: " + purchase.total() + ")§f.");
                    case PRICE_CHANGED -> fail(player, "§fDer Preis hat sich gerade geändert, bitte prüfe den neuen Preis.");
                    case UNAVAILABLE -> fail(player, "§fDas gibt es gerade nicht.");
                }
                refreshAll();
            };
            if (!MainThread.run(onMain) && purchase.outcome() == MarketRepository.Outcome.OK) {
                Services.refund(player.getUniqueId(), purchase);
            }
        });
    }

    private static String minutes(int seconds) {
        return seconds >= 3600 && seconds % 3600 == 0 ? seconds / 3600 + (seconds == 3600 ? " Stunde" : " Stunden") : Math.round(seconds / 60.0) + " Minuten";
    }


    /* clicks (main thread) */

    public void handleClick(@NotNull InventoryClickEvent event, @NotNull Player player) {
        event.setCancelled(true);
        if (event.getClickedInventory() != inventory || busy) return;
        if (System.currentTimeMillis() < ignoreClicksUntil) return;
        ClickType click = event.getClick();
        // only plain clicks: no shift, double, number key, drop or swap clicks
        if (click != ClickType.LEFT && click != ClickType.RIGHT) return;
        int slot = event.getRawSlot();
        if (slot == SLOT_EMERGENCY && Bankruptcy.isBroke()) {
            EmergencySaleView.open(player);
            return;
        }

        switch (view) {
            case OVERVIEW -> clickOverview(player, slot);
            case DETAIL, RANDOM, SERVICE -> clickDetail(player, slot, click);
        }
    }

    private void clickOverview(Player player, int slot) {
        if (slot >= 0 && slot < Tab.values().length) {
            Tab selected = Tab.values()[slot];
            if (selected == tab) return;
            tab = selected;
            page = 0;
            player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 0.5f, 1.4f);
            Tasks.sync(this::reopen);
            return;
        }
        if (slot == SLOT_CLOSE) {
            Tasks.sync(player::closeInventory);
            return;
        }
        if (slot == SLOT_PREVIOUS && page > 0) {
            page--;
            render();
            return;
        }
        if (slot == SLOT_NEXT && isArrow(SLOT_NEXT)) {
            page++;
            render();
            return;
        }
        if (slot == SLOT_RANDOM && tab == Tab.DAILY && Market.randomItemPrice() > 0) {
            view = Page.RANDOM;
            Tasks.sync(this::reopen);
            return;
        }
        String serviceKey = serviceSlots.get(slot);
        if (serviceKey != null) {
            view = Page.SERVICE;
            service = serviceKey;
            player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 0.5f, 1.2f);
            Tasks.sync(this::reopen);
            return;
        }
        Material material = contentSlots.get(slot);
        if (material == null) return;
        view = Page.DETAIL;
        detail = material;
        player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 0.5f, 1.2f);
        Tasks.sync(this::reopen);
    }

    private void clickDetail(Player player, int slot, ClickType click) {
        if (slot == SLOT_BACK) {
            view = Page.OVERVIEW;
            detail = null;
            service = null;
            Tasks.sync(this::reopen);
            return;
        }
        Action action = actions.get(slot);
        // buttons only react to a left click
        if (action == null || click != ClickType.LEFT) return;
        if (view == Page.SERVICE) {
            buyService(player);
            return;
        }
        if (view == Page.RANDOM) {
            buyRandom(player);
            return;
        }
        MarketItem item = detail == null ? null : Market.get(detail);
        if (item == null) return;
        if (action.buy()) {
            buy(player, item, action.bundles());
        } else {
            sell(player, item, action.bundles());
        }
    }

    private boolean isArrow(int slot) {
        ItemStack item = inventory.getItem(slot);
        return item != null && item.getType() == Material.ARROW;
    }


    /* trades */

    private void buy(Player player, MarketItem item, int bundles) {
        if (!item.buyable()) return;
        double discount = isDailyPrice(item) ? Market.dailyDiscount() : 0;
        int expectedNet = item.buyTotal(bundles, discount);
        int expectedTax = Taxes.taxOn(expectedNet, item.taxClass());
        busy = true;
        Tasks.async(() -> {
            MarketRepository.Trade trade;
            try {
                trade = MarketRepository.buy(player.getUniqueId(), item.material(), bundles, discount, expectedNet, expectedTax);
            } catch (RuntimeException e) {
                unavailable(player, e, null, 0);
                return;
            }
            Market.update(trade.item());
            String limit = trade.outcome() == MarketRepository.Outcome.LIMIT ? limitMessage(player.getUniqueId(), item) : null;
            Integer money = HondoView.moneyOrNull(player.getUniqueId());
            Runnable onMain = () -> {
                done();
                if (money != null) balance = money;
                switch (trade.outcome()) {
                    case OK -> {
                        HondoView.deliver(player.getUniqueId(), item.material(), bundles * item.amount());
                        player.sendMessage(receipt("§fGekauft: §e" + bundles * item.amount() + "× ", item,
                                " §ffür " + Main.getCurrencyName(trade.net() + trade.tax()) + " §7(davon " + trade.tax() + " Steuer)"));
                        player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 2f, 2f);
                        if (isSpawnEgg(item.material())) spawnEggNotice(player);
                    }
                    case INSUFFICIENT_FUNDS -> fail(player, "§fDafür fehlen dir Schilling §7(benötigt: " + (trade.net() + trade.tax()) + ")§f.");
                    case PRICE_CHANGED -> fail(player, "§fDer Preis hat sich gerade geändert, bitte prüfe den neuen Preis.");
                    case LIMIT -> fail(player, limit);
                    case UNAVAILABLE -> fail(player, "§fDieses Item gibt es gerade nicht zu kaufen.");
                }
                refreshAll();
            };
            if (!MainThread.run(onMain) && trade.outcome() == MarketRepository.Outcome.OK) {
                // server stop between booking and delivery: the money back, the tax out of the treasury again
                Taxes.refund(player.getUniqueId(), trade.net(), trade.tax(), Treasury.Source.TRADE_TAX);
            }
        });
    }

    private void sell(Player player, MarketItem item, int bundles) {
        if (!item.sellable()) return;
        int quantity = bundles * item.amount();
        if (countPlain(player, item.material()) < quantity) {
            render();
            return;
        }
        int expected = item.sellTotal(bundles);
        takePlain(player, item.material(), quantity);
        PlayerSaves.soon(player);
        busy = true;
        Tasks.async(() -> {
            MarketRepository.Trade trade;
            try {
                trade = MarketRepository.sell(player.getUniqueId(), item.material(), bundles, expected);
            } catch (RuntimeException e) {
                // the items were already taken: they go back to the player
                unavailable(player, e, item.material(), quantity);
                return;
            }
            Market.update(trade.item());
            Integer money = HondoView.moneyOrNull(player.getUniqueId());
            boolean scheduled = MainThread.run(() -> {
                done();
                if (money != null) balance = money;
                if (trade.outcome() == MarketRepository.Outcome.OK) {
                    player.sendMessage(receipt("§fVerkauft: §e" + quantity + "× ", item, " §ffür " + Main.getCurrencyName(trade.net())));
                    player.playSound(player.getLocation(), Sound.BLOCK_LAVA_POP, 2f, 2f);
                    if (trade.item() != null && trade.item().saturated()) {
                        player.sendMessage(Main.getChatPrefix() + "§fDamit ist der Markt gesättigt: der Händler kauft es erst wieder "
                                + saturatedText(trade.item()) + ".");
                    }
                } else {
                    HondoView.deliver(player.getUniqueId(), item.material(), quantity);
                    fail(player, switch (trade.outcome()) {
                        case PRICE_CHANGED -> "§fDer Ankaufpreis hat sich gerade geändert, bitte prüfe den neuen Preis.";
                        case SATURATED -> "§fGesättigt: der Händler kauft gerade nichts davon an, wieder "
                                + (trade.item() == null ? "später" : saturatedText(trade.item())) + ".";
                        default -> "§fDieses Item wird gerade nicht angekauft.";
                    });
                }
                refreshAll();
            });
            if (!scheduled && trade.outcome() != MarketRepository.Outcome.OK) HondoView.keepForLater(player.getUniqueId(), item.material(), quantity);
        });
    }

    private void buyRandom(Player player) {
        MarketItem item = Market.randomDailyOffer();
        int net = Market.randomItemPrice();
        if (item == null || net <= 0) return;
        busy = true;
        Tasks.async(() -> {
            MarketRepository.Trade trade;
            try {
                trade = MarketRepository.buyRandom(player.getUniqueId(), item.material(), item.amount(), net, TaxClass.STANDARD);
            } catch (RuntimeException e) {
                unavailable(player, e, null, 0);
                return;
            }
            String limit = trade.outcome() == MarketRepository.Outcome.LIMIT ? limitMessage(player.getUniqueId(), item) : null;
            Integer money = HondoView.moneyOrNull(player.getUniqueId());
            Runnable onMain = () -> {
                done();
                if (money != null) balance = money;
                if (trade.outcome() == MarketRepository.Outcome.OK) {
                    HondoView.deliver(player.getUniqueId(), item.material(), item.amount());
                    player.sendMessage(receipt("§5Zufall: §e" + item.amount() + "× ", item,
                            " §ffür " + Main.getCurrencyName(trade.net() + trade.tax()) + " §7(davon " + trade.tax() + " Steuer)"));
                    player.playSound(player.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 2f, 2f);
                    if (isSpawnEgg(item.material())) spawnEggNotice(player);
                } else if (limit != null) {
                    fail(player, limit);
                } else if (trade.outcome() == MarketRepository.Outcome.ALREADY) {
                    fail(player, "§fDu hast heute schon gezogen. §7Morgen gibt es einen neuen Versuch.");
                } else if (trade.outcome() == MarketRepository.Outcome.UNAVAILABLE) {
                    fail(player, "§fDer Händler verkauft gerade nichts.");
                } else {
                    fail(player, "§fDafür fehlen dir Schilling §7(benötigt: " + (trade.net() + trade.tax()) + ")§f.");
                }
                render();
            };
            if (!MainThread.run(onMain) && trade.outcome() == MarketRepository.Outcome.OK) {
                Taxes.refund(player.getUniqueId(), trade.net(), trade.tax(), Treasury.Source.TRADE_TAX);
                MarketRepository.forgetRandomDraw(player.getUniqueId());
            }
        });
    }


    /* helpers */

    // worker thread: the purchase would go over the hourly limit; how many are still allowed, or when it frees up again
    static String limitMessage(UUID player, MarketItem item) {
        int limit = Market.hourlyLimitItems(item);
        int left;
        int wait;
        try {
            left = limit - MarketRepository.boughtLastHour(player, item.material());
            wait = left > 0 ? 0 : MarketRepository.limitWaitMinutes(player, item.material());
        } catch (RuntimeException e) {
            left = 0;
            wait = 60;
        }
        if (left > 0) {
            return "§fDiese Stunde kannst du davon nur noch §e" + left + " Stück §fkaufen §7(höchstens " + limit + " pro Stunde)§f.";
        }
        return "§fMehr davon gibt es für dich diese Stunde nicht §7(höchstens " + limit
                + " Stück pro Stunde)§f. Wieder in etwa §e" + wait + " Min§f.";
    }

    // worker thread: a booking failed with a database error, nothing was booked
    private void unavailable(Player player, RuntimeException error, @Nullable Material giveBack, int quantity) {
        Main.getInstance().getSLF4JLogger().warn("Shop trade of {} failed: {}", player.getName(), error.toString());
        boolean scheduled = MainThread.run(() -> {
            done();
            if (giveBack != null) HondoView.deliver(player.getUniqueId(), giveBack, quantity);
            fail(player, "§fDer Händler ist gerade nicht erreichbar, bitte versuche es gleich nochmal.");
        });
        if (!scheduled && giveBack != null) HondoView.keepForLater(player.getUniqueId(), giveBack, quantity);
    }

    private static boolean isSpawnEgg(Material material) {
        return material.name().endsWith("_SPAWN_EGG");
    }

    private static void spawnEggNotice(Player player) {
        player.sendMessage(Main.getChatPrefix() + "§c⚠ Hinweis: §fSpawn-Eier können §ckeine Spawner §fmehr umstellen. "
                + "§7Du kannst damit nur Tiere spawnen.");
    }

    private static ItemStack displayStack(MarketItem item) {
        ItemStack stack = new ItemStack(item.material(), Math.min(item.amount(), item.material().getMaxStackSize()));
        if (item.displayName() != null) {
            ItemMeta meta = stack.getItemMeta();
            meta.customName(Text.of(item.displayName()));
            stack.setItemMeta(meta);
        }
        return stack;
    }

    // only plain items count (no names, enchantments or damage), so cash notes and named items are never sold
    static int countPlain(Player player, Material material) {
        ItemStack plain = new ItemStack(material);
        int count = 0;
        for (ItemStack stack : player.getInventory().getStorageContents()) {
            if (stack != null && stack.isSimilar(plain)) count += stack.getAmount();
        }
        return count;
    }

    // how many plain items of this material still fit into the storage slots
    static int freeSpace(Player player, Material material) {
        ItemStack plain = new ItemStack(material);
        int maxStack = material.getMaxStackSize();
        int space = 0;
        for (ItemStack stack : player.getInventory().getStorageContents()) {
            if (stack == null || stack.getType() == Material.AIR) {
                space += maxStack;
            } else if (stack.isSimilar(plain)) {
                space += Math.max(0, maxStack - stack.getAmount());
            }
        }
        return space;
    }

    static void takePlain(Player player, Material material, int quantity) {
        ItemStack plain = new ItemStack(material);
        ItemStack[] contents = player.getInventory().getStorageContents();
        for (int i = 0; i < contents.length && quantity > 0; i++) {
            ItemStack stack = contents[i];
            if (stack == null || !stack.isSimilar(plain)) continue;
            int taken = Math.min(quantity, stack.getAmount());
            stack.setAmount(stack.getAmount() - taken);
            quantity -= taken;
        }
        player.getInventory().setStorageContents(contents);
    }

    static void give(Player player, Material material, int quantity) {
        int maxStack = material.getMaxStackSize();
        while (quantity > 0) {
            int amount = Math.min(quantity, maxStack);
            player.getInventory().addItem(new ItemStack(material, amount)).values()
                    .forEach(rest -> player.getWorld().dropItemNaturally(player.getLocation(), rest));
            quantity -= amount;
        }
    }

    static Component name(MarketItem item) {
        if (item.displayName() != null) {
            Component name = Text.of(item.displayName());
            if (name != null) return name;
        }
        return Component.translatable(item.material().translationKey(), NamedTextColor.YELLOW);
    }

    static Component receipt(String before, MarketItem item, String after) {
        return Text.section(Main.getChatPrefix() + before).append(name(item)).append(Text.section(after));
    }

    static void fail(Player player, String message) {
        player.sendMessage(Main.getChatPrefix() + message);
        player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_BASS, 2f, 2f);
    }

    static ItemStack pane(Material material) {
        ItemStack item = new ItemStack(material);
        ItemMeta meta = item.getItemMeta();
        meta.setHideTooltip(true);
        item.setItemMeta(meta);
        return item;
    }

    static ItemStack named(Material material, String name, List<String> lore) {
        ItemStack item = new ItemStack(material);
        ItemMeta meta = item.getItemMeta();
        meta.customName(Text.of(name));
        if (!lore.isEmpty()) meta.lore(Text.lore(lore));
        item.setItemMeta(meta);
        return item;
    }

    static String percent(double rate) {
        return Math.round(rate * 100) + "%";
    }


}

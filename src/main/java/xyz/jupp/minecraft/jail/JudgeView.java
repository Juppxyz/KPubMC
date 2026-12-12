package xyz.jupp.minecraft.jail;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.Sound;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.SkullMeta;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.inventory.Items;
import xyz.jupp.minecraft.inventory.MainThread;
import xyz.jupp.minecraft.utils.Bots;
import xyz.jupp.minecraft.utils.ChatPrompt;
import xyz.jupp.minecraft.utils.PermissionsUtil;
import xyz.jupp.minecraft.utils.Tasks;
import xyz.jupp.minecraft.utils.Text;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * /richter: the judge's chest menu (the office on and off, the powers) and the admins' part (who the judge is).
 * Two pages: the office (27 slots) and, for admins, the choice of a judge among the players online (54 slots).
 */
public final class JudgeView implements InventoryHolder {

    private static final String PREFIX = Main.getChatPrefix();
    private static final long CLICK_COOLDOWN_MILLIS = 300;

    private static final int MAIN_SIZE = 27;
    private static final int SLOT_INFO = 4;
    private static final int SLOT_SWITCH = 11;
    private static final int SLOT_POWERS = 13;
    private static final int SLOT_ADMIN = 15;
    private static final int SLOT_CLOSE = 22;

    private static final int PICK_SIZE = 54;
    private static final int HEADS_LAST = 44;
    private static final int PICK_BACK = 45;
    private static final int PICK_NAME = 49;
    private static final int PICK_CLOSE = 53;

    private final boolean picker;
    private final Inventory inventory;
    private final Map<Integer, UUID> heads = new HashMap<>();
    private long ignoreClicksUntil;

    private JudgeView(boolean picker) {
        this.picker = picker;
        this.inventory = picker
                ? Bukkit.createInventory(this, PICK_SIZE, Text.section("§9§lRichter §8» §7bestimmen"))
                : Bukkit.createInventory(this, MAIN_SIZE, Text.section("§9§lRichteramt"));
    }

    @Override
    public @NotNull Inventory getInventory() {
        return inventory;
    }

    /** The office page, for the judge and the admins. */
    public static void open(@NotNull Player player) {
        JudgeView view = new JudgeView(false);
        view.render(player);
        player.openInventory(view.inventory);
        player.playSound(player.getLocation(), Sound.ITEM_BOOK_PAGE_TURN, 0.7f, 1f);
    }

    /** The choice of a judge, for admins (also from /wirtschaft). */
    public static void openPicker(@NotNull Player player) {
        if (!PermissionsUtil.isPlayerAdmin(player)) return;
        JudgeView view = new JudgeView(true);
        view.render(player);
        player.openInventory(view.inventory);
        player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 0.6f, 1.2f);
    }

    private void render(Player viewer) {
        ignoreClicksUntil = System.currentTimeMillis() + CLICK_COOLDOWN_MILLIS;
        heads.clear();
        ItemStack frame = Items.pane(Material.BLACK_STAINED_GLASS_PANE);
        for (int slot = 0; slot < inventory.getSize(); slot++) inventory.setItem(slot, frame);
        if (picker) renderPicker();
        else renderMain(viewer);
    }

    private void renderMain(Player viewer) {
        String judgeName = Judge.name();
        inventory.setItem(SLOT_INFO, Items.named(Material.BOOK, "§9§lRichteramt", List.of(
                "§7Richter: §f" + (judgeName == null ? "keiner" : judgeName),
                "",
                "§7Im Amt teilt der Richter keinen Schaden aus",
                "§7und kein Spieler kann ihn verletzen. Mobs,",
                "§7Stürze, Lava und Hunger treffen ihn weiter.",
                "§7Er trägt ein eigenes Inventar, sein normales",
                "§7ist sicher verwahrt und kommt zurück, wenn",
                "§7das Amt endet: von Hand, beim Verlassen des",
                "§7Servers, beim Tod, im Gefängnis oder auf der",
                "§7Fahndung.")));

        if (Judge.isJudge(viewer) || Judge.isActive(viewer)) {
            if (Judge.isActive(viewer)) {
                inventory.setItem(SLOT_SWITCH, Items.glow(Items.named(Material.LIME_DYE, "§a§lIm Amt", List.of(
                        "§7Du trägst das Richter-Inventar.", "",
                        "§e» Klick: Amt ablegen §7(dein Inventar kommt",
                        "§7zurück; " + Judge.GRACE_SECONDS + " Sekunden lang verletzt du niemanden)")), true));
            } else {
                inventory.setItem(SLOT_SWITCH, Items.named(Material.GRAY_DYE, "§7Nicht im Amt", List.of(
                        "§7Dein normales Inventar wird verwahrt,",
                        "§7du bekommst das Richter-Inventar.",
                        "§7Im Chat steht dezent, dass du im Amt bist.", "",
                        "§e» Klick: Amt antreten")));
            }
            inventory.setItem(SLOT_POWERS, Items.named(Material.IRON_BARS, "§9Befugnisse im Amt", List.of(
                    "§f/bestrafung jail <Spieler> <Dauer> <Grund>",
                    "§7  ins Gefängnis, " + xyz.jupp.minecraft.utils.JailHandler.MIN_JAIL_MINUTES + " Minute bis "
                            + JudgeWarrants.JAIL_MAX_HOURS + " Stunden",
                    "§7  (z. B. 10min, 2h; eine Zahl allein sind Stunden)",
                    "§7  (wer gesucht ist: " + JudgeWarrants.JAIL_MAX_HOURS + " Stunden)",
                    "§f/bestrafung wanted <Spieler> <Grund>",
                    "§7  Fahndung bis zur Festnahme, kostenlos;",
                    "§7  das Kopfgeld zahlt der Staat",
                    "§7  höchstens " + JudgeWarrants.WANTED_PER_DAY + " am Tag, gegen denselben",
                    "§7  Spieler einmal in " + JudgeWarrants.REPEAT_DAYS + " Tagen",
                    "§7Nicht gegen dich selbst.", "",
                    "§e» Klick: Befehle in den Chat")));
        } else {
            inventory.setItem(SLOT_SWITCH, Items.named(Material.GRAY_DYE, "§7Amt", List.of(
                    "§7Nur der Richter kann das Amt antreten.")));
        }

        if (PermissionsUtil.isPlayerAdmin(viewer)) {
            UUID judge = Judge.current();
            List<String> lore = new ArrayList<>(List.of(
                    "§7Es gibt immer nur einen Richter.",
                    "§7Jetzt: §f" + (judgeName == null ? "keiner" : judgeName), "",
                    "§e» Klick: Richter bestimmen"));
            if (judge != null) lore.add("§e» Shift-Klick: Richter absetzen");
            inventory.setItem(SLOT_ADMIN, head(judge, judge == null ? Material.SKELETON_SKULL : Material.PLAYER_HEAD,
                    "§cAdmin: Richter bestimmen", lore));
        }
        inventory.setItem(SLOT_CLOSE, Items.named(Material.BARRIER, "§cSchließen", List.of()));
    }

    private void renderPicker() {
        UUID judge = Judge.current();
        String judgeName = Judge.name();
        int slot = 0;
        for (Player online : Bukkit.getOnlinePlayers()) {
            if (slot > HEADS_LAST) break;
            if (Bots.isBot(online)) continue;
            boolean isJudge = online.getUniqueId().equals(judge);
            List<String> lore = new ArrayList<>();
            if (isJudge) {
                lore.add("§9Ist der Richter.");
            } else if (judge == null) {
                lore.add("§e» Klick: zum Richter ernennen");
            } else {
                lore.add("§7Ersetzt " + judgeName + ".");
                lore.add("§e» Shift-Klick: zum Richter ernennen");
            }
            if (PermissionsUtil.isPlayerAdmin(online)) lore.add("§7(Admin)");
            heads.put(slot, online.getUniqueId());
            inventory.setItem(slot, head(online.getUniqueId(), Material.PLAYER_HEAD, (isJudge ? "§9" : "§f") + online.getName(), lore));
            slot++;
        }
        inventory.setItem(PICK_BACK, Items.named(Material.ARROW, "§f◀ Zurück", List.of()));
        inventory.setItem(PICK_NAME, Items.named(Material.NAME_TAG, "§fName eingeben", List.of(
                "§7Für einen Spieler, der gerade nicht online ist", "§7(er muss schon einmal hier gewesen sein).", "",
                "§e» Klick: Namen in den Chat schreiben")));
        inventory.setItem(PICK_CLOSE, Items.named(Material.BARRIER, "§cSchließen", List.of()));
    }

    private static ItemStack head(@Nullable UUID owner, Material material, String name, List<String> lore) {
        ItemStack head = Items.named(material, name, lore);
        if (owner != null && material == Material.PLAYER_HEAD && head.getItemMeta() instanceof SkullMeta meta) {
            meta.setOwningPlayer(Bukkit.getOfflinePlayer(owner));
            head.setItemMeta(meta);
        }
        return head;
    }

    public void handleClick(@NotNull InventoryClickEvent event, @NotNull Player player) {
        event.setCancelled(true);
        if (event.getClickedInventory() != inventory) return;
        if (System.currentTimeMillis() < ignoreClicksUntil) return;
        ignoreClicksUntil = System.currentTimeMillis() + CLICK_COOLDOWN_MILLIS;
        ClickType click = event.getClick();
        boolean shift = click == ClickType.SHIFT_LEFT || click == ClickType.SHIFT_RIGHT;
        if (!click.isLeftClick() && !click.isRightClick()) return;
        int slot = event.getRawSlot();
        if (picker) pickerClicked(player, slot, shift);
        else mainClicked(player, slot, shift);
    }

    private void mainClicked(Player player, int slot, boolean shift) {
        if (slot == SLOT_CLOSE) {
            Tasks.sync(player::closeInventory);
        } else if (slot == SLOT_SWITCH && (Judge.isJudge(player) || Judge.isActive(player))) {
            // next tick, outside the click: the swap closes the menu, nothing stays on the cursor
            Tasks.sync(() -> toggle(player));
        } else if (slot == SLOT_POWERS && (Judge.isJudge(player) || Judge.isActive(player))) {
            Tasks.sync(player::closeInventory);
            suggest(player);
        } else if (slot == SLOT_ADMIN && PermissionsUtil.isPlayerAdmin(player)) {
            if (shift && Judge.current() != null) {
                Tasks.sync(player::closeInventory);
                appoint(player, null, null);
            } else if (!shift) {
                Tasks.sync(() -> openPicker(player));
            }
        }
    }

    private void pickerClicked(Player player, int slot, boolean shift) {
        if (!PermissionsUtil.isPlayerAdmin(player)) return;
        if (slot == PICK_CLOSE) {
            Tasks.sync(player::closeInventory);
        } else if (slot == PICK_BACK) {
            Tasks.sync(() -> open(player));
        } else if (slot == PICK_NAME) {
            Tasks.sync(() -> {
                player.closeInventory();
                ChatPrompt.ask(player, PREFIX, "§fWer soll Richter werden? §7(Spielername)", answer -> {
                    OfflinePlayer target = Bukkit.getOfflinePlayerIfCached(answer);
                    if (target == null || target.getName() == null) {
                        player.sendMessage(PREFIX + "§cDen Spieler §f" + answer + " §ckenne ich nicht. §7(Er muss schon einmal hier gewesen sein.)");
                        return;
                    }
                    appoint(player, target.getUniqueId(), target.getName());
                });
            });
        } else if (heads.containsKey(slot)) {
            UUID target = heads.get(slot);
            UUID judge = Judge.current();
            if (target.equals(judge)) return;
            // replacing a judge takes the shift-click: no judge is replaced by a slip of the mouse
            if (judge != null && !shift) {
                player.sendMessage(PREFIX + "§fEs gibt schon einen Richter. §7Zum Ersetzen mit Shift klicken.");
                return;
            }
            Player online = Bukkit.getPlayer(target);
            if (online == null) return;
            Tasks.sync(player::closeInventory);
            appoint(player, target, online.getName());
        }
    }

    private static void toggle(Player player) {
        if (!player.isOnline()) return;
        if (Judge.isActive(player) || Judge.wearsRobe(player)) {
            // a failed swap explains itself (Judge.end)
            if (!Judge.end(player, Judge.End.BY_HAND)) return;
        } else {
            String refusal = Judge.takeUp(player);
            if (refusal != null) {
                player.sendMessage(PREFIX + refusal);
                player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_BASS, 1f, 1f);
                return;
            }
            player.sendMessage(PREFIX + "§fDu bist im Amt. §7Dein Inventar ist verwahrt. §fBefugnisse: §e/bestrafung");
        }
        player.playSound(player.getLocation(), Sound.BLOCK_ANVIL_PLACE, 0.5f, 1.4f);
    }

    /** The two commands as chat lines to click, they land in the chat field. */
    static void suggest(Player player) {
        player.sendMessage(PREFIX + "§fKlick auf einen Befehl, er landet im Chatfeld:");
        player.sendMessage(clickable("§8» §e/bestrafung jail §7<Spieler> <Dauer> <Grund> §7(z. B. 10min, 2h)", "/bestrafung jail "));
        player.sendMessage(clickable("§8» §e/bestrafung wanted §7<Spieler> <Grund>", "/bestrafung wanted "));
    }

    private static Component clickable(String text, String command) {
        return Text.section(text)
                .clickEvent(ClickEvent.suggestCommand(command))
                .hoverEvent(HoverEvent.showText(Text.section("§7Klick: §f" + command.trim())));
    }

    /**
     * An admin (or the console) names the judge (null: nobody any more). The one before loses the office at once, their
     * own inventory comes back. Any sender, main thread.
     */
    public static void appoint(@NotNull CommandSender by, @Nullable UUID uuid, @Nullable String name) {
        UUID before = Judge.current();
        String beforeName = Judge.name();
        if (Objects.equals(before, uuid)) {
            by.sendMessage(PREFIX + (uuid == null ? "§fEs gibt keinen Richter." : "§e" + name + " §fist schon der Richter."));
            return;
        }
        String byName = by.getName();
        Tasks.async(() -> {
            try {
                Judge.appoint(uuid, name, byName);
            } catch (RuntimeException e) {
                Main.getInstance().getSLF4JLogger().error("Judge could not be stored", e);
                MainThread.run(() -> by.sendMessage(PREFIX + "§cDas ließ sich gerade nicht speichern."));
                return;
            }
            MainThread.run(() -> {
                Player old = before == null ? null : Bukkit.getPlayer(before);
                if (old != null) {
                    // a dead judge gets the own inventory back at the respawn (JudgeListener)
                    if (!Judge.end(old, Judge.End.REPLACED)) old.sendMessage(PREFIX + "§fDu bist nicht mehr Richter.");
                    // the command list in the client: /bestrafung goes with the office (CommandBlockListener)
                    old.updateCommands();
                }
                Player fresh = uuid == null ? null : Bukkit.getPlayer(uuid);
                if (fresh != null) {
                    fresh.updateCommands();
                    fresh.sendMessage(PREFIX + "§fDu bist jetzt der §9§lRichter§f. §7Mit §f/richter §7trittst du das Amt an.");
                    fresh.playSound(fresh.getLocation(), Sound.UI_TOAST_CHALLENGE_COMPLETE, 0.6f, 1.2f);
                }
                if (uuid == null) {
                    by.sendMessage(PREFIX + "§e" + beforeName + " §fist nicht mehr Richter. §7Es gibt jetzt keinen.");
                } else {
                    by.sendMessage(PREFIX + "§e" + name + " §fist jetzt der Richter"
                            + (beforeName == null ? "§f." : "§f. §7(ersetzt " + beforeName + ")"));
                }
            });
        });
    }
}

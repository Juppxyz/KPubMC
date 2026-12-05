package xyz.jupp.minecraft.economy;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.Sound;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.SkullMeta;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.config.ConfigManager;
import xyz.jupp.minecraft.database.Database;
import xyz.jupp.minecraft.database.SeasonReset;
import xyz.jupp.minecraft.inventory.Items;
import xyz.jupp.minecraft.utils.PermissionsUtil;
import xyz.jupp.minecraft.utils.Tasks;
import xyz.jupp.minecraft.utils.Text;

import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static xyz.jupp.minecraft.economy.ShopView.named;
import static xyz.jupp.minecraft.economy.ShopView.pane;
import static xyz.jupp.minecraft.economy.ShopView.percent;

/**
 * /wirtschaft, admins only: the economy at a glance, the switches of {@link AdminSettings}, emergency stops, the
 * Händler's frames for the offers of the day ({@link OfferFrames}), the extra sell decay of farm goods and three
 * monitoring pages (players online, what
 * stands out in the last 24 hours, where the money flowed). Left click lowers
 * or switches back, right click raises or switches on, shift + left click puts a setting back to its default.
 * Players never see these decisions as such (no dates, no "an admin closed it", only "closed" or "not in stock").
 * Every database read runs on a worker; the inventory is only touched on the main thread.
 */
public final class AdminView implements InventoryHolder {

    private enum Page { MAIN, PLAYERS, ALERTS, FLOWS, FRAMES, FARM }

    private static final int SIZE = 54;
    private static final int SLOT_INFO = 4;
    private static final int SLOT_CLOSE = 8;
    // main page: settings
    private static final int SLOT_SETTINGS_LABEL = 9;
    private static final int SLOT_NETHERITE = 10;
    private static final int SLOT_NETHERITE_LIMIT = 11;
    private static final int SLOT_DIAMOND = 12;
    private static final int SLOT_WITHDRAW = 13;
    private static final int SLOT_DEPOSIT = 14;
    private static final int SLOT_SATURATION = 15;
    private static final int SLOT_LOANS = 16;
    private static final int SLOT_AI = 17;
    private static final int SLOT_SELL_STEP = 19;
    private static final int SLOT_CASINO_LIMIT = 20;
    private static final int SLOT_CASINO_CAPITAL = 21;
    private static final int CASINO_LIMIT_STEP = 1_000;
    private static final int CASINO_LIMIT_MAX = 100_000;
    private static final int CASINO_CAPITAL_STEP = 10_000;
    private static final int SLOT_MIN_TRADE = 22;
    private static final int MIN_TRADE_STEP = 250;
    // main page: emergency stops
    private static final int SLOT_STOP_LABEL = 27;
    private static final Map<Integer, String> STOP_SLOTS = Map.of(
            28, AdminSettings.STOP_SHOP_SELL, 29, AdminSettings.STOP_SHOP_BUY, 30, AdminSettings.STOP_CHEST_SHOPS,
            31, AdminSettings.STOP_HONDO, 32, AdminSettings.STOP_BAUAMT, 33, AdminSettings.STOP_CASH,
            34, AdminSettings.STOP_CASINO, 35, AdminSettings.STOP_TOWN_SHOPS);
    // main page: the Händler
    private static final int SLOT_TRADER_LABEL = 36;
    private static final int SLOT_FRAMES = 37;
    private static final int SLOT_FARM = 38;
    // the page of the frames
    private static final int SLOT_MARK = 19;
    private static final int SLOT_ROTATE = 21;
    private static final int SLOT_CLEAR = 23;
    private static final int SLOT_FRAMES_HELP = 25;
    private static final int FRAMES_FIRST = 27;
    private static final int FRAMES_LAST = 44;
    // the page of the farm goods (the goods between the top row and the back button)
    private static final int FARM_PREV = 48;
    private static final int FARM_HELP = 49;
    private static final int FARM_NEXT = 50;
    private static final double SELL_DECAY_STEP = 0.5;
    // bundles counted at most for "saturated after" (a good with elasticity 0 never saturates)
    private static final int FARM_COUNT_LIMIT = 10_000;
    // main page: monitoring
    private static final int SLOT_MONITOR_LABEL = 45;
    private static final int SLOT_PLAYERS = 47;
    private static final int SLOT_ALERTS = 49;
    private static final int SLOT_FLOWS = 51;
    // sub pages: the heads between the top row and the back button
    private static final int SLOT_BACK = 45;
    private static final int HEADS_FIRST = 9;
    private static final int HEADS_LAST = 44;
    private static final double TAX_STEP = 0.01;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("dd.MM. HH:mm").withZone(Market.ZONE);

    private final Inventory inventory;
    private Page page = Page.MAIN;
    private Info info;
    private List<PlayerRow> players = List.of();
    private @Nullable Alerts alerts;
    private @Nullable Flows flows;
    // player head slot -> player (players page)
    private final Map<Integer, UUID> headSlots = new HashMap<>();
    // slot -> marked frame (page of the frames)
    private final Map<Integer, UUID> frameSlots = new HashMap<>();
    // slot -> good (page of the farm goods)
    private final Map<Integer, Material> farmSlots = new HashMap<>();
    private int farmPage;
    private boolean busy;
    // the admin this menu was opened for (the first render happens before the window is open)
    private @Nullable Player lastViewer;

    private record Info(long free, long brokeBelow, long recoveredAt, @Nullable String resetPending, long accounts,
                        long loansOpen, long loanCount, long debt, long bondsOwed, long depositsOwed,
                        long casinoNet, @Nullable Ranked casinoTop, long shopNet, int activePlayers) {}

    private record PlayerRow(UUID uuid, long money, boolean wanted, boolean jail, long shopSold, long chestSold, long fromState,
                             long loan, long debt) {}

    private record Ranked(UUID uuid, long amount) {}

    private record ChestPair(UUID seller, UUID buyer, long sum, long count) {}

    private record Dumped(String material, long net, long quantity) {}

    private record Alerts(List<Ranked> income, List<Ranked> richest, List<ChestPair> chestPairs, List<Dumped> dumped) {}

    private record Flows(long minted, long destroyed, Map<Treasury.Source, Long> treasury, long accounts, List<long[]> supply) {}

    private AdminView(Info info) {
        this.info = info;
        this.inventory = Bukkit.createInventory(this, SIZE, Text.section("§6Wirtschaft §8» §7Admin"));
    }

    @Override
    public @NotNull Inventory getInventory() {
        return inventory;
    }

    public static void open(@NotNull Player player) {
        open(player, Page.MAIN);
    }

    /** The menu on its page of the Händler's frames (after marking them in the world). */
    public static void openFrames(@NotNull Player player) {
        open(player, Page.FRAMES);
    }

    private static void open(Player player, Page page) {
        Tasks.supplyAsync(AdminView::info, info -> {
            if (!player.isOnline()) return;
            AdminView view = new AdminView(info);
            view.page = page;
            view.lastViewer = player;
            view.render();
            player.openInventory(view.inventory);
        });
    }


    /* data (worker) */

    private static Info info() {
        Bankruptcy.Level level = Bankruptcy.level();
        long[] row = Database.queryOne("""
                SELECT (SELECT COALESCE(SUM(money), 0) FROM players),
                       (SELECT COALESCE(SUM(principal), 0) FROM bank_loans WHERE state = 'OPEN'),
                       (SELECT COUNT(*) FROM bank_loans WHERE state = 'OPEN'),
                       (SELECT COALESCE(SUM(GREATEST(0, locked - paid)), 0) FROM bank_loans WHERE state = 'DEFAULTED'),
                       (SELECT COALESCE(SUM(payout), 0) FROM state_bonds WHERE NOT repaid),
                       (SELECT COALESCE(SUM(amount), 0) FROM bank_deposits WHERE NOT paid_out)""",
                r -> new long[]{r.getLong(1), r.getLong(2), r.getLong(3), r.getLong(4), r.getLong(5), r.getLong(6)});
        long[] v = row == null ? new long[6] : row;
        // the casino in the last 24 hours, net cash out of its till (wins minus bets): all players and the one who got most
        Long casinoNet = Database.queryOne("SELECT COALESCE(-SUM(amount), 0) FROM casino_ledger WHERE kind IN (?, ?, ?) "
                + "AND created_at >= now() - interval '24 hours'", r -> r.getLong(1), Casino.BET, Casino.WIN, Casino.WIN_BACK);
        Ranked casinoTop = Database.queryOne("SELECT player_uuid, -SUM(amount) AS net FROM casino_ledger WHERE kind IN (?, ?, ?) "
                + "AND player_uuid IS NOT NULL AND created_at >= now() - interval '24 hours' GROUP BY player_uuid "
                + "HAVING -SUM(amount) > 0 ORDER BY net DESC LIMIT 1",
                r -> new Ranked(r.getObject(1, UUID.class), r.getLong(2)), Casino.BET, Casino.WIN, Casino.WIN_BACK);
        return new Info(level.free(), level.brokeBelow(), level.recoveredAt(), SeasonReset.pending(), v[0], v[1], v[2], v[3], v[4], v[5],
                casinoNet == null ? 0 : casinoNet, casinoTop, Economy.shopNet(), Economy.activePlayers());
    }

    private static List<PlayerRow> players(List<UUID> online) {
        if (online.isEmpty()) return List.of();
        return Database.withConnection(connection -> Database.query(connection, """
                SELECT p.uuid, p.money, p.is_wanted, p.jail,
                       (SELECT COALESCE(SUM(net), 0) FROM market_transactions m WHERE m.player_uuid = p.uuid AND m.kind = 'SELL'
                            AND m.moves_money AND m.created_at >= now() - interval '24 hours'),
                       (SELECT COALESCE(SUM(price), 0) FROM chest_shop_sales c WHERE c.seller_uuid = p.uuid
                            AND c.created_at >= now() - interval '24 hours')
                       - (SELECT COALESCE(SUM(amount), 0) FROM treasury_ledger t WHERE t.player_uuid = p.uuid
                            AND t.source = 'CHEST_SHOP_TAX' AND t.created_at >= now() - interval '24 hours'),
                       (SELECT COALESCE(-SUM(amount), 0) FROM treasury_ledger t WHERE t.player_uuid = p.uuid AND t.amount < 0
                            AND t.source IN ('BUILDING_GRANT', 'BOUNTY', 'INTEREST')
                            AND t.created_at >= now() - interval '24 hours'),
                       (SELECT COALESCE(SUM(principal), 0) FROM bank_loans l WHERE l.player_uuid = p.uuid AND l.state = 'OPEN'),
                       (SELECT COALESCE(SUM(GREATEST(0, locked - paid)), 0) FROM bank_loans l WHERE l.player_uuid = p.uuid
                            AND l.state = 'DEFAULTED')
                FROM players p WHERE p.uuid = ANY(?) ORDER BY p.money DESC""",
                r -> new PlayerRow(r.getObject(1, UUID.class), r.getLong(2), r.getBoolean(3), r.getBoolean(4), r.getLong(5),
                        r.getLong(6), r.getLong(7), r.getLong(8), r.getLong(9)),
                connection.createArrayOf("uuid", online.toArray())));
    }

    private static Alerts alerts() {
        List<Ranked> income = Database.query("""
                SELECT uuid, SUM(amount) AS total FROM (
                    SELECT player_uuid AS uuid, net AS amount FROM market_transactions
                        WHERE kind = 'SELL' AND moves_money AND created_at >= now() - interval '24 hours'
                    UNION ALL SELECT seller_uuid, price FROM chest_shop_sales WHERE created_at >= now() - interval '24 hours'
                    UNION ALL SELECT player_uuid, -amount FROM treasury_ledger WHERE player_uuid IS NOT NULL
                        AND source = 'CHEST_SHOP_TAX' AND created_at >= now() - interval '24 hours'
                    UNION ALL SELECT player_uuid, -amount FROM treasury_ledger WHERE amount < 0 AND player_uuid IS NOT NULL
                        AND source IN ('BUILDING_GRANT', 'BOUNTY', 'INTEREST') AND created_at >= now() - interval '24 hours'
                ) s GROUP BY uuid ORDER BY total DESC LIMIT 7""", r -> new Ranked(r.getObject(1, UUID.class), r.getLong(2)));
        List<Ranked> richest = Database.query("SELECT uuid, money FROM players ORDER BY money DESC LIMIT 7",
                r -> new Ranked(r.getObject(1, UUID.class), r.getLong(2)));
        List<ChestPair> pairs = Database.query("""
                SELECT seller_uuid, buyer_uuid, SUM(price), COUNT(*) FROM chest_shop_sales WHERE created_at >= now() - interval '24 hours'
                GROUP BY seller_uuid, buyer_uuid ORDER BY 3 DESC LIMIT 7""",
                r -> new ChestPair(r.getObject(1, UUID.class), r.getObject(2, UUID.class), r.getLong(3), r.getLong(4)));
        List<Dumped> dumped = Database.query("""
                SELECT material, SUM(net), SUM(quantity) FROM market_transactions WHERE kind = 'SELL' AND moves_money
                    AND created_at >= now() - interval '24 hours'
                GROUP BY material ORDER BY 2 DESC LIMIT 7""", r -> new Dumped(r.getString(1), r.getLong(2), r.getLong(3)));
        return new Alerts(income, richest, pairs, dumped);
    }

    private static Flows flows() {
        long[] shop = Database.queryOne("""
                SELECT (SELECT COALESCE(SUM(net), 0) FROM market_transactions WHERE kind = 'SELL' AND moves_money
                            AND created_at >= now() - interval '24 hours'),
                       (SELECT COALESCE(SUM(net), 0) FROM market_transactions WHERE kind = 'BUY' AND moves_money
                            AND created_at >= now() - interval '24 hours')
                       - (SELECT COALESCE(SUM(amount), 0) FROM treasury_ledger WHERE source = 'EMERGENCY_SALE'
                            AND created_at >= now() - interval '24 hours'),
                       (SELECT COALESCE(SUM(money), 0) FROM players)""",
                r -> new long[]{r.getLong(1), r.getLong(2), r.getLong(3)});
        long[] v = shop == null ? new long[3] : shop;
        Map<Treasury.Source, Long> treasury = Treasury.inflowSince(Instant.now().minusSeconds(24 * 3600));
        List<long[]> supply = Database.query("SELECT day, money_supply FROM economy_snapshots ORDER BY day DESC LIMIT 3",
                r -> new long[]{r.getDate(1).toLocalDate().toEpochDay(), r.getLong(2)});
        return new Flows(v[0], v[1], treasury, v[2], supply);
    }

    // the last bookings of one player, for the chat: Basil's statement (bank, trader, taxes)
    private static List<String> statement(UUID player) {
        return Bank.statement(player, 10).stream().map(entry -> "§7" + TIME.format(entry.at()) + " §f" + entry.kind() + " "
                + (entry.amount() >= 0 ? "§a+" : "§c") + Items.format(entry.amount())
                + (entry.note() == null || entry.note().isBlank() ? "" : " §7(" + entry.note() + ")")).toList();
    }


    /* render (main thread) */

    private void render() {
        ItemStack frame = pane(Material.BLACK_STAINED_GLASS_PANE);
        for (int slot = 0; slot < SIZE; slot++) inventory.setItem(slot, frame);
        headSlots.clear();
        frameSlots.clear();
        farmSlots.clear();
        inventory.setItem(SLOT_INFO, infoItem());
        inventory.setItem(SLOT_CLOSE, named(Material.BARRIER, "§cSchließen", List.of()));
        switch (page) {
            case MAIN -> renderMain();
            case PLAYERS -> renderPlayers();
            case ALERTS -> renderAlerts();
            case FLOWS -> renderFlows();
            case FRAMES -> renderFrames();
            case FARM -> renderFarm();
        }
    }

    private void renderMain() {
        inventory.setItem(SLOT_SETTINGS_LABEL, named(Material.YELLOW_STAINED_GLASS_PANE, "§eEinstellungen §7▶", List.of()));
        String modeText = switch (AdminSettings.netheriteMode()) {
            case AUTO -> "§eautomatisch §7(ab Tag " + AdminSettings.NETHERITE_AUTO_DAY + ")";
            case OPEN -> "§afreigegeben";
            case CLOSED -> "§cgesperrt";
        };
        inventory.setItem(SLOT_NETHERITE, setting(Material.NETHERITE_INGOT, "§fNetherit bei Hondo: " + modeText, List.of(
                "§7Gerade: " + (Hondo.netheriteOpen() ? "§azu kaufen" : "§cnicht zu kaufen"),
                "§7Spieler sehen kein Datum, nur \"gerade nicht vorrätig\".",
                "§7Gilt auch für das Freundschaftsangebot (Stufe 5).",
                "§7Frühestens, wenn der Nether offen ist.",
                "§7Beim Saisonreset wieder automatisch."), "umschalten"));
        inventory.setItem(SLOT_NETHERITE_LIMIT, setting(Material.CLOCK, "§fNetherit pro 24 Stunden: §a" + AdminSettings.netheritePerDay(),
                List.of("§7Je Spieler, gekauft und als Angebot zusammen."), "-1 / +1"));
        inventory.setItem(SLOT_DIAMOND, setting(Material.DIAMOND, "§fDiamanten zum Saisonstart teurer: "
                        + (AdminSettings.diamondEarly() ? "§aan" : "§caus"), List.of(
                "§7Die ersten " + Hondo.DIAMOND_EARLY_DAYS + " Tage der Saison " + percent(Hondo.DIAMOND_EARLY_FACTOR - 1)
                        + " teurer bei Hondo.",
                "§7Gerade: " + (Hondo.earlyFactor(Material.DIAMOND) > 1 ? "§eAufschlag aktiv" : "§7kein Aufschlag")), "an / aus"));
        inventory.setItem(SLOT_WITHDRAW, setting(Material.PAPER, "§fSteuer Bargeld abheben: §a" + percent(AdminSettings.cashWithdrawTax()),
                taxLore(Taxes.cashWithdrawRate(), "§7Gilt auch für Verkäufe in Kistenshops."), "-1 % / +1 %"));
        inventory.setItem(SLOT_DEPOSIT, setting(Material.CHEST, "§fSteuer Bargeld einzahlen: §a" + percent(AdminSettings.cashDepositTax()),
                taxLore(Taxes.cashDepositRate(), null), "-1 % / +1 %"));
        inventory.setItem(SLOT_SATURATION, setting(Material.HOPPER, "§fHändler gesättigt: §a" + hours(AdminSettings.saturatedHours()) + " Stunden",
                List.of("§7Fällt der Ankauf einer Ware auf 0, kauft", "§7der Händler sie so lange nicht an."), "-1 / +1 Stunde"));
        inventory.setItem(SLOT_LOANS, setting(Material.EMERALD, "§fNeue Kredite bei Basil: " + (AdminSettings.loansOpen() ? "§aja" : "§cnein"),
                List.of("§7Laufende Kredite laufen weiter.", "§7Sinnvoll z. B. vor einem Saisonende",
                        "§7(ein vorgemerkter Saisonreset sperrt sie ohnehin).", "§7Beim Saisonreset wieder an."), "an / aus"));
        inventory.setItem(SLOT_SELL_STEP, setting(Material.ANVIL, "§fPreisverfall beim Verkauf: §a×" + factor(AdminSettings.sellStep()),
                List.of("§7Wie stark ein verkauftes Paket den Ankaufpreis drückt,",
                        "§7verglichen damit, wie stark ein gekauftes ihn hebt.",
                        "§7×1: gleich stark, ×2: doppelt so schnell fallend."), "-0,25 / +0,25"));
        inventory.setItem(SLOT_AI, setting(Material.WRITABLE_BOOK, "§fKI-Marktprüfung: " + (AdminSettings.aiReview() ? "§aan" : "§caus"),
                List.of("§7Täglicher Marktbericht und Korrekturen am Katalog", "§7(braucht den API-Schlüssel in der Config)."), "an / aus"));
        int casinoLimit = Casino.dailyLimit();
        inventory.setItem(SLOT_CASINO_LIMIT, setting(Material.GOLD_NUGGET, "§fCasino-Tageslimit: "
                        + (casinoLimit > 0 ? "§a" + Items.format(casinoLimit) : "§ckein Limit"), List.of(
                "§7So viel Bargeld darf ein Spieler in 24 Stunden",
                "§7netto (Gewinne minus Einsätze) aus der Casinokasse holen.",
                "§7Darüber behält er seine Jetons und tauscht später.",
                "§7Gilt sofort."), "-" + Items.format(CASINO_LIMIT_STEP) + " / +" + Items.format(CASINO_LIMIT_STEP)));
        inventory.setItem(SLOT_CASINO_CAPITAL, setting(Material.RAW_GOLD_BLOCK, "§fCasino-Startkapital: §a" + Items.format(Casino.startCapital()),
                List.of("§7Kasse gerade: §f" + Items.format(Casino.balance()),
                        "§7Mit diesem Betrag startet die Kasse jede Saison.",
                        "§7Eine Änderung bucht den Unterschied sofort:",
                        "§7mehr = neues Geld in die Kasse,",
                        "§7weniger = aus der Kasse genommen (höchstens, was drin ist)."),
                "-" + Items.format(CASINO_CAPITAL_STEP) + " / +" + Items.format(CASINO_CAPITAL_STEP)));
        int minTrade = AdminSettings.minTradePerPlayer();
        long tradeNow = Math.max(0, info.shopNet()) / Math.max(1, info.activePlayers());
        inventory.setItem(SLOT_MIN_TRADE, setting(Material.COMPARATOR, "§fSteuern steigen erst ab Handel: "
                        + (minTrade > 0 ? "§a" + Items.format(minTrade) + " §7pro Spieler" : "§cimmer"), List.of(
                "§7Wächst das Geld der Spieler schneller als gewünscht,",
                "§7steigen die Steuern nur, wenn der Händler in 24 Stunden",
                "§7so viel pro aktivem Spieler ausgezahlt hat",
                "§7(Ankauf minus Einkäufe). Sonst bleiben sie stabil.",
                "§7Sinken können sie immer. 0: keine Bedingung.",
                "§7Gerade: §f" + Items.format(tradeNow) + " §7pro Spieler §8(§7" + info.activePlayers()
                        + " aktiv, Händler netto " + Items.format(info.shopNet()) + "§8)",
                "§7Zählt bei der nächsten Tagesmessung (0 Uhr)."),
                "-" + Items.format(MIN_TRADE_STEP) + " / +" + Items.format(MIN_TRADE_STEP)));

        inventory.setItem(SLOT_STOP_LABEL, named(Material.RED_STAINED_GLASS_PANE, "§cNotfall-Schalter §7▶", List.of(
                "§7Für einen Fehler oder Exploit, bis er behoben ist.",
                "§7Spieler sehen nur \"gerade geschlossen\".")));
        stop(28, Material.HOPPER_MINECART, "Händler kauft an", "Spieler verkaufen an den Händler (Geld entsteht).");
        stop(29, Material.LIME_DYE, "Händler verkauft", "Kaufen beim Händler, Zufallsitem und Dienste.");
        stop(30, Material.CHEST, "Kistenshops", "Käufe in den Kistenshops der Spieler.");
        stop(31, Material.AMETHYST_SHARD, "Hondo", "Käufe und Freundschaftsangebote bei Hondo.");
        stop(32, Material.BRICKS, "Bauamt-Förderung", "Keine neuen Aufträge, keine Auszahlungen.");
        stop(33, Material.PAPER, "Bargeld bei Basil", "Abheben und Einzahlen von Bargeld.");
        stop(34, Material.GOLD_BLOCK, "Casino", "Einsätze und Gewinne im Casino-Plugin.");
        stop(35, Material.BELL, "Stadtläden", "Käufe in den Läden und Ständen der Stadtbewohner.");

        inventory.setItem(SLOT_TRADER_LABEL, named(Material.ORANGE_STAINED_GLASS_PANE, "§6Händler §7▶", List.of()));
        inventory.setItem(SLOT_FRAMES, named(Material.ITEM_FRAME, "§6Rahmen für die Tagesangebote", List.of(
                "§7Rahmen am Stand des Händlers, die immer", "§7die Angebote des Tages zeigen.",
                "§7Markiert (in geladenen Chunks): §f" + OfferFrames.count(), "",
                "§e» Klick: Rahmen markieren und ansehen")));
        long decaying = Market.all().stream().filter(item -> item.enabled() && item.sellable() && item.sellDecay() > 1).count();
        inventory.setItem(SLOT_FARM, named(Material.BAMBOO, "§6Farm-Waren: schnellerer Preisverfall", List.of(
                "§7Waren aus automatischen Farmen: jedes", "§7verkaufte Paket drückt den Ankauf zusätzlich,",
                "§7der Händler ist schneller gesättigt.", "§7Gerade mit Extra-Verfall: §f" + decaying + " Waren", "",
                "§e» Klick: ansehen und einstellen")));

        inventory.setItem(SLOT_MONITOR_LABEL, named(Material.LIGHT_BLUE_STAINED_GLASS_PANE, "§bÜberblick §7▶", List.of()));
        inventory.setItem(SLOT_PLAYERS, named(Material.PLAYER_HEAD, "§bSpieler online", List.of(
                "§7Konto, Kredit, Schulden, Einnahmen der letzten",
                "§724 Stunden; Klick zeigt die letzten Buchungen.", "", "§e» Klick: öffnen")));
        inventory.setItem(SLOT_ALERTS, named(Material.SPYGLASS, "§bAuffälligkeiten (24 h)", List.of(
                "§7Wer am meisten eingenommen hat, die reichsten",
                "§7Konten, große Kistenshop-Geschäfte, was in", "§7Massen an den Händler ging.", "", "§e» Klick: öffnen")));
        inventory.setItem(SLOT_FLOWS, named(Material.GOLD_NUGGET, "§bGeldflüsse (24 h)", List.of(
                "§7Wie viel Geld entstanden und verschwunden ist,", "§7die Staatskasse nach Quellen.", "", "§e» Klick: öffnen")));
    }

    private void stop(int slot, Material icon, String what, String detail) {
        boolean stopped = AdminSettings.stopped(STOP_SLOTS.get(slot));
        inventory.setItem(slot, named(stopped ? Material.BARRIER : icon, (stopped ? "§c§lGESTOPPT: §f" : "§a") + what, List.of(
                "§7" + detail, "", stopped ? "§e» Klick: wieder freigeben" : "§e» Shift + Klick: stoppen")));
    }

    // the frames at the Händler's stall: mark them, see them, new offers
    private void renderFrames() {
        inventory.setItem(SLOT_BACK, named(Material.ARROW, "§7Zurück", List.of()));
        boolean marking = viewer() != null && OfferFrames.marking(viewer());
        inventory.setItem(SLOT_MARK, named(marking ? Material.LIME_DYE : Material.ITEM_FRAME, "§fRahmen markieren: " + (marking ? "§aan" : "§caus"), marking
                ? List.of("§7Du markierst gerade.", "", "§e» Klick: beenden")
                : List.of("§7Schließt das Menü. Danach markiert ein", "§7Rechtsklick einen leeren Rahmen: der erste",
                        "§7zeigt das 1. Tagesangebot, der zweite das 2.", "§7und so weiter. Ein Rechtsklick auf einen",
                        "§7markierten nimmt ihn wieder heraus.", "§7Zurück ins Menü: der Knopf im Chat.", "", "§e» Klick: markieren")));
        inventory.setItem(SLOT_ROTATE, named(Material.SUNFLOWER, "§fNeue Tagesangebote ziehen", List.of(
                "§7Der Händler bekommt sofort neue Angebote", "§7(sonst jeden Tag um 0 Uhr), die Rahmen", "§7zeigen sie gleich.", "",
                "§e» Shift + Klick: neu ziehen")));
        inventory.setItem(SLOT_CLEAR, named(Material.BUCKET, "§fAlle Markierungen aufheben", List.of(
                "§7Die Rahmen unten sind dann wieder leere,", "§7gewöhnliche Rahmen.", "", "§e» Shift + Klick: aufheben")));
        inventory.setItem(SLOT_FRAMES_HELP, named(Material.BOOK, "§fSo geht es", List.of(
                "§7Ein markierter Rahmen zeigt ein Stück des", "§7Angebots; den Namen sieht, wer hinschaut.",
                "§7Spieler können es nicht herausnehmen, drehen", "§7oder den Rahmen abbauen, es fällt nie heraus.",
                "§7Mehr Rahmen als Angebote: die letzten", "§7bleiben für den Tag leer.",
                "§7Hier stehen nur Rahmen in geladenen Chunks.")));
        List<OfferFrames.Marked> marked = OfferFrames.marked();
        int slot = FRAMES_FIRST;
        for (OfferFrames.Marked frame : marked) {
            // the last slot says so if not everything fits
            if (slot == FRAMES_LAST && marked.size() > FRAMES_LAST - FRAMES_FIRST + 1) {
                inventory.setItem(slot, named(Material.GRAY_DYE, "§7+" + (marked.size() - (FRAMES_LAST - FRAMES_FIRST)) + " weitere Rahmen",
                        List.of("§7Alle: §f/shopadmin rahmen liste")));
                break;
            }
            Location at = frame.at();
            frameSlots.put(slot, frame.id());
            inventory.setItem(slot++, named(frame.offer() == null ? Material.ITEM_FRAME : frame.offer().material(), "§eRahmen " + (frame.index() + 1), List.of(
                    frame.offer() == null ? "§7Heute leer: Es gibt weniger Angebote." : "§7Zeigt das " + (frame.index() + 1) + ". Tagesangebot.",
                    "§7" + at.getWorld().getName() + " " + at.getBlockX() + " " + at.getBlockY() + " " + at.getBlockZ(), "",
                    "§e» Klick: hingehen", "§e» Shift + Klick: Markierung aufheben")));
        }
        if (marked.isEmpty()) {
            inventory.setItem(31, named(Material.GRAY_DYE, "§7Noch kein Rahmen markiert", List.of("§7Häng Rahmen auf und markier sie oben links.")));
        }
    }

    // every good the Händler buys, the catalog's strongest extra decay first; by the catalog value, not the current one,
    // so a good stays in its slot while it is clicked up or down
    private static List<MarketItem> farmGoods() {
        return Market.all().stream().filter(item -> item.enabled() && item.sellable())
                .sorted(Comparator.comparingDouble(AdminView::catalogDecay).reversed().thenComparing(item -> item.material().name()))
                .toList();
    }

    private static double catalogDecay(MarketItem item) {
        MarketItem seed = Market.seed(item.material());
        return seed == null ? 1 : seed.sellDecay();
    }

    private void renderFarm() {
        inventory.setItem(SLOT_BACK, named(Material.ARROW, "§7Zurück", List.of()));
        List<MarketItem> goods = farmGoods();
        int perPage = HEADS_LAST - HEADS_FIRST + 1;
        int pages = Math.max(1, (goods.size() + perPage - 1) / perPage);
        farmPage = Math.max(0, Math.min(farmPage, pages - 1));
        for (int i = 0; i < perPage && farmPage * perPage + i < goods.size(); i++) {
            MarketItem item = goods.get(farmPage * perPage + i);
            farmSlots.put(HEADS_FIRST + i, item.material());
            inventory.setItem(HEADS_FIRST + i, farmItem(item));
        }
        if (goods.isEmpty()) inventory.setItem(22, named(Material.GRAY_DYE, "§7Der Händler kauft gerade nichts an", List.of()));
        if (farmPage > 0) inventory.setItem(FARM_PREV, named(Material.ARROW, "§7◀ Seite " + farmPage + " von " + pages, List.of()));
        if (farmPage < pages - 1) inventory.setItem(FARM_NEXT, named(Material.ARROW, "§7Seite " + (farmPage + 2) + " von " + pages + " ▶", List.of()));
        inventory.setItem(FARM_HELP, named(Material.BOOK, "§fSo geht es", List.of(
                "§7Jedes verkaufte Paket drückt den Ankauf um", "§7den Preisverfall beim Verkauf (Hauptseite,",
                "§7gerade ×" + factor(AdminSettings.sellStep()) + "), bei diesen Waren mal ihren",
                "§7Extra-Verfall: bei ×3 ist der Händler nach", "§7einem Drittel der Pakete gesättigt, und mit",
                "§7einer Farm verdient man dauerhaft ein Drittel.", "§7Die Erholung über die Zeit bleibt gleich.",
                "§7Spieler sehen nur \"Farm-Ware\" am Item.", "",
                "§7Kaufen, Hondo und Tagesangebote: unverändert.")));
    }

    private static ItemStack farmItem(MarketItem item) {
        MarketItem fresh = item.withDemand(0);
        int price = fresh.sellPrice();
        int saturated = fresh.payingBundles(FARM_COUNT_LIMIT);
        int half = 0;
        while (half < saturated && fresh.sellPriceAt(fresh.demandAfterSelling(half)) * 2 > price) half++;
        double decay = item.sellDecay();
        List<String> lore = new ArrayList<>();
        lore.add(decay > 1 ? "§7Extra-Verfall: §e×" + factor(decay) : "§7Extra-Verfall: §fkeiner");
        lore.add("§7Mit dem Preisverfall beim Verkauf: §f×" + factor(fresh.sellStep()));
        lore.add("§7Ankauf ohne Druck: §f" + Items.format(price) + " §7für " + item.amount() + " Stück");
        if (price > 0) {
            lore.add("§7Halber Preis nach §f" + Items.format((long) half * item.amount()) + " §7Stück,");
            lore.add(saturated >= FARM_COUNT_LIMIT ? "§7nie gesättigt"
                    : "§7gesättigt nach §f" + Items.format((long) saturated * item.amount()) + " §7Stück");
        }
        if (catalogDecay(item) != decay) lore.add("§7Katalog: ×" + factor(catalogDecay(item)));
        lore.add("");
        lore.add("§e» Links / Rechts: §f-0,5 / +0,5");
        lore.add("§e» Shift + Links: §fKatalogwert");
        ItemStack stack = new ItemStack(item.material());
        ItemMeta meta = stack.getItemMeta();
        if (item.displayName() != null) meta.customName(Text.of(item.displayName()));
        meta.lore(Text.lore(lore));
        stack.setItemMeta(meta);
        return stack;
    }

    // who looks at this menu (one player per view)
    private @Nullable Player viewer() {
        return inventory.getViewers().isEmpty() ? lastViewer : (Player) inventory.getViewers().getFirst();
    }

    private void renderPlayers() {
        inventory.setItem(SLOT_BACK, named(Material.ARROW, "§7Zurück", List.of()));
        if (players.isEmpty()) {
            inventory.setItem(22, named(Material.GRAY_DYE, "§7Niemand online", List.of()));
            return;
        }
        for (int i = 0; i < players.size() && HEADS_FIRST + i <= HEADS_LAST; i++) {
            PlayerRow row = players.get(i);
            int slot = HEADS_FIRST + i;
            headSlots.put(slot, row.uuid());
            List<String> lore = new ArrayList<>();
            lore.add("§7Konto: §f" + Items.format(row.money()));
            if (row.loan() > 0) lore.add("§7Offener Kredit: §f" + Items.format(row.loan()));
            if (row.debt() > 0) lore.add("§cSchulden: " + Items.format(row.debt()));
            lore.add("§7Letzte 24 h: Händler §f" + Items.format(row.shopSold()) + "§7, Kistenshop §f" + Items.format(row.chestSold())
                    + "§7, vom Staat §f" + Items.format(row.fromState()));
            if (row.jail()) lore.add("§cIm Gefängnis");
            else if (row.wanted()) lore.add("§cGesucht");
            lore.add("");
            lore.add("§e» Klick: letzte Buchungen im Chat");
            ItemStack head = named(Material.PLAYER_HEAD, "§f" + name(row.uuid()), lore);
            if (head.getItemMeta() instanceof SkullMeta meta) {
                OfflinePlayer owner = Bukkit.getOfflinePlayer(row.uuid());
                meta.setOwningPlayer(owner);
                head.setItemMeta(meta);
            }
            inventory.setItem(slot, head);
        }
    }

    private void renderAlerts() {
        inventory.setItem(SLOT_BACK, named(Material.ARROW, "§7Zurück", List.of()));
        if (alerts == null) return;
        List<String> income = new ArrayList<>(List.of("§7Händler-Ankauf + Kistenshop (nach Steuer)", "§7+ Förderung, Kopfgeld, Zinsen", ""));
        alerts.income().forEach(r -> income.add("§f" + name(r.uuid()) + " §7» §a" + Items.format(r.amount())));
        if (alerts.income().isEmpty()) income.add("§7Nichts.");
        inventory.setItem(20, named(Material.GOLD_INGOT, "§eMeiste Einnahmen", income));

        List<String> richest = new ArrayList<>(List.of("§7Kontostand jetzt", ""));
        alerts.richest().forEach(r -> richest.add("§f" + name(r.uuid()) + " §7» §a" + Items.format(r.amount())));
        if (alerts.richest().isEmpty()) richest.add("§7Nichts.");
        inventory.setItem(22, named(Material.EMERALD_BLOCK, "§eReichste Konten", richest));

        List<String> pairs = new ArrayList<>(List.of("§7Verkäufer ← Käufer, Summe (Anzahl).", "§7Viel Geld zwischen denselben zwei",
                "§7Spielern kann eine Verschiebung sein.", ""));
        alerts.chestPairs().forEach(p -> pairs.add("§f" + name(p.seller()) + " §7← §f" + name(p.buyer()) + " §7» §a"
                + Items.format(p.sum()) + " §7(" + p.count() + "×)"));
        if (alerts.chestPairs().isEmpty()) pairs.add("§7Nichts.");
        inventory.setItem(24, named(Material.CHEST, "§eKistenshop-Geschäfte", pairs));

        List<String> dumped = new ArrayList<>(List.of("§7Was an den Händler verkauft wurde", "§7(so entsteht Geld).", ""));
        alerts.dumped().forEach(d -> dumped.add("§f" + d.material() + " §7» §a" + Items.format(d.net()) + " §7für "
                + Items.format(d.quantity()) + " Stück"));
        if (alerts.dumped().isEmpty()) dumped.add("§7Nichts.");
        inventory.setItem(31, named(Material.HOPPER, "§eAnkauf nach Ware", dumped));
    }

    private void renderFlows() {
        inventory.setItem(SLOT_BACK, named(Material.ARROW, "§7Zurück", List.of()));
        if (flows == null) return;
        inventory.setItem(20, named(Material.LIME_DYE, "§aGeld entstanden: " + Items.format(flows.minted()), List.of(
                "§7Was der Händler in 24 h angekauft hat.", "§7Dazu kommt, was der Staat auszahlt (rechts).")));
        inventory.setItem(22, named(Material.RED_DYE, "§cGeld verschwunden: " + Items.format(flows.destroyed()), List.of(
                "§7Was beim Händler in 24 h gekauft wurde.", "§7Dazu kommen die Steuern (rechts).")));
        List<String> treasury = new ArrayList<>(List.of("§7Netto je Quelle, + rein, - raus", ""));
        long total = 0;
        for (Map.Entry<Treasury.Source, Long> entry : flows.treasury().entrySet()) {
            long amount = entry.getValue();
            total += amount;
            treasury.add("§f" + entry.getKey().label() + " §7» " + (amount >= 0 ? "§a+" : "§c") + Items.format(amount));
        }
        if (flows.treasury().isEmpty()) treasury.add("§7Keine Buchungen.");
        treasury.add("");
        treasury.add("§7Zusammen: " + (total >= 0 ? "§a+" : "§c") + Items.format(total));
        inventory.setItem(24, named(Material.GOLD_BLOCK, "§eStaatskasse (24 h)", treasury));
        List<String> supply = new ArrayList<>(List.of("§7Auf allen Konten jetzt: §f" + Items.format(flows.accounts()), "",
                "§7Geld der Spieler laut Tagesmessung", "§7(Konten, Festgeld, Anleihen, Teams, minus Kredite):"));
        for (long[] day : flows.supply()) {
            supply.add("§7" + LocalDate.ofEpochDay(day[0]).format(DateTimeFormatter.ofPattern("dd.MM.")) + " §f" + Items.format(day[1]));
        }
        if (flows.supply().isEmpty()) supply.add("§7Noch keine Messung.");
        inventory.setItem(31, named(Material.BOOK, "§eGeldmenge", supply));
    }

    private ItemStack infoItem() {
        List<String> lore = new ArrayList<>();
        lore.add("§7Saison-Tag: §f" + SeasonReset.seasonDay() + " §7(seit " + SeasonReset.startDay() + ")");
        lore.add("§7Staatskasse frei: §f" + Items.format(Math.max(0, info.free())) + " Schilling");
        lore.add("§7Pleite unter §f" + Items.format(info.brokeBelow()) + "§7, erholt ab §f" + Items.format(info.recoveredAt()));
        lore.add("§7Staat: " + (Bankruptcy.isBroke() ? "§cpleite" : "§azahlungsfähig"));
        lore.add("§7Steuerfaktor: §f" + String.format(Locale.GERMANY, "%.2f", Economy.factor()) + " §7(" + Text.strip(Economy.levelWord()) + ")");
        lore.add("§7Auf allen Konten: §f" + Items.format(info.accounts()));
        lore.add("§7Kredite offen: §f" + info.loanCount() + " §7über §f" + Items.format(info.loansOpen())
                + (info.debt() > 0 ? " §8| §cSchulden " + Items.format(info.debt()) : ""));
        lore.add("§7Festgeld: §f" + Items.format(info.depositsOwed()) + " §8| §7Anleihen: §f" + Items.format(info.bondsOwed()));
        lore.add("§7Casinokasse: §f" + Items.format(Casino.balance()) + " §7(Start " + Items.format(Casino.startCapital()) + ")");
        lore.add("§7Casino 24 h an Spieler: " + (info.casinoNet() >= 0 ? "§a+" : "§c") + Items.format(info.casinoNet()) + " §7netto");
        if (info.casinoTop() != null) {
            int limit = Casino.dailyLimit();
            boolean atLimit = limit > 0 && info.casinoTop().amount() >= limit;
            lore.add("§7  Meiste: §f" + name(info.casinoTop().uuid()) + " §a+" + Items.format(info.casinoTop().amount())
                    + (limit > 0 ? " §7von §f" + Items.format(limit) : "") + (atLimit ? " §c(Limit)" : ""));
        }
        lore.add("§7Saisonreset: " + (info.resetPending() == null ? "§fnicht vorgemerkt" : "§cvorgemerkt §7(" + info.resetPending() + ")"));
        long stops = STOP_SLOTS.values().stream().filter(AdminSettings::stopped).count();
        if (stops > 0) lore.add("§c§l" + stops + " Notfall-Schalter aktiv");
        lore.add("");
        lore.add("§e» Shift + Rechts: §fSaisonstart auf heute setzen");
        lore.add("§7(z. B. am Eröffnungstag, wenn der Server vorher");
        lore.add("§7schon zum Einrichten lief)");
        return named(Material.GOLD_INGOT, "§6Wirtschaft", lore);
    }

    private static List<String> taxLore(double effective, @Nullable String extra) {
        List<String> lore = new ArrayList<>(List.of("§7Grundwert mal Steuerfaktor, gerade §f" + percent(effective) + "§7.",
                "§7Steigt und fällt mit der Wirtschaft."));
        if (extra != null) lore.add(extra);
        return lore;
    }

    private static ItemStack setting(Material icon, String name, List<String> description, String controls) {
        List<String> lore = new ArrayList<>(description);
        lore.add("");
        lore.add("§e» Links / Rechts: §f" + controls);
        lore.add("§e» Shift + Links: §fStandard");
        return named(icon, name, lore);
    }

    private static String factor(double value) {
        return String.format(Locale.GERMANY, "%.2f", value);
    }

    private static String hours(double hours) {
        return hours == Math.rint(hours) ? String.valueOf((long) hours) : String.format(Locale.GERMANY, "%.1f", hours);
    }

    private static String name(UUID uuid) {
        String name = Bukkit.getOfflinePlayer(uuid).getName();
        return name != null ? name : uuid.toString().substring(0, 8);
    }


    /* clicks (main thread) */

    public void handleClick(@NotNull InventoryClickEvent event, @NotNull Player player) {
        event.setCancelled(true);
        if (event.getClickedInventory() != inventory || busy) return;
        if (!PermissionsUtil.isPlayerAdmin(player)) {
            player.closeInventory();
            return;
        }
        ClickType click = event.getClick();
        int slot = event.getRawSlot();
        if (slot == SLOT_CLOSE) {
            Tasks.sync(player::closeInventory);
            return;
        }
        // the season begins today (opening day after a setup phase)
        if (slot == SLOT_INFO && click == ClickType.SHIFT_RIGHT) {
            load(player, () -> {
                SeasonReset.startToday(player.getName());
                return info();
            }, fresh -> {
                info = fresh;
                player.sendMessage(Main.getChatPrefix() + "§fDie Saison beginnt jetzt heute §7(Tag 1)§f.");
                HondoView.refreshAll();
            });
            return;
        }
        if (page == Page.FRAMES && slot != SLOT_BACK) {
            framesClicked(player, slot, click == ClickType.SHIFT_LEFT || click == ClickType.SHIFT_RIGHT);
            return;
        }
        if (page == Page.FARM && slot != SLOT_BACK) {
            farmClicked(player, slot, click);
            return;
        }
        if (page != Page.MAIN) {
            if (slot == SLOT_BACK) {
                load(player, AdminView::info, fresh -> {
                    info = fresh;
                    page = Page.MAIN;
                });
                return;
            }
            UUID target = page == Page.PLAYERS ? headSlots.get(slot) : null;
            if (target != null) {
                String who = name(target);
                Tasks.supplyAsync(() -> statement(target), lines -> {
                    player.sendMessage(Main.getChatPrefix() + "§fLetzte Buchungen von §e" + who + "§f:");
                    if (lines.isEmpty()) player.sendMessage("§7Keine.");
                    lines.forEach(player::sendMessage);
                });
            }
            return;
        }
        if (slot == SLOT_FRAMES) {
            page = Page.FRAMES;
            render();
            player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 0.6f, 1.2f);
            return;
        }
        if (slot == SLOT_FARM) {
            page = Page.FARM;
            farmPage = 0;
            render();
            player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 0.6f, 1.2f);
            return;
        }
        if (slot == SLOT_PLAYERS) {
            List<UUID> online = Bukkit.getOnlinePlayers().stream().map(Player::getUniqueId).toList();
            load(player, () -> players(online), rows -> {
                players = rows;
                page = Page.PLAYERS;
            });
            return;
        }
        if (slot == SLOT_ALERTS) {
            load(player, AdminView::alerts, result -> {
                alerts = result;
                page = Page.ALERTS;
            });
            return;
        }
        if (slot == SLOT_FLOWS) {
            load(player, AdminView::flows, result -> {
                flows = result;
                page = Page.FLOWS;
            });
            return;
        }
        String stopKey = STOP_SLOTS.get(slot);
        if (stopKey != null) {
            boolean stopped = AdminSettings.stopped(stopKey);
            // stopping needs a shift click (no accident), releasing a plain one
            if (!stopped && click != ClickType.SHIFT_LEFT && click != ClickType.SHIFT_RIGHT) return;
            store(player, stopKey, stopped ? null : "true");
            return;
        }
        boolean reset = click == ClickType.SHIFT_LEFT;
        boolean up = click == ClickType.RIGHT;
        if (!reset && click != ClickType.LEFT && !up) return;
        // the start capital moves money (the difference goes into or out of the till), not just a value
        if (slot == SLOT_CASINO_CAPITAL) {
            int wanted = reset ? ConfigManager.getManager().getCasinoStartCapital()
                    : Casino.startCapital() + (up ? CASINO_CAPITAL_STEP : -CASINO_CAPITAL_STEP);
            int[] now = new int[1];
            load(player, () -> {
                now[0] = Casino.setStartCapital(wanted, reset, player.getName());
                return info();
            }, fresh -> {
                info = fresh;
                player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 0.6f, 1.2f);
                if (now[0] != Math.max(0, Math.min(AdminSettings.CASINO_START_CAPITAL_MAX, wanted))) {
                    player.sendMessage(Main.getChatPrefix() + "§fDie Casinokasse hatte nicht genug, das Startkapital ist jetzt §e"
                            + Items.format(now[0]) + "§f.");
                }
            });
            return;
        }
        String key;
        String value;
        switch (slot) {
            case SLOT_NETHERITE -> {
                key = AdminSettings.NETHERITE_MODE;
                AdminSettings.NetheriteMode[] modes = AdminSettings.NetheriteMode.values();
                int next = Math.floorMod(AdminSettings.netheriteMode().ordinal() + (up ? 1 : -1), modes.length);
                value = modes[next] == AdminSettings.NetheriteMode.AUTO ? null : modes[next].name();
            }
            case SLOT_NETHERITE_LIMIT -> {
                key = AdminSettings.NETHERITE_PER_DAY;
                value = String.valueOf(Math.max(AdminSettings.NETHERITE_PER_DAY_DEFAULT, Math.min(16, AdminSettings.netheritePerDay() + (up ? 1 : -1))));
            }
            case SLOT_DIAMOND -> {
                key = AdminSettings.DIAMOND_EARLY;
                value = AdminSettings.diamondEarly() ? "false" : null;
            }
            case SLOT_WITHDRAW -> {
                key = AdminSettings.CASH_WITHDRAW_TAX;
                value = tax(AdminSettings.cashWithdrawTax(), up);
            }
            case SLOT_DEPOSIT -> {
                key = AdminSettings.CASH_DEPOSIT_TAX;
                value = tax(AdminSettings.cashDepositTax(), up);
            }
            case SLOT_SATURATION -> {
                key = AdminSettings.SATURATED_HOURS;
                value = String.valueOf(Math.max(1, Math.min(72, Math.round(AdminSettings.saturatedHours()) + (up ? 1 : -1))));
            }
            case SLOT_LOANS -> {
                key = AdminSettings.LOANS_OPEN;
                value = AdminSettings.loansOpen() ? "false" : null;
            }
            case SLOT_SELL_STEP -> {
                key = AdminSettings.SELL_STEP;
                double next = Math.round((AdminSettings.sellStep() + (up ? 0.25 : -0.25)) * 4) / 4.0;
                value = String.valueOf(Math.max(1, Math.min(3, next)));
            }
            case SLOT_AI -> {
                key = AdminSettings.AI_REVIEW;
                value = AdminSettings.aiReview() ? "false" : "true";
            }
            case SLOT_CASINO_LIMIT -> {
                // in the menu at least one step: "no limit" only through the config, never by one click too many
                key = AdminSettings.CASINO_DAILY_LIMIT;
                int current = Casino.dailyLimit();
                int next = current <= 0 ? (up ? CASINO_LIMIT_MAX : CASINO_LIMIT_STEP)
                        : (current / CASINO_LIMIT_STEP + (up ? 1 : -1)) * CASINO_LIMIT_STEP;
                value = String.valueOf(Math.max(CASINO_LIMIT_STEP, Math.min(CASINO_LIMIT_MAX, next)));
            }
            case SLOT_MIN_TRADE -> {
                key = AdminSettings.MIN_TRADE_PER_PLAYER;
                int next = (AdminSettings.minTradePerPlayer() / MIN_TRADE_STEP + (up ? 1 : -1)) * MIN_TRADE_STEP;
                value = String.valueOf(Math.max(0, Math.min(AdminSettings.MIN_TRADE_PER_PLAYER_MAX, next)));
            }
            default -> {
                return;
            }
        }
        store(player, key, reset ? null : value);
    }

    private void framesClicked(Player player, int slot, boolean shift) {
        if (slot == SLOT_MARK) {
            if (!OfferFrames.toggleMarking(player)) {
                render();
                return;
            }
            // the frames are clicked in the world: out of the menu, with a button in the chat to come back
            Tasks.sync(player::closeInventory);
            player.sendMessage(Main.getChatPrefix() + "§fRahmen markieren ist §aan§f.");
            OfferFrames.explain(player);
            player.sendMessage(Text.section("§e» ").append(Component.text("[Fertig, zurück ins Menü]", NamedTextColor.GREEN)
                    .clickEvent(ClickEvent.runCommand("/wirtschaft rahmen"))
                    .hoverEvent(HoverEvent.showText(Component.text("Beendet das Markieren und zeigt die markierten Rahmen.")))));
            player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 1f, 2f);
            return;
        }
        if (slot == SLOT_ROTATE) {
            if (!shift) return;
            load(player, () -> {
                Market.rotate();
                return info();
            }, fresh -> {
                info = fresh;
                ShopView.refreshAll();
                OfferFrames.refresh();
                player.sendMessage(Main.getChatPrefix() + "§fDer Händler hat neue Tagesangebote.");
                player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 0.6f, 1.2f);
            });
            return;
        }
        if (slot == SLOT_CLEAR) {
            if (!shift) return;
            player.sendMessage(Main.getChatPrefix() + "§f" + OfferFrames.clear() + " Rahmen sind nicht mehr markiert und wieder leer.");
            render();
            return;
        }
        UUID frame = frameSlots.get(slot);
        if (frame == null) return;
        if (shift) {
            if (OfferFrames.unmark(frame)) player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_BASS, 1f, 1.2f);
            render();
            return;
        }
        for (OfferFrames.Marked marked : OfferFrames.marked()) {
            if (!marked.id().equals(frame)) continue;
            Location to = marked.at();
            to.setYaw(player.getLocation().getYaw());
            to.setPitch(player.getLocation().getPitch());
            Tasks.sync(() -> {
                player.closeInventory();
                player.teleport(to);
            });
            return;
        }
        // gone meanwhile
        render();
    }

    private void farmClicked(Player player, int slot, ClickType click) {
        if (slot == FARM_PREV || slot == FARM_NEXT) {
            farmPage += slot == FARM_NEXT ? 1 : -1;
            render();
            return;
        }
        Material material = farmSlots.get(slot);
        boolean reset = click == ClickType.SHIFT_LEFT;
        boolean up = click == ClickType.RIGHT;
        if (material == null || (!reset && click != ClickType.LEFT && !up)) return;
        String admin = player.getName();
        boolean[] changed = new boolean[1];
        load(player, () -> {
            // from the database's value, not the menu's: another admin may have changed it meanwhile
            Market.reload();
            MarketItem item = Market.get(material);
            if (item == null) return info();
            double next = reset ? catalogDecay(item)
                    : Math.round((item.sellDecay() + (up ? SELL_DECAY_STEP : -SELL_DECAY_STEP)) * 2) / 2.0;
            next = Math.max(1, Math.min(MarketItem.MAX_SELL_DECAY, next));
            if (next != item.sellDecay() && MarketRepository.update(material, "sell_decay", next)) {
                MarketRepository.logAdjustment(LocalDate.now(Market.ZONE), material, "sell_decay", item.sellDecay(), next, "per /wirtschaft", admin);
                Market.reload();
                changed[0] = true;
            }
            return info();
        }, fresh -> {
            info = fresh;
            if (!changed[0]) return;
            player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 0.6f, 1.2f);
            ShopView.refreshAll();
        });
    }

    // stores a setting on a worker, then shows the menu again
    private void store(Player player, String key, @Nullable String value) {
        load(player, () -> {
            AdminSettings.set(key, value, player.getName());
            return info();
        }, fresh -> {
            info = fresh;
            player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 0.6f, 1.2f);
            // the counters and menus show the new rules right away
            HondoView.refreshAll();
            ShopView.refreshAll();
        });
    }

    // runs the work on a worker; on the main thread applies the result and renders (a failure leaves everything as it was)
    private <T> void load(Player player, Supplier<T> work, Consumer<T> apply) {
        busy = true;
        Tasks.supplyAsync(() -> {
            try {
                return Optional.ofNullable(work.get());
            } catch (RuntimeException e) {
                Main.getInstance().getSLF4JLogger().warn("admin menu: {}", e.toString());
                return null;
            }
        }, result -> {
            busy = false;
            if (result == null) {
                ShopView.fail(player, "§fDas ging gerade nicht, versuch es gleich nochmal.");
                return;
            }
            result.ifPresent(apply);
            if (player.getOpenInventory().getTopInventory() == inventory) render();
        });
    }

    // whole percent steps between 0 and 50 %
    private static String tax(double current, boolean up) {
        double next = Math.round((current + (up ? TAX_STEP : -TAX_STEP)) * 100) / 100.0;
        return String.valueOf(Math.max(0, Math.min(0.5, next)));
    }

}

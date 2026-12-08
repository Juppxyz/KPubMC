package xyz.jupp.minecraft.economy;

import org.bukkit.Material;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.database.Database;
import xyz.jupp.minecraft.config.ConfigManager;

import java.sql.Connection;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Tables market_items, market_rotation and market_transactions. Every method is blocking.
 * Trades lock the catalog row, so parallel trades of the same item are priced one after another.
 */
public final class MarketRepository {

    private MarketRepository() {}

    public enum Outcome { OK, INSUFFICIENT_FUNDS, PRICE_CHANGED, UNAVAILABLE, LIMIT, ALREADY, SATURATED }

    /** Result of a trade; item is the catalog entry with the new demand (null if the item does not exist). */
    public record Trade(Outcome outcome, int net, int tax, @Nullable MarketItem item) {}

    // columns /shopadmin may change, with their SQL type check done by the database
    public static final Map<String, String> EDITABLE_COLUMNS = Map.ofEntries(
            Map.entry("preis", "base_price"),
            Map.entry("min", "min_price"),
            Map.entry("max", "max_price"),
            Map.entry("menge", "amount"),
            Map.entry("ankauf", "sell_ratio"),
            Map.entry("elastizitaet", "elasticity"),
            Map.entry("kategorie", "category"),
            Map.entry("fest", "core"),
            Map.entry("gewicht", "rotation_weight"),
            Map.entry("aktiv", "enabled"),
            Map.entry("kaufbar", "buyable"),
            Map.entry("verkaufbar", "sellable"),
            Map.entry("limit", "hourly_limit"),
            Map.entry("name", "display_name"),
            Map.entry("beschreibung", "description"),
            Map.entry("steuerklasse", "tax_class"),
            Map.entry("notverkauf", "emergency_sale"),
            Map.entry("verfall", "sell_decay"));

    private static final String COLUMNS = "material, category, display_name, description, amount, base_price, min_price, "
            + "max_price, elasticity, sell_ratio, buyable, sellable, core, rotation_weight, enabled, demand, tax_class, sell_decay";

    private static @Nullable MarketItem map(ResultSet row) throws SQLException {
        Material material = Material.matchMaterial(row.getString("material"));
        Category category = Category.parse(row.getString("category"));
        if (material == null || category == null) {
            Main.getInstance().getSLF4JLogger().warn("Skipping market item {} with unknown material or category {}",
                    row.getString("material"), row.getString("category"));
            return null;
        }
        return new MarketItem(material, category,
                row.getString("display_name"),
                row.getString("description"),
                row.getInt("amount"),
                row.getInt("base_price"),
                row.getObject("min_price", Integer.class),
                row.getObject("max_price", Integer.class),
                row.getDouble("elasticity"),
                row.getDouble("sell_ratio"),
                row.getBoolean("buyable"),
                row.getBoolean("sellable"),
                row.getBoolean("core"),
                row.getInt("rotation_weight"),
                row.getBoolean("enabled"),
                row.getDouble("demand"),
                TaxClass.parse(row.getString("tax_class")),
                row.getDouble("sell_decay"));
    }


    /* catalog */

    public static List<MarketItem> loadAll() {
        return Database.query("SELECT " + COLUMNS + " FROM market_items", MarketRepository::map)
                .stream().filter(Objects::nonNull).toList();
    }

    /** Version of the start catalog the database contains; -1 if unknown (databases from before the versioning). */
    public static int catalogVersion() {
        String value = Database.queryOne("SELECT value FROM market_meta WHERE key = 'catalog_version'", row -> row.getString(1));
        return value == null ? -1 : Integer.parseInt(value);
    }

    public static @Nullable String meta(@NotNull String key) {
        return Database.queryOne("SELECT value FROM market_meta WHERE key = ?", row -> row.getString(1), key);
    }

    public static void setMeta(@NotNull String key, @NotNull String value) {
        Database.update("INSERT INTO market_meta (key, value) VALUES (?, ?) ON CONFLICT (key) DO UPDATE SET value = EXCLUDED.value", key, value);
    }

    public static void setCatalogVersion(int version) {
        Database.update("INSERT INTO market_meta (key, value) VALUES ('catalog_version', ?) ON CONFLICT (key) DO UPDATE SET value = EXCLUDED.value",
                String.valueOf(version));
    }

    /**
     * Once per database: every good reacts a quarter less to demand (16 to 25 pieces moved the price too much).
     * Runs before the catalog seed, whose defaults are already eased. Returns the eased goods, 0 if already done.
     */
    public static int easeElasticityOnce(double factor) {
        return Database.inTransaction(connection -> {
            if (Database.update(connection, "INSERT INTO market_meta (key, value) VALUES ('elasticity_eased', ?) ON CONFLICT (key) DO NOTHING",
                    String.valueOf(factor)) == 0) return 0;
            return Database.update(connection, "UPDATE market_items SET elasticity = elasticity * ?", factor);
        });
    }

    /** Once per database (the key in market_meta): sets these sell ratios; returns the goods changed, 0 if already done. */
    public static int setSellRatiosOnce(@NotNull String key, @NotNull java.util.Map<Material, Double> ratios) {
        return Database.inTransaction(connection -> {
            if (Database.update(connection, "INSERT INTO market_meta (key, value) VALUES (?, '1') ON CONFLICT (key) DO NOTHING", key) == 0) return 0;
            int changed = 0;
            for (java.util.Map.Entry<Material, Double> entry : ratios.entrySet()) {
                // only lower: a value an admin or the review already set lower stays
                Double old = Database.queryOne(connection, "SELECT sell_ratio FROM market_items WHERE material = ? FOR UPDATE",
                        row -> row.getDouble(1), entry.getKey().name());
                if (old == null || old <= entry.getValue()) continue;
                Database.update(connection, "UPDATE market_items SET sell_ratio = ? WHERE material = ?", entry.getValue(), entry.getKey().name());
                Database.update(connection, "INSERT INTO market_adjustments (day, material, field, old_value, new_value, reason, source) VALUES (?, ?, ?, ?, ?, ?, ?)",
                        Date.valueOf(LocalDate.now(Market.ZONE)), entry.getKey().name(), "sell_ratio", MarketReview.exact(old),
                        MarketReview.exact(entry.getValue()), "Ankauf von Farm-Gütern gesenkt (2026-11)", "Katalog");
                changed++;
            }
            return changed;
        });
    }

    /**
     * Once per database (the key in market_meta): the extra sell decay of these goods (the start catalog's farm goods),
     * each change logged; returns the goods changed, 0 if already done or nothing differed.
     */
    public static int setSellDecayOnce(@NotNull String key, @NotNull java.util.Map<Material, Double> decays) {
        // nothing to set (a catalog without values, or it could not be read): not marked as done, a later one still applies
        if (decays.isEmpty()) return 0;
        return Database.inTransaction(connection -> {
            if (Database.update(connection, "INSERT INTO market_meta (key, value) VALUES (?, '1') ON CONFLICT (key) DO NOTHING", key) == 0) return 0;
            int changed = 0;
            for (java.util.Map.Entry<Material, Double> entry : decays.entrySet()) {
                Double old = Database.queryOne(connection, "SELECT sell_decay FROM market_items WHERE material = ? FOR UPDATE",
                        row -> row.getDouble(1), entry.getKey().name());
                if (old == null || old.doubleValue() == entry.getValue()) continue;
                Database.update(connection, "UPDATE market_items SET sell_decay = ? WHERE material = ?", entry.getValue(), entry.getKey().name());
                Database.update(connection, "INSERT INTO market_adjustments (day, material, field, old_value, new_value, reason, source) VALUES (?, ?, ?, ?, ?, ?, ?)",
                        Date.valueOf(LocalDate.now(Market.ZONE)), entry.getKey().name(), "sell_decay", MarketReview.exact(old),
                        MarketReview.exact(entry.getValue()), "Extra-Verfall für Farm-Waren (2026-12)", "Katalog");
                changed++;
            }
            return changed;
        });
    }

    /**
     * Once per database (the key in market_meta): base price and sell ratio (in thousandths) of these goods, each change
     * logged like any other; returns the goods changed, 0 if already done.
     */
    public static int setPricesOnce(@NotNull String key, @NotNull java.util.Map<Material, int[]> prices) {
        return Database.inTransaction(connection -> {
            if (Database.update(connection, "INSERT INTO market_meta (key, value) VALUES (?, '1') ON CONFLICT (key) DO NOTHING", key) == 0) return 0;
            int changed = 0;
            for (java.util.Map.Entry<Material, int[]> entry : prices.entrySet()) {
                String material = entry.getKey().name();
                double ratio = entry.getValue()[1] / 1000.0;
                Object[] old = Database.queryOne(connection, "SELECT base_price, sell_ratio FROM market_items WHERE material = ? FOR UPDATE",
                        row -> new Object[]{row.getInt(1), row.getDouble(2)}, material);
                if (old == null) continue;
                Database.update(connection, "UPDATE market_items SET base_price = ?, sell_ratio = ? WHERE material = ?", entry.getValue()[0], ratio, material);
                for (Object[] change : new Object[][]{{"base_price", old[0], entry.getValue()[0]}, {"sell_ratio", old[1], ratio}}) {
                    Database.update(connection, "INSERT INTO market_adjustments (day, material, field, old_value, new_value, reason, source) VALUES (?, ?, ?, ?, ?, ?, ?)",
                            Date.valueOf(LocalDate.now(Market.ZONE)), material, change[0], MarketReview.exact(change[1]), MarketReview.exact(change[2]),
                            "Hondos Preise neu (2026-11)", "Katalog");
                }
                changed++;
            }
            return changed;
        });
    }

    /**
     * Once per database (the key in market_meta): new base prices for these goods. The sell ratio stays as the database
     * has it (the AI review or an admin may have lowered it), unless the good is in keepBuyBack: then it is scaled so the
     * shop's buy-back per bundle stays what it was. A min or max price that no longer fits the new base price (min above
     * it, max under twice of it) goes back to its default. Each change logged like any other; returns the goods changed,
     * 0 if already done.
     */
    public static int setBasePricesOnce(@NotNull String key, @NotNull Map<Material, Integer> prices,
                                        @NotNull java.util.Set<Material> keepBuyBack, @NotNull String reason) {
        return Database.inTransaction(connection -> {
            if (Database.update(connection, "INSERT INTO market_meta (key, value) VALUES (?, '1') ON CONFLICT (key) DO NOTHING", key) == 0) return 0;
            Date today = Date.valueOf(LocalDate.now(Market.ZONE));
            int changed = 0;
            for (Map.Entry<Material, Integer> entry : prices.entrySet()) {
                String material = entry.getKey().name();
                int base = entry.getValue();
                Object[] old = Database.queryOne(connection, "SELECT base_price, sell_ratio, min_price, max_price FROM market_items WHERE material = ? FOR UPDATE",
                        row -> new Object[]{row.getInt(1), row.getDouble(2), row.getObject(3, Integer.class), row.getObject(4, Integer.class)}, material);
                if (old == null) continue;
                int oldBase = (int) old[0];
                double oldRatio = (double) old[1];
                double ratio = keepBuyBack.contains(entry.getKey())
                        ? Math.min(0.9, Math.round(oldRatio * oldBase / base * 10_000) / 10_000.0) : oldRatio;
                Integer min = old[2] != null && (int) old[2] > base ? null : (Integer) old[2];
                Integer max = old[3] != null && (int) old[3] < base * 2 ? null : (Integer) old[3];
                Database.update(connection, "UPDATE market_items SET base_price = ?, sell_ratio = ?, min_price = ?, max_price = ? WHERE material = ?",
                        base, ratio, min, max, material);
                Object[][] changes = {{"base_price", oldBase, base}, {"sell_ratio", oldRatio, ratio}, {"min_price", old[2], min}, {"max_price", old[3], max}};
                for (Object[] change : changes) {
                    if (Objects.equals(change[1], change[2])) continue;
                    Database.update(connection, "INSERT INTO market_adjustments (day, material, field, old_value, new_value, reason, source) VALUES (?, ?, ?, ?, ?, ?, ?)",
                            today, material, change[0], MarketReview.exact(change[1]), MarketReview.exact(change[2]), reason, "Katalog");
                }
                changed++;
            }
            return changed;
        });
    }

    public static int count() {
        Integer count = Database.queryOne("SELECT COUNT(*) FROM market_items", row -> row.getInt(1));
        return count == null ? 0 : count;
    }

    /** Inserts the item unless the material already exists; true if inserted. */
    public static boolean insert(@NotNull MarketItem item) {
        return Database.update("INSERT INTO market_items (" + COLUMNS + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
                        + "ON CONFLICT (material) DO NOTHING",
                item.material().name(), item.category().name(), item.displayName(), item.description(), item.amount(),
                item.basePrice(), item.minPrice(), item.maxPrice(), item.elasticity(), item.sellRatio(), item.buyable(),
                item.sellable(), item.core(), item.rotationWeight(), item.enabled(), item.demand(),
                item.taxClassOverride() == null ? null : item.taxClassOverride().name(), item.sellDecay()) > 0;
    }

    /** Sets one editable column (see {@link #EDITABLE_COLUMNS}); false if the material is not in the catalog. */
    public static boolean update(@NotNull Material material, @NotNull String column, @Nullable Object value) {
        if (!EDITABLE_COLUMNS.containsValue(column)) throw new IllegalArgumentException("not editable: " + column);
        return Database.update("UPDATE market_items SET " + column + " = ?, updated_at = now() WHERE material = ?",
                value, material.name()) > 0;
    }

    public static void resetDemand(@Nullable Material material) {
        if (material == null) {
            Database.update("UPDATE market_items m SET demand = 0 FROM (" + LOCK_ALL_IN_ORDER + ") s WHERE m.material = s.material");
        } else {
            Database.update("UPDATE market_items SET demand = 0 WHERE material = ?", material.name());
        }
    }

    // Hondo's exchanges lock two rows in material order; statements over many rows lock in the same order,
    // otherwise both could wait for each other
    private static final String LOCK_ALL_IN_ORDER = "SELECT material FROM market_items ORDER BY material COLLATE \"C\" FOR UPDATE";

    /** Moves every demand towards 0; tiny rests are set to 0. */
    public static void decayDemand(double factor) {
        Database.update("UPDATE market_items m SET demand = CASE WHEN abs(m.demand * ?) < 0.05 THEN 0 ELSE m.demand * ? END "
                        + "FROM (" + LOCK_ALL_IN_ORDER + ") s WHERE m.material = s.material AND m.demand <> 0",
                factor, factor);
    }


    /* daily offers */

    public static List<Material> loadRotation(@NotNull LocalDate day) {
        return Database.query("SELECT material FROM market_rotation WHERE day = ? ORDER BY slot",
                row -> Material.matchMaterial(row.getString(1)), Date.valueOf(day)).stream().filter(Objects::nonNull).toList();
    }

    public static void saveRotation(@NotNull LocalDate day, @NotNull List<Material> materials) {
        Database.inTransaction(connection -> {
            Database.update(connection, "DELETE FROM market_rotation WHERE day = ?", Date.valueOf(day));
            for (int slot = 0; slot < materials.size(); slot++) {
                Database.update(connection, "INSERT INTO market_rotation (day, slot, material) VALUES (?, ?, ?)",
                        Date.valueOf(day), slot, materials.get(slot).name());
            }
            return null;
        });
    }


    /* trades */

    static @Nullable MarketItem lock(Connection connection, Material material) throws SQLException {
        return Database.queryOne(connection, "SELECT " + COLUMNS + " FROM market_items WHERE material = ? FOR UPDATE",
                MarketRepository::map, material.name());
    }

    /**
     * Buys n bundles. expectedNet and expectedTax are what the player saw; if the current price or tax differs (the tax
     * factor moved meanwhile), nothing happens and PRICE_CHANGED is returned (null skips the check).
     */
    public static Trade buy(@NotNull UUID player, @NotNull Material material, int bundles, double discount,
                            @Nullable Integer expectedNet, @Nullable Integer expectedTax) {
        if (AdminSettings.stopped(AdminSettings.STOP_SHOP_BUY)) return new Trade(Outcome.UNAVAILABLE, 0, 0, null);
        Trade trade = Database.inTransaction(connection -> {
            MarketItem item = lock(connection, material);
            if (item == null || !item.enabled() || !item.buyable()) return new Trade(Outcome.UNAVAILABLE, 0, 0, item);
            // the catalog row is locked: parallel purchases of the same item are checked one after another
            if (boughtLastHour(connection, player, material) + bundles * item.amount() > Market.hourlyLimitItems(item)) {
                return new Trade(Outcome.LIMIT, 0, 0, item);
            }

            int net = item.buyTotal(bundles, discount);
            int tax = Taxes.taxOn(net, item.taxClass());
            if ((expectedNet != null && expectedNet != net) || (expectedTax != null && expectedTax != tax)) {
                return new Trade(Outcome.PRICE_CHANGED, net, tax, item);
            }

            if (Database.update(connection, "UPDATE players SET money = money - ? WHERE uuid = ? AND money >= ?",
                    net + tax, player, net + tax) == 0) {
                return new Trade(Outcome.INSUFFICIENT_FUNDS, net, tax, item);
            }
            double demand = item.demand() + bundles;
            Database.update(connection, "UPDATE market_items SET demand = ? WHERE material = ?", demand, material.name());
            logTrade(connection, player, material, "BUY", bundles * item.amount(), net, tax);
            Treasury.deposit(connection, Treasury.Source.TRADE_TAX, tax, player);
            return new Trade(Outcome.OK, net, tax, item.withDemand(demand));
        });
        if (trade.outcome() == Outcome.OK) Treasury.committed(trade.tax());
        return trade;
    }

    /** Sells n bundles (the items were already taken from the player). expectedNet as in {@link #buy}. */
    public static Trade sell(@NotNull UUID player, @NotNull Material material, int bundles, @Nullable Integer expectedNet) {
        if (AdminSettings.stopped(AdminSettings.STOP_SHOP_SELL)) return new Trade(Outcome.UNAVAILABLE, 0, 0, null);
        return Database.inTransaction(connection -> {
            MarketItem item = lock(connection, material);
            if (item == null || !item.enabled() || !item.sellable()) return new Trade(Outcome.UNAVAILABLE, 0, 0, item);

            // saturated: nothing is taken; bundles that would pay nothing (others sold meanwhile) are never taken either
            int paying = item.payingBundles(bundles);
            if (paying == 0) return new Trade(item.saturated() ? Outcome.SATURATED : Outcome.UNAVAILABLE, 0, 0, item);
            if (paying < bundles) return new Trade(Outcome.PRICE_CHANGED, item.sellTotal(paying), 0, item);
            int payout = item.sellTotal(bundles);
            if (expectedNet != null && expectedNet != payout) return new Trade(Outcome.PRICE_CHANGED, payout, 0, item);

            if (Database.update(connection, "UPDATE players SET money = money + ? WHERE uuid = ?", payout, player) == 0) {
                return new Trade(Outcome.UNAVAILABLE, payout, 0, item);
            }
            // a sold bundle lowers the demand by the admins' factor (above 1: the buy-back falls faster than buying raises it),
            // farm goods by their extra factor on top
            double demand = item.demandAfterSelling(bundles);
            // the next bundle would pay nothing: the good is saturated and stays so for the admins' saturation hours
            if (item.sellPriceAt(demand) == 0) {
                demand = item.withDemand(demand).saturatedDemand(ConfigManager.getManager().getDemandHalfLifeHours(), AdminSettings.saturatedHours());
            }
            Database.update(connection, "UPDATE market_items SET demand = ? WHERE material = ?", demand, material.name());
            logTrade(connection, player, material, "SELL", bundles * item.amount(), payout, 0);
            return new Trade(Outcome.OK, payout, 0, item.withDemand(demand));
        });
    }

    /**
     * The random item, once per player and day (ALREADY after the first draw of the day). No hourly limit: one bundle a
     * day needs none, and a refusal for the limit would let a player draw again until the dear item comes.
     */
    public static Trade buyRandom(@NotNull UUID player, @NotNull Material material, int quantity, int net, @NotNull TaxClass taxClass) {
        int tax = Taxes.taxOn(net, taxClass);
        if (AdminSettings.stopped(AdminSettings.STOP_SHOP_BUY)) return new Trade(Outcome.UNAVAILABLE, net, tax, null);
        Trade trade = Database.inTransaction(connection -> {
            if (Database.update(connection, "INSERT INTO random_draws (day, player_uuid) VALUES (?, ?) ON CONFLICT DO NOTHING",
                    Date.valueOf(LocalDate.now(Market.ZONE)), player) == 0) return new Trade(Outcome.ALREADY, net, tax, null);
            if (Database.update(connection, "UPDATE players SET money = money - ? WHERE uuid = ? AND money >= ?",
                    net + tax, player, net + tax) == 0) {
                // rolled back with the transaction: the try of the day stays
                connection.rollback();
                return new Trade(Outcome.INSUFFICIENT_FUNDS, net, tax, null);
            }
            logTrade(connection, player, material, "BUY", quantity, net, tax);
            Treasury.deposit(connection, Treasury.Source.TRADE_TAX, tax, player);
            return new Trade(Outcome.OK, net, tax, null);
        });
        if (trade.outcome() == Outcome.OK) Treasury.committed(tax);
        return trade;
    }

    /** The random item of today was refunded (server stop before the hand-out): the player may draw again. */
    public static void forgetRandomDraw(@NotNull UUID player) {
        Database.update("DELETE FROM random_draws WHERE day = ? AND player_uuid = ?", Date.valueOf(LocalDate.now(Market.ZONE)), player);
    }

    /** A purchase with a fixed price that does not move the market. */
    public static Trade buyFixed(@NotNull UUID player, @NotNull Material material, int quantity, int net, @NotNull TaxClass taxClass) {
        int tax = Taxes.taxOn(net, taxClass);
        Trade trade = Database.inTransaction(connection -> {
            MarketItem item = lock(connection, material);
            if (item != null && boughtLastHour(connection, player, material) + quantity > Market.hourlyLimitItems(item)) {
                return new Trade(Outcome.LIMIT, net, tax, item);
            }
            if (Database.update(connection, "UPDATE players SET money = money - ? WHERE uuid = ? AND money >= ?",
                    net + tax, player, net + tax) == 0) {
                return new Trade(Outcome.INSUFFICIENT_FUNDS, net, tax, null);
            }
            logTrade(connection, player, material, "BUY", quantity, net, tax);
            Treasury.deposit(connection, Treasury.Source.TRADE_TAX, tax, player);
            return new Trade(Outcome.OK, net, tax, null);
        });
        if (trade.outcome() == Outcome.OK) Treasury.committed(tax);
        return trade;
    }

    private static final String BOUGHT_LAST_HOUR = "SELECT COALESCE(SUM(quantity), 0) FROM market_transactions WHERE player_uuid = ? AND material = ? "
            + "AND kind = 'BUY' AND moves_money AND created_at > now() - interval '1 hour'";

    /** Pieces the player bought of this material within the last hour (shop, random item, Hondo; not Hondo's exchanges). */
    static int boughtLastHour(Connection connection, UUID player, Material material) throws SQLException {
        return pieces(Database.queryOne(connection, BOUGHT_LAST_HOUR, row -> row.getLong(1), player, material.name()));
    }

    /** The same outside a trade, for the messages. */
    public static int boughtLastHour(@NotNull UUID player, @NotNull Material material) {
        return pieces(Database.queryOne(BOUGHT_LAST_HOUR, row -> row.getLong(1), player, material.name()));
    }

    private static int pieces(@Nullable Long bought) {
        return bought == null ? 0 : (int) Math.min(Integer.MAX_VALUE, bought);
    }

    /** Minutes until the oldest purchase of the last hour stops counting (at least 1). */
    public static int limitWaitMinutes(@NotNull UUID player, @NotNull Material material) {
        Double seconds = Database.queryOne("SELECT EXTRACT(EPOCH FROM MIN(created_at) + interval '1 hour' - now()) FROM market_transactions "
                        + "WHERE player_uuid = ? AND material = ? AND kind = 'BUY' AND moves_money AND created_at > now() - interval '1 hour'",
                row -> row.getObject(1) == null ? null : row.getDouble(1), player, material.name());
        return seconds == null ? 1 : (int) Math.max(1, Math.ceil(seconds / 60.0));
    }

    /** The limits set with /shopadmin (bundles per hour). */
    public static Map<Material, Integer> hourlyLimits() {
        Map<Material, Integer> limits = new java.util.HashMap<>();
        Database.query("SELECT material, hourly_limit FROM market_items WHERE hourly_limit IS NOT NULL", row -> {
            Material material = Material.matchMaterial(row.getString(1));
            if (material != null) limits.put(material, row.getInt(2));
            return null;
        });
        return Map.copyOf(limits);
    }

    static void logTrade(Connection connection, UUID player, Material material, String kind, int quantity,
                                 int net, int tax) throws SQLException {
        logTrade(connection, player, material, kind, quantity, net, tax, true);
    }

    // movesMoney false for Hondo's exchanges: items against items, the statement skips them
    static void logTrade(Connection connection, UUID player, Material material, String kind, int quantity,
                         int net, int tax, boolean movesMoney) throws SQLException {
        Database.update(connection, "INSERT INTO market_transactions (player_uuid, material, kind, quantity, net, tax, moves_money) VALUES (?, ?, ?, ?, ?, ?, ?)",
                player, material.name(), kind, quantity, net, tax, movesMoney);
    }

    /* adjustment log: every change by the AI review or /shopadmin set */

    public record Adjustment(long id, LocalDate day, String material, String field, String oldValue, String newValue,
                             String reason, String source) {}

    private static Adjustment mapAdjustment(ResultSet row) throws SQLException {
        return new Adjustment(row.getLong("id"), row.getDate("day").toLocalDate(), row.getString("material"), row.getString("field"),
                row.getString("old_value"), row.getString("new_value"), row.getString("reason"), row.getString("source"));
    }

    public static void logAdjustment(@NotNull LocalDate day, @NotNull Material material, @NotNull String column,
                                     @Nullable Object oldValue, @Nullable Object newValue, @NotNull String reason, @NotNull String source) {
        Database.update("INSERT INTO market_adjustments (day, material, field, old_value, new_value, reason, source) VALUES (?, ?, ?, ?, ?, ?, ?)",
                Date.valueOf(day), material.name(), column, MarketReview.exact(oldValue), MarketReview.exact(newValue), reason, source);
    }

    public static List<Adjustment> recentAdjustments(int limit) {
        return Database.query("SELECT * FROM market_adjustments ORDER BY id DESC LIMIT ?", MarketRepository::mapAdjustment, limit);
    }

    public static @Nullable Adjustment adjustment(long id) {
        return Database.queryOne("SELECT * FROM market_adjustments WHERE id = ?", MarketRepository::mapAdjustment, id);
    }


    /** Traded quantities per material in the last days (for /shopadmin info). */
    public static List<long[]> volumeSince(@NotNull Material material, int days) {
        List<long[]> result = new ArrayList<>();
        Database.query("SELECT kind, COALESCE(SUM(quantity), 0), COALESCE(SUM(net), 0) FROM market_transactions "
                        + "WHERE material = ? AND created_at >= now() - make_interval(days => ?) GROUP BY kind",
                row -> result.add(new long[]{"BUY".equals(row.getString(1)) ? 1 : 0, row.getLong(2), row.getLong(3)}),
                material.name(), days);
        return result;
    }

}

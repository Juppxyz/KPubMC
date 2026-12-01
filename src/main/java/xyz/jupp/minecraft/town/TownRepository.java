package xyz.jupp.minecraft.town;

import org.jetbrains.annotations.NotNull;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.database.BankLog;
import xyz.jupp.minecraft.database.Database;
import xyz.jupp.minecraft.economy.AdminSettings;
import xyz.jupp.minecraft.economy.Treasury;

import java.sql.Date;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tables town_stock (bundles sold per day, shop and offer, for all players together) and town_purchases (the same per
 * player). Every method that touches the database is blocking.
 * <p>
 * A purchase is one transaction: the day's stock, the player's share, the money and the tax are booked together or not
 * at all. Both limits are enforced by the UPDATE itself (it only counts up while the limit holds), so two purchases at
 * the same moment cannot both take the last bundle.
 */
public final class TownRepository {

    private TownRepository() {}

    public enum Outcome { OK, CLOSED, STALE, PRICE_CHANGED, SOLD_OUT, PLAYER_LIMIT, INSUFFICIENT_FUNDS }

    /** net/tax: the booked price, or the current one when the price changed or the money is missing. */
    public record Result(@NotNull Outcome outcome, int net, int tax) {
        public int total() {
            return net + tax;
        }
    }

    // where the switch was stored before it became one of the admins' emergency switches
    private static final String OLD_CLOSED_KEY = "town_shops_closed";
    // sales older than this are of no use any more (the limits only look at today)
    private static final int KEEP_DAYS = 14;

    // what the menus show: bundles sold today per "shop/offer"; the tables decide, this only saves the menus a query
    private static final Map<String, Integer> sold = new ConcurrentHashMap<>();
    private static volatile LocalDate soldDay = LocalDate.MIN;


    /** Blocking, in onEnable: today's sales for the menus, the admins' switch, and old days go. */
    public static void load() {
        LocalDate today = Shop.day();
        Database.update("DELETE FROM town_stock WHERE day < ?", Date.valueOf(today.minusDays(KEEP_DAYS)));
        Database.update("DELETE FROM town_purchases WHERE day < ?", Date.valueOf(today.minusDays(KEEP_DAYS)));
        Map<String, Integer> loaded = new HashMap<>();
        Database.query("SELECT shop, offer, sold FROM town_stock WHERE day = ?", row -> {
            loaded.put(row.getString(1) + "/" + row.getString(2), row.getInt(3));
            return null;
        }, Date.valueOf(today));
        synchronized (sold) {
            sold.clear();
            sold.putAll(loaded);
            soldDay = today;
        }
        // a switch that was on under its old key stays on
        if (Database.queryOne("SELECT 1 FROM market_meta WHERE key = ?", row -> row.getInt(1), OLD_CLOSED_KEY) != null) {
            AdminSettings.set(AdminSettings.STOP_TOWN_SHOPS, "true", "the old switch");
            Database.update("DELETE FROM market_meta WHERE key = ?", OLD_CLOSED_KEY);
        }
    }

    /** Bundles of the offer sold today (any thread). */
    public static int soldToday(@NotNull Shop shop, @NotNull Offer offer) {
        return Shop.day().equals(soldDay) ? sold.getOrDefault(shop.key() + "/" + offer.key(), 0) : 0;
    }

    private static void count(LocalDate day, Shop shop, Offer offer, int bundles) {
        synchronized (sold) {
            // a new day starts empty
            if (!day.equals(soldDay)) {
                if (day.isBefore(soldDay)) return;
                sold.clear();
                soldDay = day;
            }
            sold.merge(shop.key() + "/" + offer.key(), bundles, (a, b) -> Math.max(0, a + b));
        }
    }

    /**
     * The admins' emergency switch (in /wirtschaft, or /dorf laeden an|aus): no town shop sells anything while it is on.
     * Any thread.
     */
    public static boolean closed() {
        return AdminSettings.stopped(AdminSettings.STOP_TOWN_SHOPS);
    }

    /** Blocking. */
    public static void setClosed(boolean value, @NotNull String by) {
        AdminSettings.set(AdminSettings.STOP_TOWN_SHOPS, value ? "true" : null, by);
        Main.getInstance().getSLF4JLogger().warn("town shops {} by {}", value ? "closed" : "opened", by);
    }

    /** Blocking: bundles the player bought today in this shop, per offer key. */
    public static Map<String, Integer> boughtToday(@NotNull UUID player, @NotNull Shop shop) {
        Map<String, Integer> bought = new HashMap<>();
        Database.query("SELECT offer, quantity FROM town_purchases WHERE day = ? AND shop = ? AND player_uuid = ?", row -> {
            bought.put(row.getString(1), row.getInt(2));
            return null;
        }, Date.valueOf(Shop.day()), shop.key(), player);
        return bought;
    }

    /**
     * Blocking: buys one bundle. {@code day}, {@code expectedNet} and {@code expectedTax} are what the counter showed the
     * player: an offer that is no longer today's, or whose price or tax moved since, books nothing.
     */
    public static Result buy(@NotNull UUID player, @NotNull Shop shop, @NotNull Offer offer, @NotNull LocalDate day,
                             int expectedNet, int expectedTax) {
        if (closed()) return new Result(Outcome.CLOSED, 0, 0);
        LocalDate today = Shop.day();
        if (!day.equals(today) || !shop.picks(today).contains(offer)) return new Result(Outcome.STALE, 0, 0);
        int net = offer.net();
        int tax = offer.taxOn(net);
        if (net != expectedNet || tax != expectedTax) return new Result(Outcome.PRICE_CHANGED, net, tax);

        Date sqlDay = Date.valueOf(today);
        Outcome outcome = Database.inTransaction(connection -> {
            Database.update(connection, "INSERT INTO town_stock (day, shop, offer) VALUES (?, ?, ?) ON CONFLICT DO NOTHING",
                    sqlDay, shop.key(), offer.key());
            if (Database.update(connection, "UPDATE town_stock SET sold = sold + 1 WHERE day = ? AND shop = ? AND offer = ? AND sold < ?",
                    sqlDay, shop.key(), offer.key(), offer.stock()) == 0) {
                connection.rollback();
                return Outcome.SOLD_OUT;
            }
            Database.update(connection, "INSERT INTO town_purchases (day, shop, offer, player_uuid) VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING",
                    sqlDay, shop.key(), offer.key(), player);
            if (Database.update(connection, "UPDATE town_purchases SET quantity = quantity + 1, spent = spent + ? "
                            + "WHERE day = ? AND shop = ? AND offer = ? AND player_uuid = ? AND quantity < ?",
                    net + tax, sqlDay, shop.key(), offer.key(), player, offer.perPlayer()) == 0) {
                connection.rollback();
                return Outcome.PLAYER_LIMIT;
            }
            if (Database.update(connection, "UPDATE players SET money = money - ? WHERE uuid = ? AND money >= ?",
                    net + tax, player, net + tax) == 0) {
                connection.rollback();
                return Outcome.INSUFFICIENT_FUNDS;
            }
            // so Basil's statement says where the money went
            BankLog.add(connection, player, BankLog.TOWN_BUY, -(net + tax), shop.key());
            Treasury.deposit(connection, Treasury.Source.TRADE_TAX, tax, player);
            return Outcome.OK;
        });
        if (outcome == Outcome.OK) {
            Treasury.committed(tax);
            count(today, shop, offer, 1);
        }
        return new Result(outcome, net, tax);
    }

    /**
     * Blocking: undoes a purchase whose item could not be handed out (the player left, the server stopped): the money
     * and the tax go back, and the bundle is for sale again.
     */
    public static void refund(@NotNull UUID player, @NotNull Shop shop, @NotNull Offer offer, @NotNull LocalDate day, int net, int tax) {
        Date sqlDay = Date.valueOf(day);
        Database.inTransaction(connection -> {
            Database.update(connection, "UPDATE players SET money = money + ? WHERE uuid = ?", net + tax, player);
            BankLog.add(connection, player, BankLog.TOWN_REFUND, net + tax, shop.key());
            Treasury.withdraw(connection, Treasury.Source.TRADE_TAX, tax, player);
            Database.update(connection, "UPDATE town_stock SET sold = GREATEST(0, sold - 1) WHERE day = ? AND shop = ? AND offer = ?",
                    sqlDay, shop.key(), offer.key());
            Database.update(connection, "UPDATE town_purchases SET quantity = GREATEST(0, quantity - 1), spent = GREATEST(0, spent - ?) "
                    + "WHERE day = ? AND shop = ? AND offer = ? AND player_uuid = ?", net + tax, sqlDay, shop.key(), offer.key(), player);
            return null;
        });
        Treasury.committed(-tax);
        count(day, shop, offer, -1);
        Main.getInstance().getSLF4JLogger().info("town shop {}: {} of {} refunded ({} Schilling), the item could not be handed out",
                shop.key(), offer.key(), player, net + tax);
    }

}

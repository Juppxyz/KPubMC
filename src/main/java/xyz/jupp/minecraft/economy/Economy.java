package xyz.jupp.minecraft.economy;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.config.ConfigManager;
import xyz.jupp.minecraft.database.Database;

import java.sql.Date;
import java.time.LocalDate;
import java.util.Locale;

/**
 * The economy automatic: once a day the money of the players is measured and turned into a factor that scales every tax
 * rate. Growth above the target (e.g. farm money flooding in) raises the factor, a shrinking economy or a full treasury
 * lowers it. The factor moves at most {@link AdminSettings#taxMaxStep()} per day and stays within its bounds.
 * <p>
 * The growth compares the same holders on both days (the players active in the last 7 days who were measured the day
 * before too, and the team treasuries): a newcomer's start money, a player who stops playing or an alt logging in do
 * not count as growth or shrinking. Borrowed money of open loans is not counted (it disappears again on repayment),
 * running fixed deposits and bonds are (they still belong to the players).
 * <p>
 * Growth alone never raises the taxes: the Händler must also have paid out enough in the last 24 hours (buy-back minus
 * purchases, per active player, {@link AdminSettings#minTradePerPlayer()}). At the start of a season a few sales double
 * the small start money, which is no reason for higher taxes. Lowering needs no trade. A treasury under the recovery
 * line raises them only once the state is founded (a young state's treasury is low by nature) and only while it shrinks
 * (its own money, lent money counted as its own, is lower than at the previous measurement); one that grows just holds
 * them.
 * <p>
 * The admins can take over ({@code /wirtschaft}, page Steuern): a factor set by hand ({@link Hold}) is in force at once,
 * also while the state is broke, and no measurement moves it until its day has come; then the automatic goes on from
 * that value. The target growth, the largest daily step and the bounds of the factor are theirs to set as well
 * ({@link AdminSettings}); new bounds apply at once.
 */
public final class Economy {

    private Economy() {}

    // a treasury above its target lowers the taxes by this much per day
    private static final double TREASURY_STEP = 0.02;
    private static final int ACTIVE_DAYS = 7;
    // per-holder measurements are kept this long (only yesterday's are needed)
    private static final int WEALTH_KEEP_DAYS = 30;

    /** treasury: free (deposits and bonds counted off); lentOut: the principal of the loans the treasury funded, still open. */
    public record Snapshot(LocalDate day, long moneySupply, int activePlayers, long treasury, long tradeVolume,
                           double factor, String note, long lentOut) {
        public long perPlayer() {
            return moneySupply / Math.max(1, activePlayers);
        }

        Snapshot withFactor(double value) {
            return new Snapshot(day, moneySupply, activePlayers, treasury, tradeVolume, value, note, lentOut);
        }
    }

    /**
     * The tax factor the admins set by hand. until: the day whose measurement lets the automatic rule again (from this
     * value on), null: it stays until the admins change it.
     */
    public record Hold(double factor, @Nullable LocalDate until) {
        boolean covers(LocalDate day) {
            return until == null || day.isBefore(until);
        }
    }

    /** What the next measurement would decide if it ran now. growth: of the same holders since the last one, null if unknown. */
    public record Preview(@Nullable Double growth, long tradePerPlayer, double from, Step step) {}

    private static volatile double factor = 1.0;
    private static volatile double previousFactor = 1.0;
    private static volatile String note = "Noch keine Messung";
    private static volatile @Nullable LocalDate lastDay = null;
    private static volatile @Nullable Hold hold = null;
    // while a factor set by hand is in force: what the automatic said at the last measurement (not kept over a restart)
    private static volatile @Nullable String automaticWould = null;


    /** Blocking, called in onEnable: restores the factor of the latest measurement. */
    public static void load() {
        Double manual = AdminSettings.taxManual();
        hold = manual == null ? null : new Hold(manual, AdminSettings.taxManualUntil());
        Snapshot latest = latestBefore(LocalDate.MAX);
        if (latest == null) return;
        Snapshot before = latestBefore(latest.day());
        factor = latest.factor();
        // a factor set by the recovery is no daily step: no trend after a restart either
        previousFactor = before == null || RECOVERED_NOTE.equals(latest.note()) ? latest.factor() : before.factor();
        note = latest.note();
        lastDay = latest.day();
    }

    public static double factor() {
        // set by hand: that value, whatever the measurement or the treasury says
        Hold held = hold;
        if (held != null) return held.factor();
        // the state is broke: taxes at the highest factor until it has recovered
        return Bankruptcy.isBroke() ? Math.max(factor, AdminSettings.taxFactorMax()) : factor;
    }

    /** The factor set by hand, null while the automatic rules. */
    public static @Nullable Hold hold() {
        return hold;
    }

    /**
     * Blocking, admins: sets the tax factor by hand (in force at once) or, with null, lets the automatic rule again. It
     * goes on from the last measured factor: the admins' value if a measurement ran meanwhile, the one from before
     * otherwise (a click taken back at once changes nothing).
     */
    public static synchronized void hold(@Nullable Hold wanted, @NotNull String by) {
        AdminSettings.set(AdminSettings.TAX_MANUAL, wanted == null ? null : String.valueOf(wanted.factor()), by);
        AdminSettings.set(AdminSettings.TAX_MANUAL_UNTIL, wanted == null || wanted.until() == null ? null : wanted.until().toString(), by);
        hold = wanted;
        if (wanted == null) automaticWould = null;
    }

    /** While a factor set by hand is in force: what the automatic said at the last measurement, null if unknown. */
    static @Nullable String automaticWould() {
        return hold == null ? null : automaticWould;
    }

    /**
     * Blocking, admins, after they changed the bounds of the factor: a measured factor outside them moves to the bound
     * at once instead of at the next measurement (stored, so a restart keeps it).
     */
    public static synchronized void applyBounds() {
        double bounded = clamp(factor, AdminSettings.taxFactorMin(), AdminSettings.taxFactorMax());
        if (Math.abs(bounded - factor) < 1e-9) return;
        Database.update("UPDATE economy_snapshots SET factor = ? WHERE day = (SELECT MAX(day) FROM economy_snapshots)", bounded);
        factor = bounded;
    }

    /** ▲, ▼ or ● compared with the previous day. */
    public static String trendSymbol() {
        // set by hand: it does not move
        if (hold != null) return "●";
        if (factor > previousFactor + 1e-9) return "▲";
        if (factor < previousFactor - 1e-9) return "▼";
        return "●";
    }

    public static String note() {
        return hold != null ? HELD_NOTE : note;
    }

    /** The tax level in plain words for players: gesenkt, normal or erhöht (with colour code), and ▲/▼ while it moves. */
    public static String levelWord() {
        String level = switch (levelPlain()) {
            case "gesenkt" -> "§agesenkt";
            case "erhöht" -> "§cerhöht";
            default -> "§fnormal";
        };
        // while broke the factor is pinned at the maximum, the daily direction says nothing then
        if (Bankruptcy.isBroke()) return level;
        String trend = trendSymbol();
        return "●".equals(trend) ? level : level + " §7" + trend;
    }

    /** gesenkt, normal or erhöht, without colour. */
    public static String levelPlain() {
        double current = factor();
        if (current <= 0.95) return "gesenkt";
        if (current >= 1.05) return "erhöht";
        return "normal";
    }

    /** Where the taxes went at the last measurement: steigen, sinken or bleiben. */
    public static String directionWord() {
        // while broke the taxes stay at the maximum whatever the measurement says
        if (Bankruptcy.isBroke()) return "bleiben";
        return switch (trendSymbol()) {
            case "▲" -> "steigen";
            case "▼" -> "sinken";
            default -> "bleiben";
        };
    }

    public static boolean isMeasured(@NotNull LocalDate day) {
        return day.equals(lastDay);
    }

    /** Blocking: measures the economy for the day, stores the snapshot and applies the new factor. */
    public static synchronized Snapshot measure(@NotNull LocalDate day) {
        // money in running fixed deposits, bonds and team treasuries still belongs to the players, borrowed money not yet
        long moneySupply = Database.queryOne("SELECT COALESCE(SUM(money), 0) + (SELECT COALESCE(SUM(amount), 0) FROM bank_deposits WHERE NOT paid_out)"
                        + " + (SELECT COALESCE(SUM(amount), 0) FROM state_bonds WHERE NOT repaid)"
                        + " + (SELECT COALESCE(SUM(amount), 0) FROM bounty_pledges WHERE paid_at IS NULL AND refunded_at IS NULL)"
                        + " - (SELECT COALESCE(SUM(principal), 0) FROM bank_loans WHERE state = 'OPEN')"
                        + " + (SELECT COALESCE(SUM(treasury), 0) FROM teams) FROM players",
                row -> row.getLong(1));
        Long volume = Database.queryOne("SELECT COALESCE(SUM(net), 0) FROM market_transactions WHERE created_at >= now() - interval '1 day' AND moves_money",
                row -> row.getLong(1));
        int activePlayers = activePlayers();
        long tradePerPlayer = Math.max(0, shopNet()) / activePlayers;
        // the fixed deposits in the treasury belong to the players (counted in the money supply above)
        long treasury = Treasury.balance() - Bank.owedDeposits() - Bonds.owed();

        // lent money comes back: a loan paid out is no loss of the state, a defaulted one is
        long lentOut = Loans.lentOut();

        Snapshot previous = latestBefore(day);
        // stored on the first measurement too, so the second one already has something to compare
        Double growth = cohortGrowth(day, previous == null ? null : previous.day());
        boolean treasuryShrank = previous != null && treasury + lentOut < previous.treasury() + previous.lentOut();
        // a factor set by hand: the automatic goes on from it, whether it still holds or ends with this measurement
        Hold held = hold;
        boolean holds = held != null && held.covers(day);
        Snapshot base = previous == null || held == null ? previous : previous.withFactor(held.factor());
        Step step = nextFactor(base, growth, tradePerPlayer, AdminSettings.minTradePerPlayer(), Bankruptcy.isFounded(),
                treasuryShrank, treasury / activePlayers, AdminSettings.taxTargetGrowth(), AdminSettings.taxMaxStep(),
                ConfigManager.getManager().getTreasuryTargetPerPlayer(), AdminSettings.taxFactorMin(), AdminSettings.taxFactorMax());
        // while broke the highest factor applies; stored as such, the taxes sink from there after the recovery
        if (Bankruptcy.isBroke()) step = new Step(AdminSettings.taxFactorMax(), BROKE_NOTE);
        String automatic = step.note();
        if (holds) step = new Step(held.factor(), HELD_NOTE);

        Snapshot snapshot = new Snapshot(day, moneySupply, activePlayers, treasury, volume == null ? 0 : volume, step.factor(), step.note(), lentOut);
        Database.update("""
                INSERT INTO economy_snapshots (day, money_supply, active_players, treasury, trade_volume, factor, note, lent_out)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (day) DO UPDATE SET money_supply = EXCLUDED.money_supply, active_players = EXCLUDED.active_players,
                    treasury = EXCLUDED.treasury, trade_volume = EXCLUDED.trade_volume, factor = EXCLUDED.factor, note = EXCLUDED.note,
                    lent_out = EXCLUDED.lent_out""",
                Date.valueOf(day), moneySupply, activePlayers, treasury, snapshot.tradeVolume(), step.factor(), step.note(), lentOut);

        previousFactor = base == null ? step.factor() : base.factor();
        factor = step.factor();
        note = step.note();
        lastDay = day;
        automaticWould = holds ? automatic : null;
        // its day has come: the automatic rules again (this measurement was its first step)
        if (held != null && !holds) hold(null, "Automatik");
        Main.getInstance().getSLF4JLogger().info("economy {}: money {} ({} per active player), treasury {}, trade {} per active player, factor {} ({}){}",
                day, moneySupply, snapshot.perPlayer(), treasury, tradePerPlayer, String.format(Locale.ROOT, "%.2f", step.factor()), step.note(),
                holds ? "; set by hand, the automatic would say: " + automatic : "");
        return snapshot;
    }

    /** Blocking: the players active in the last 7 days, at least 1. */
    static int activePlayers() {
        Integer active = Database.queryOne("SELECT COUNT(*) FROM players WHERE last_seen >= now() - make_interval(days => ?)",
                row -> row.getInt(1), ACTIVE_DAYS);
        return Math.max(1, active == null ? 0 : active);
    }

    /**
     * Blocking: what the Händler, Hondo, the random item and the services paid out to the players in the last 24 hours
     * minus what the players paid there (purchases with their tax); negative when they spent more than they sold.
     */
    static long shopNet() {
        Long net = Database.queryOne("""
                SELECT COALESCE(SUM(CASE WHEN kind = 'SELL' THEN net ELSE -(net + tax) END), 0) FROM market_transactions
                WHERE moves_money AND created_at >= now() - interval '24 hours'""", row -> row.getLong(1));
        return net == null ? 0 : net;
    }

    public record Step(double factor, String note) {}

    private static final String BROKE_NOTE = "Staat pleite: Steuern am Höchstwert, bis er sich erholt hat";
    private static final String RECOVERED_NOTE = "Staat erholt: Steuern starten beim Höchstwert und sinken schrittweise";
    // what the players read as the reason while the admins set the factor by hand (no word of who or until when)
    private static final String HELD_NOTE = "Vom Staat festgesetzt: Steuern stabil";

    /**
     * Blocking (worker): what the next measurement would decide if it ran now, with today's settings; null before the
     * first measurement. Reads only. The growth is that since the last measurement, so early in the day it is smaller
     * than what the measurement at midnight will see.
     */
    public static @Nullable Preview preview() {
        Snapshot previous = latestBefore(LocalDate.MAX);
        if (previous == null) return null;
        Hold held = hold;
        Snapshot base = held == null ? previous : previous.withFactor(held.factor());
        int activePlayers = activePlayers();
        long tradePerPlayer = Math.max(0, shopNet()) / activePlayers;
        long treasury = Treasury.balance() - Bank.owedDeposits() - Bonds.owed();
        boolean treasuryShrank = treasury + Loans.lentOut() < previous.treasury() + previous.lentOut();
        long[] sums = Database.queryOne("SELECT COALESCE(SUM(h.amount), 0), COALESCE(SUM(y.amount), 0), COUNT(*) FROM (" + HOLDERS
                + ") h JOIN economy_wealth y ON y.holder = h.holder AND y.day = ?",
                row -> new long[]{row.getLong(1), row.getLong(2), row.getLong(3)}, ACTIVE_DAYS, Date.valueOf(previous.day()));
        Double growth = sums == null || sums[2] == 0 || sums[1] < MIN_COMPARED_MONEY ? null : (double) sums[0] / sums[1] - 1.0;
        Step step = nextFactor(base, growth, tradePerPlayer, AdminSettings.minTradePerPlayer(), Bankruptcy.isFounded(),
                treasuryShrank, treasury / activePlayers, AdminSettings.taxTargetGrowth(), AdminSettings.taxMaxStep(),
                ConfigManager.getManager().getTreasuryTargetPerPlayer(), AdminSettings.taxFactorMin(), AdminSettings.taxFactorMax());
        if (Bankruptcy.isBroke()) step = new Step(AdminSettings.taxFactorMax(), BROKE_NOTE);
        return new Preview(growth, tradePerPlayer, base.factor(), step);
    }

    /**
     * Blocking, when the state has recovered: the taxes start again from the highest factor and sink from there with
     * the daily measurement (at most the largest daily step, not while the treasury is almost empty), instead of falling
     * back at once to where they were before the bankruptcy. The latest measurement stores it, the next one builds on it.
     */
    static synchronized void recovered() {
        double max = AdminSettings.taxFactorMax();
        // also when the latest measurement already stored max (it ran while broke): the note and the trend change anyway,
        // players must not see "erhöht ▲" right after the recovery
        Database.update("UPDATE economy_snapshots SET factor = GREATEST(factor, ?), note = ? WHERE day = (SELECT MAX(day) FROM economy_snapshots)",
                max, RECOVERED_NOTE);
        factor = Math.max(factor, max);
        previousFactor = factor;
        note = RECOVERED_NOTE;
    }

    /**
     * Blocking: stores what every holder has today (active players: account, running deposits and bonds minus the
     * principal of open loans; all team treasuries as one holder, so founding or dissolving a team moves nothing) and
     * returns the growth of the holders measured on both days, null if there is nothing to compare.
     * The dates are cast in the SQL: inside UNION ALL an untyped parameter would become text.
     */
    private static @Nullable Double cohortGrowth(LocalDate day, @Nullable LocalDate previousDay) {
        Date today = Date.valueOf(day);
        Database.inTransaction(connection -> {
            Database.update(connection, "DELETE FROM economy_wealth WHERE day = ? OR day < ?", today, Date.valueOf(day.minusDays(WEALTH_KEEP_DAYS)));
            Database.update(connection, "INSERT INTO economy_wealth (day, holder, amount) SELECT CAST(? AS DATE), h.holder, h.amount FROM ("
                    + HOLDERS + ") h", today, ACTIVE_DAYS);
            return null;
        });
        if (previousDay == null) return null;
        long[] sums = Database.queryOne("""
                SELECT COALESCE(SUM(t.amount), 0), COALESCE(SUM(y.amount), 0), COUNT(*)
                FROM economy_wealth t JOIN economy_wealth y ON y.holder = t.holder AND y.day = ?
                WHERE t.day = ?""", row -> new long[]{row.getLong(1), row.getLong(2), row.getLong(3)}, Date.valueOf(previousDay), today);
        // nobody to compare, or too little money to give a meaningful rate
        if (sums == null || sums[2] == 0 || sums[1] < MIN_COMPARED_MONEY) return null;
        return (double) sums[0] / sums[1] - 1.0;
    }

    // below this sum (the holders measured on both days) a growth rate is noise
    private static final long MIN_COMPARED_MONEY = 1_000;

    // what every holder has right now (holder, amount); one parameter: the days a player counts as active
    private static final String HOLDERS = """
            SELECT 'p:' || p.uuid AS holder,
                   p.money + COALESCE(d.amount, 0) + COALESCE(b.amount, 0) + COALESCE(g.amount, 0) - COALESCE(l.principal, 0) AS amount
            FROM players p
            LEFT JOIN (SELECT player_uuid, SUM(amount) AS amount FROM bank_deposits WHERE NOT paid_out GROUP BY player_uuid) d ON d.player_uuid = p.uuid
            LEFT JOIN (SELECT player_uuid, SUM(amount) AS amount FROM state_bonds WHERE NOT repaid GROUP BY player_uuid) b ON b.player_uuid = p.uuid
            LEFT JOIN (SELECT player_uuid, SUM(principal) AS principal FROM bank_loans WHERE state = 'OPEN' GROUP BY player_uuid) l ON l.player_uuid = p.uuid
            LEFT JOIN (SELECT sponsor_uuid, SUM(amount) AS amount FROM bounty_pledges WHERE paid_at IS NULL AND refunded_at IS NULL GROUP BY sponsor_uuid) g ON g.sponsor_uuid = p.uuid
            WHERE p.last_seen >= now() - make_interval(days => ?)
            UNION ALL
            SELECT 't:all', COALESCE(SUM(treasury), 0) FROM teams""";

    /**
     * The controller itself, without database access. growth: of the same holders since the previous measurement, null
     * if unknown; tradePerPlayer: the shop's net payout of the last 24 hours per active player, raising needs at least
     * minTradePerPlayer (0: no such condition); founded: the state is founded; treasuryShrank: the treasury's own money
     * (lent money counted) is lower than at the previous measurement. Only a founded state's treasury under the recovery
     * line that shrank raises the taxes. maxStep: how far the factor moves at most (a full treasury may add its own
     * small step down). The note is shown to the players in /staatskasse.
     */
    static Step nextFactor(@Nullable Snapshot previous, @Nullable Double growth, long tradePerPlayer, int minTradePerPlayer,
                           boolean founded, boolean treasuryShrank, long treasuryPerPlayer, double targetGrowth, double maxStep,
                           int treasuryTarget, double min, double max) {
        if (previous == null) {
            return new Step(clamp(1.0, min, max), "Erste Messung, Steuern normal");
        }
        if (growth == null) {
            return new Step(clamp(previous.factor(), min, max), "Noch kein Vergleich mit gestern möglich: Steuern stabil");
        }
        double step = clamp(growth - targetGrowth, -maxStep, maxStep);
        String money = String.format(Locale.GERMANY, "Geld der Spieler %+.1f %% seit gestern (gewünscht %+.1f %%)", growth * 100, targetGrowth * 100);
        String reason;
        if (step > 0 && tradePerPlayer < minTradePerPlayer) {
            // the money grew, but without real trade behind it (e.g. a few sales on the start money): no reason to raise
            step = 0;
            reason = money + ", aber wenig Handel (" + amount(tradePerPlayer) + " pro Spieler, zählt ab " + amount(minTradePerPlayer) + ")";
        } else if (step > 0) {
            reason = (minTradePerPlayer > 0 ? "Viel Handel" : "Handel") + " (" + amount(tradePerPlayer) + " pro Spieler), " + money;
        } else {
            reason = money;
        }
        // a full treasury lowers the taxes only while the money is not growing faster than wanted
        if (treasuryTarget > 0 && treasuryPerPlayer > treasuryTarget && growth <= targetGrowth) {
            step -= TREASURY_STEP;
            reason += ", Staatskasse gut gefüllt";
        } else if (founded && treasuryTarget > 0 && treasuryPerPlayer < treasuryTarget * Bankruptcy.RECOVERED_SHARE) {
            // a treasury under the recovery line (deposits and bonds counted off) never lowers the taxes; it raises them a
            // little only while it shrinks: one that grows is in no danger, however many players there are. Not before
            // the state is founded: at the start of a season the treasury is under the line by nature
            String line = "Staatskasse unter " + amount(Math.round(treasuryTarget * Bankruptcy.RECOVERED_SHARE)) + " pro Spieler";
            if (treasuryShrank) {
                step = Math.min(maxStep, Math.max(step, 0) + TREASURY_STEP);
                reason += ", " + line + " und schrumpft";
            } else if (step < 0) {
                step = 0;
                reason += ", " + line;
            }
        }
        double next = clamp(previous.factor() + step, min, max);
        String direction = next > previous.factor() + 1e-9 ? "Steuern steigen"
                : next < previous.factor() - 1e-9 ? "Steuern sinken" : "Steuern stabil";
        return new Step(next, reason + ": " + direction);
    }

    private static @Nullable Snapshot latestBefore(LocalDate day) {
        return Database.queryOne("SELECT * FROM economy_snapshots WHERE day < ? ORDER BY day DESC LIMIT 1", row -> new Snapshot(
                row.getDate("day").toLocalDate(), row.getLong("money_supply"), row.getInt("active_players"),
                // lent_out is null in measurements from before it was stored: 0 then
                row.getLong("treasury"), row.getLong("trade_volume"), row.getDouble("factor"), row.getString("note"), row.getLong("lent_out")),
                Date.valueOf(day.equals(LocalDate.MAX) ? LocalDate.of(9999, 12, 31) : day));
    }

    /** Blocking: stores the AI review of the day, the players' report (null: none today) and the admins' note. */
    static void saveAiReview(@NotNull LocalDate day, @Nullable String report, @Nullable String adminNote) {
        Database.update("UPDATE economy_snapshots SET ai_summary = ?, ai_admin = ? WHERE day = ?", report, adminNote, Date.valueOf(day));
    }

    public record Review(LocalDate day, String text) {}

    /** Blocking: the players' market report, only from today or yesterday (an old one would pass for today's). */
    public static @Nullable Review latestReport() {
        return Database.queryOne("SELECT day, ai_summary FROM economy_snapshots WHERE ai_summary IS NOT NULL AND day >= ? ORDER BY day DESC LIMIT 1",
                row -> new Review(row.getDate(1).toLocalDate(), row.getString(2)), Date.valueOf(LocalDate.now(Market.ZONE).minusDays(1)));
    }

    /** Blocking: the latest note of the AI for the admins. */
    public static @Nullable Review latestAdminNote() {
        return Database.queryOne("SELECT day, ai_admin FROM economy_snapshots WHERE ai_admin IS NOT NULL ORDER BY day DESC LIMIT 1",
                row -> new Review(row.getDate(1).toLocalDate(), row.getString(2)));
    }

    /** Blocking: the measurement of that day, null if it was not measured. */
    public static @Nullable Snapshot snapshot(@NotNull LocalDate day) {
        Snapshot latest = latestBefore(day.plusDays(1));
        return latest != null && latest.day().equals(day) ? latest : null;
    }

    private static String amount(long schilling) {
        return String.format(Locale.GERMANY, "%,d", schilling);
    }

    static double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }

}

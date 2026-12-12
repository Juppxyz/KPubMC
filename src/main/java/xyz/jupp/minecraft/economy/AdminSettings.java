package xyz.jupp.minecraft.economy;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.config.ConfigManager;
import xyz.jupp.minecraft.database.Database;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Economy switches the admins set in game ({@code /wirtschaft}), stored in market_meta as 'setting.&lt;key&gt;' and
 * cached (read on any thread). A setting without a stored value uses its default, from the config where it has one.
 * The netherite and loan switches and a tax factor set by hand belong to the season: a season reset puts them back
 * (SeasonReset.SEASON_META).
 */
public final class AdminSettings {

    private AdminSettings() {}

    static final String PREFIX = "setting.";

    /** Netherite at Hondo: automatic (from {@link #NETHERITE_AUTO_DAY} of the season on), open or closed. */
    public enum NetheriteMode { AUTO, OPEN, CLOSED }

    public static final String NETHERITE_MODE = "netherite_mode";
    public static final String DIAMOND_EARLY = "diamond_early";
    public static final String NETHERITE_PER_DAY = "netherite_per_day";
    public static final String CASH_WITHDRAW_TAX = "cash_withdraw_tax";
    public static final String CASH_DEPOSIT_TAX = "cash_deposit_tax";
    public static final String SATURATED_HOURS = "saturated_hours";
    public static final String LOANS_OPEN = "loans_open";
    public static final String AI_REVIEW = "ai_review";
    // how much a sold bundle lowers the demand (buying raises it by one): above 1 the buy-back falls faster
    public static final String SELL_STEP = "sell_step";
    public static final double SELL_STEP_DEFAULT = 1.5;
    // the casino till (Casino): what one player may take out in 24 hours, and the till's start capital; both stay over
    // a season reset, the config's values are the defaults
    public static final String CASINO_DAILY_LIMIT = "casino_daily_limit";
    public static final String CASINO_START_CAPITAL = "casino_start_capital";
    public static final int CASINO_START_CAPITAL_MAX = 1_000_000;
    // the taxes rise only if the shop paid out at least this much net per active player in 24 hours (Economy.nextFactor)
    public static final String MIN_TRADE_PER_PLAYER = "min_trade_per_player";
    public static final int MIN_TRADE_PER_PLAYER_DEFAULT = 1_000;
    public static final int MIN_TRADE_PER_PLAYER_MAX = 20_000;
    // the tax factor set by hand and the day whose measurement ends it (none: until the admins change it); both belong
    // to the season. Read through Economy.hold(), which keeps them in memory
    public static final String TAX_MANUAL = "tax_manual";
    public static final String TAX_MANUAL_UNTIL = "tax_manual_until";
    public static final double TAX_MANUAL_MIN = 0.3;
    public static final double TAX_MANUAL_MAX = 2.0;
    // the tax automatic (Economy.nextFactor): from how many times the usual daily gain of the players' money the taxes
    // rise (they sink under the usual divided by it), the first days of a season in which new money raises nothing, its
    // largest daily step and the bounds of the factor (the config's values are the defaults of the bounds)
    public static final String TAX_RAISE_RATIO = "tax_raise_ratio";
    public static final double TAX_RAISE_RATIO_DEFAULT = 1.5;
    public static final double TAX_RAISE_RATIO_MIN = 1.1;
    public static final double TAX_RAISE_RATIO_MAX = 5.0;
    public static final String TAX_GRACE_DAYS = "tax_grace_days";
    public static final int TAX_GRACE_DAYS_DEFAULT = 14;
    public static final int TAX_GRACE_DAYS_MAX = 60;
    public static final String TAX_MAX_STEP = "tax_max_step";
    public static final double TAX_MAX_STEP_DEFAULT = 0.05;
    public static final String TAX_FACTOR_MIN = "tax_factor_min";
    public static final String TAX_FACTOR_MAX = "tax_factor_max";
    // what founding a team costs (/team neu) and what going alone under a title costs (/team allein); the fee goes to
    // the treasury. Both stay over a season reset
    public static final String TEAM_COST = "team_cost";
    public static final int TEAM_COST_DEFAULT = 2_500;
    public static final String SOLO_COST = "solo_cost";
    public static final int SOLO_COST_DEFAULT = 1_250;
    public static final int TEAM_COST_MAX = 50_000;
    // the base rates the factor scales: per tax class and for dying (cash: CASH_WITHDRAW_TAX, CASH_DEPOSIT_TAX)
    public static final String DEATH_TAX = "death_tax";
    private static final Map<TaxClass, String> TAX_CLASS_KEYS = new EnumMap<>(TaxClass.class);

    static {
        for (TaxClass taxClass : TaxClass.values()) TAX_CLASS_KEYS.put(taxClass, "tax_class_" + taxClass.name().toLowerCase(Locale.ROOT));
    }

    // emergency switches ("true": stopped), for a bug or an exploit until it is fixed; players only see "closed"
    public static final String STOP_SHOP_SELL = "stop_shop_sell";
    public static final String STOP_SHOP_BUY = "stop_shop_buy";
    public static final String STOP_CHEST_SHOPS = "stop_chest_shops";
    public static final String STOP_HONDO = "stop_hondo";
    public static final String STOP_BAUAMT = "stop_bauamt";
    public static final String STOP_CASH = "stop_cash";
    public static final String STOP_CASINO = "stop_casino";
    // the shops and stalls of the town villagers (town/TownRepository); also /dorf laeden an|aus
    public static final String STOP_TOWN_SHOPS = "stop_town_shops";
    // the reward for the season's first Ender Dragon (end/DragonReward): held back, not used up
    public static final String STOP_DRAGON_REWARD = "stop_dragon_reward";
    // what whoever has the dragon egg at 12 o'clock gets from the treasury that day (end/DragonEgg); 0: nothing. Stays
    // over a season reset
    public static final String EGG_PRIZE = "dragon_egg_prize";
    public static final int EGG_PRIZE_DEFAULT = 200;
    public static final int EGG_PRIZE_MAX = 5_000;

    /** In automatic mode Hondo sells netherite from this day of the season on (one week after it began). */
    public static final int NETHERITE_AUTO_DAY = 8;
    public static final int NETHERITE_PER_DAY_DEFAULT = 2;
    public static final double SATURATED_HOURS_DEFAULT = 12;

    private static final Map<String, String> values = new ConcurrentHashMap<>();

    /** Blocking, in onEnable after a season reset could have run. */
    public static void load() {
        values.clear();
        Database.query("SELECT key, value FROM market_meta WHERE key LIKE 'setting.%'", row -> {
            values.put(row.getString(1).substring(PREFIX.length()), row.getString(2));
            return null;
        });
    }

    /** Blocking: stores the value, null removes it (back to the default). */
    public static void set(@NotNull String key, @Nullable String value, @NotNull String by) {
        if (value == null) {
            Database.update("DELETE FROM market_meta WHERE key = ?", PREFIX + key);
            values.remove(key);
        } else {
            Database.update("INSERT INTO market_meta (key, value) VALUES (?, ?) ON CONFLICT (key) DO UPDATE SET value = EXCLUDED.value",
                    PREFIX + key, value);
            values.put(key, value);
        }
        Main.getInstance().getSLF4JLogger().info("economy setting {} = {} (by {})", key, value == null ? "default" : value, by);
    }

    /** Whether the admins set the value (not the default). */
    public static boolean isSet(@NotNull String key) {
        return values.containsKey(key);
    }


    /* the settings */

    public static NetheriteMode netheriteMode() {
        try {
            String value = values.get(NETHERITE_MODE);
            return value == null ? NetheriteMode.AUTO : NetheriteMode.valueOf(value);
        } catch (IllegalArgumentException e) {
            return NetheriteMode.AUTO;
        }
    }

    /** Diamonds dearer in the first days of a season (Hondo.earlyFactor). */
    public static boolean diamondEarly() {
        return !"false".equals(values.get(DIAMOND_EARLY));
    }

    public static int netheritePerDay() {
        // at least the friendship offer (2), it would never be claimable otherwise
        return (int) number(NETHERITE_PER_DAY, NETHERITE_PER_DAY_DEFAULT, NETHERITE_PER_DAY_DEFAULT, 16);
    }

    public static double cashWithdrawTax() {
        return number(CASH_WITHDRAW_TAX, ConfigManager.getManager().getCashWithdrawTax(), 0, 0.5);
    }

    public static double cashDepositTax() {
        return number(CASH_DEPOSIT_TAX, ConfigManager.getManager().getCashDepositTax(), 0, 0.5);
    }

    /** How far one sold bundle pushes the demand down (1: as far as a bought one pushes it up). */
    public static double sellStep() {
        return number(SELL_STEP, SELL_STEP_DEFAULT, 1, 3);
    }

    public static double saturatedHours() {
        return number(SATURATED_HOURS, SATURATED_HOURS_DEFAULT, 1, 72);
    }

    /** The most cash one player may take out of the casino till in 24 hours, net; 0: no limit (only from the config). */
    public static int casinoDailyLimit() {
        return (int) number(CASINO_DAILY_LIMIT, ConfigManager.getManager().getCasinoDailyPayoutLimit(), 0, 1_000_000);
    }

    /** What the casino till starts a season with (a change in the menu also books the difference into the running till). */
    public static int casinoStartCapital() {
        return (int) number(CASINO_START_CAPITAL, ConfigManager.getManager().getCasinoStartCapital(), 0, CASINO_START_CAPITAL_MAX);
    }

    /** Net shop payout per active player and 24 hours from which money growth may raise the taxes; 0: always. */
    public static int minTradePerPlayer() {
        return (int) number(MIN_TRADE_PER_PLAYER, MIN_TRADE_PER_PLAYER_DEFAULT, 0, MIN_TRADE_PER_PLAYER_MAX);
    }

    /** What founding a team costs (Teams.creationCost); 0: free. */
    public static int teamCost() {
        return (int) number(TEAM_COST, TEAM_COST_DEFAULT, 0, TEAM_COST_MAX);
    }

    /** The dragon egg's daily prize at 12 o'clock; 0: none. */
    public static int eggPrize() {
        return (int) number(EGG_PRIZE, EGG_PRIZE_DEFAULT, 0, EGG_PRIZE_MAX);
    }

    /** What going alone under a title costs (Teams.soloCost); 0: free. */
    public static int soloCost() {
        return (int) number(SOLO_COST, SOLO_COST_DEFAULT, 0, TEAM_COST_MAX);
    }

    /** The tax factor the admins set by hand, null while the automatic rules. */
    static @Nullable Double taxManual() {
        String value = values.get(TAX_MANUAL);
        if (value == null) return null;
        try {
            return Math.max(TAX_MANUAL_MIN, Math.min(TAX_MANUAL_MAX, Double.parseDouble(value)));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** The day whose measurement ends the factor set by hand, null: it stays until the admins change it. */
    static @Nullable LocalDate taxManualUntil() {
        String value = values.get(TAX_MANUAL_UNTIL);
        if (value == null) return null;
        try {
            return LocalDate.parse(value);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /**
     * The tax automatic's measure of "more than usual": the taxes rise when the players gained more than this many times
     * the usual gain of a day, and sink when they gained less than the usual divided by it.
     */
    public static double taxRaiseRatio() {
        return number(TAX_RAISE_RATIO, TAX_RAISE_RATIO_DEFAULT, TAX_RAISE_RATIO_MIN, TAX_RAISE_RATIO_MAX);
    }

    /** The first days of a season in which new money never raises the taxes (everybody earns more day by day then); 0: none. */
    public static int taxGraceDays() {
        return (int) number(TAX_GRACE_DAYS, TAX_GRACE_DAYS_DEFAULT, 0, TAX_GRACE_DAYS_MAX);
    }

    /** How far the tax factor moves at most in one daily measurement. */
    public static double taxMaxStep() {
        return number(TAX_MAX_STEP, TAX_MAX_STEP_DEFAULT, 0.01, 0.2);
    }

    public static double taxFactorMin() {
        return number(TAX_FACTOR_MIN, ConfigManager.getManager().getEconomyFactorMin(), 0.3, 1);
    }

    /** The highest tax factor, also the one in force while the state is broke. */
    public static double taxFactorMax() {
        return Math.max(taxFactorMin(), number(TAX_FACTOR_MAX, ConfigManager.getManager().getEconomyFactorMax(), 1, 2));
    }

    public static String taxClassKey(@NotNull TaxClass taxClass) {
        return TAX_CLASS_KEYS.get(taxClass);
    }

    /** The base rate of a tax class (before the tax factor). */
    public static double taxClassRate(@NotNull TaxClass taxClass) {
        return number(TAX_CLASS_KEYS.get(taxClass), ConfigManager.getManager().getTaxClassRate(taxClass), 0, 0.9);
    }

    /** The base rate of the death tax (before the tax factor). */
    public static double deathTax() {
        return number(DEATH_TAX, ConfigManager.getManager().getDeathTax(), 0, 0.9);
    }

    /** An emergency switch is on (the thing behind it is stopped). */
    public static boolean stopped(@NotNull String key) {
        return "true".equals(values.get(key));
    }

    /** Basil gives new loans (running ones go on as usual). */
    public static boolean loansOpen() {
        return !"false".equals(values.get(LOANS_OPEN));
    }

    /** The AI market review runs (also needs the config's API key). */
    public static boolean aiReview() {
        String value = values.get(AI_REVIEW);
        return value == null ? ConfigManager.getManager().isAiReview() : !"false".equals(value);
    }

    // what an emergency switch stops, for the list below
    private static final Map<String, String> STOP_TEXTS = Map.of(
            STOP_SHOP_SELL, "Der Händler kauft nichts an.", STOP_SHOP_BUY, "Der Händler verkauft nichts (auch kein Zufallsitem, keine Dienste).",
            STOP_CHEST_SHOPS, "Die Kistenshops der Spieler sind geschlossen.", STOP_HONDO, "Hondo ist geschlossen.",
            STOP_BAUAMT, "Das Bauamt nimmt keine Aufträge an und zahlt nichts aus.", STOP_CASH, "Basil gibt und nimmt kein Bargeld.",
            STOP_CASINO, "Das Casino ist geschlossen.", STOP_TOWN_SHOPS, "Die Läden der Stadtbewohner sind geschlossen.",
            STOP_DRAGON_REWARD, "Der erste Enderdrache der Saison zahlt gerade keine Belohnung aus der Staatskasse.");

    /**
     * What the admins set by hand, as German sentences for the AI market review: every setting with a stored value and
     * every emergency switch that is on. The review reads the numbers in this light instead of taking a deliberate
     * setting for a fault or advising against it ({@link MarketReview}).
     */
    static List<String> decisions() {
        List<String> list = new ArrayList<>();
        Double manual = taxManual();
        if (manual != null) {
            LocalDate until = taxManualUntil();
            list.add("Steuerfaktor von Hand auf " + decimal(manual) + " festgesetzt, "
                    + (until == null ? "bis die Admins es ändern" : "bis zur Tagesmessung am " + until)
                    + ". So lange ruht die Steuer-Automatik, danach regelt sie von diesem Wert aus weiter.");
        }
        if (isSet(TAX_RAISE_RATIO)) {
            list.add("Steuer-Automatik: Die Steuern steigen, wenn die Spieler an einem Tag mehr als das " + decimal(taxRaiseRatio())
                    + "-Fache des Üblichen dazuverdienen, und sinken unter dem " + decimal(1 / taxRaiseRatio()) + "-Fachen.");
        }
        if (isSet(TAX_GRACE_DAYS)) {
            list.add(taxGraceDays() == 0 ? "Steuer-Automatik: keine Schonfrist zum Saisonstart."
                    : "Steuer-Automatik: In den ersten " + taxGraceDays() + " Tagen einer Saison hebt neues Geld die Steuern nicht.");
        }
        if (isSet(TAX_MAX_STEP)) list.add("Steuer-Automatik: größter Schritt des Steuerfaktors pro Tag " + decimal(taxMaxStep()) + ".");
        if (isSet(TAX_FACTOR_MIN) || isSet(TAX_FACTOR_MAX)) {
            list.add("Steuer-Automatik: Steuerfaktor zwischen " + decimal(taxFactorMin()) + " und " + decimal(taxFactorMax()) + ".");
        }
        if (isSet(MIN_TRADE_PER_PLAYER)) {
            list.add(minTradePerPlayer() == 0 ? "Steuer-Automatik: Die Steuern dürfen auch ohne Handel steigen."
                    : "Steuer-Automatik: Die Steuern steigen erst ab " + minTradePerPlayer()
                            + " Schilling Händler-Auszahlung pro aktivem Spieler in 24 Stunden.");
        }
        for (TaxClass taxClass : TaxClass.values()) {
            if (isSet(TAX_CLASS_KEYS.get(taxClass))) list.add("Grundsteuersatz " + taxClass.label() + ": " + percent(taxClassRate(taxClass)) + ".");
        }
        if (isSet(DEATH_TAX)) list.add("Grundsatz der Todes-Steuer: " + percent(deathTax()) + ".");
        if (isSet(CASH_WITHDRAW_TAX)) list.add("Grundsatz der Steuer auf Bargeld abheben (und Kistenshop-Verkäufe): " + percent(cashWithdrawTax()) + ".");
        if (isSet(CASH_DEPOSIT_TAX)) list.add("Grundsatz der Steuer auf Bargeld einzahlen: " + percent(cashDepositTax()) + ".");
        if (netheriteMode() != NetheriteMode.AUTO) {
            list.add("Netherit bei Hondo: " + (netheriteMode() == NetheriteMode.OPEN ? "freigegeben" : "gesperrt") + ".");
        }
        if (isSet(NETHERITE_PER_DAY)) list.add("Netherit bei Hondo: höchstens " + netheritePerDay() + " Barren pro Spieler in 24 Stunden.");
        if (!diamondEarly()) list.add("Kein Aufschlag auf Diamanten zum Saisonstart.");
        if (isSet(SELL_STEP)) list.add("Ein verkauftes Paket drückt die Nachfrage um " + decimal(sellStep()) + " (ein gekauftes hebt sie um 1).");
        if (isSet(SATURATED_HOURS)) list.add("Eine gesättigte Ware kauft der Händler " + decimal(saturatedHours()) + " Stunden lang nicht an.");
        if (!loansOpen()) list.add("Basil vergibt keine neuen Kredite.");
        if (isSet(CASINO_DAILY_LIMIT)) list.add("Casino: höchstens " + casinoDailyLimit() + " Schilling Auszahlung pro Spieler in 24 Stunden.");
        if (isSet(TEAM_COST)) list.add("Ein Team zu gründen kostet " + teamCost() + " Schilling (Gebühr an die Staatskasse).");
        if (isSet(SOLO_COST)) {
            list.add("Allein loszuziehen (ein Team für einen einzelnen Spieler) kostet " + soloCost() + " Schilling (Gebühr an die Staatskasse).");
        }
        if (xyz.jupp.minecraft.jail.Judge.current() != null) {
            list.add("Die Admins haben einen Richter bestimmt. Er kann im Namen des Staates kostenlos Fahndungen starten (höchstens "
                    + xyz.jupp.minecraft.jail.JudgeWarrants.WANTED_PER_DAY + " in 24 Stunden, gegen denselben Spieler einmal in "
                    + xyz.jupp.minecraft.jail.JudgeWarrants.REPEAT_DAYS + " Tagen). Das Kopfgeld solcher Fahndungen zahlt die Staatskasse, erst ab "
                    + xyz.jupp.minecraft.jail.JudgeWarrants.WAIT_SECONDS / 60 + " Minuten Flucht und nie an den Richter oder sein Team; "
                    + "diese Auszahlungen sind gewollt.");
        }
        // in the menu's order
        for (String stop : List.of(STOP_SHOP_SELL, STOP_SHOP_BUY, STOP_CHEST_SHOPS, STOP_HONDO, STOP_BAUAMT, STOP_CASH, STOP_CASINO, STOP_TOWN_SHOPS,
                STOP_DRAGON_REWARD)) {
            if (stopped(stop)) list.add("Notfall-Schalter der Admins aktiv: " + STOP_TEXTS.get(stop));
        }
        String dragon = xyz.jupp.minecraft.end.DragonReward.reviewNote();
        if (dragon != null) list.add(dragon);
        String egg = xyz.jupp.minecraft.end.DragonEgg.reviewNote();
        if (egg != null) list.add(egg);
        return list;
    }

    private static String decimal(double value) {
        return String.format(Locale.GERMANY, "%.2f", value);
    }

    private static String percent(double rate) {
        return String.format(Locale.GERMANY, "%.1f %%", rate * 100);
    }

    private static double number(String key, double fallback, double min, double max) {
        String value = values.get(key);
        if (value == null) return fallback;
        try {
            return Math.max(min, Math.min(max, Double.parseDouble(value)));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

}

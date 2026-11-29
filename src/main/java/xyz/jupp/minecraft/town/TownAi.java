package xyz.jupp.minecraft.town;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.config.ConfigManager;
import xyz.jupp.minecraft.database.Database;
import xyz.jupp.minecraft.economy.Market;
import xyz.jupp.minecraft.economy.MarketReview;

import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The gate in front of the language model: whether a villager may ask it at all, and what it has cost.
 * <p>
 * Everything here protects the server and the bill. A request only runs on a worker thread, at most
 * {@link #MAX_IN_FLIGHT} at a time (more players than that get a fixed line at once, nobody waits in a queue), and
 * never again once the month's budget is used up. After failures in a row the model is left alone for a while; a wrong
 * key or model stops it until the config changes. The cost is counted from the token numbers the provider reports,
 * per month in the table town_ai_usage, in millionths of a dollar. The budget is in euros and compared one to one:
 * a dollar is worth less than a euro, so the real bill stays below the limit.
 */
public final class TownAi {

    private TownAi() {}

    public static final String ANTHROPIC_KEY_ENV = "ANTHROPIC_API_KEY";

    private static final int MAX_IN_FLIGHT = 4;
    private static final int FAILURES_BEFORE_PAUSE = 3;
    // one rejected request can be its own content; this many in a row are a setting the model does not take
    private static final int REJECTIONS_BEFORE_OFF = 5;
    private static final long PAUSE_AFTER_FAILURES_MILLIS = 3 * 60_000L;
    private static final long PAUSE_WHEN_LIMITED_MILLIS = 60_000L;
    // the cache prices relative to a normal prompt token (reading a tenth, writing a quarter more)
    private static final double CACHE_READ_FACTOR = 0.1;
    private static final double CACHE_WRITE_FACTOR = 1.25;

    private static final AtomicInteger inFlight = new AtomicInteger();
    private static final AtomicInteger failuresInRow = new AtomicInteger();
    private static final AtomicInteger rejectionsInRow = new AtomicInteger();
    private static volatile long pausedUntil;
    private static volatile @Nullable String lastTrouble;
    // set after a failure that asking again cannot fix; the config it failed with (a changed config gets a new try)
    private static volatile @Nullable String brokenSignature;
    private static volatile boolean switchedOff;
    // the plugin is stopping: no new request, no new client
    private static volatile boolean stopped;

    private static @Nullable Brain brain;
    private static @Nullable String brainSignature;

    // this month, all providers together
    private static volatile YearMonth month = YearMonth.now(Market.ZONE);
    private static final AtomicLong microDollars = new AtomicLong();
    private static final AtomicLong requests = new AtomicLong();
    private static final AtomicLong failures = new AtomicLong();
    private static final AtomicLong inputTokens = new AtomicLong();
    private static final AtomicLong outputTokens = new AtomicLong();


    /* setup */

    /** Blocking, in onEnable: what this month has cost so far. */
    public static void load() {
        stopped = false;
        YearMonth now = YearMonth.now(Market.ZONE);
        long[] sums = Database.queryOne("SELECT COALESCE(SUM(micro_usd), 0), COALESCE(SUM(requests), 0), COALESCE(SUM(failures), 0), "
                        + "COALESCE(SUM(input_tokens + cached_tokens), 0), COALESCE(SUM(output_tokens), 0) FROM town_ai_usage WHERE month = ?",
                row -> new long[]{row.getLong(1), row.getLong(2), row.getLong(3), row.getLong(4), row.getLong(5)}, now.toString());
        month = now;
        microDollars.set(sums == null ? 0 : sums[0]);
        requests.set(sums == null ? 0 : sums[1]);
        failures.set(sums == null ? 0 : sums[2]);
        inputTokens.set(sums == null ? 0 : sums[3]);
        outputTokens.set(sums == null ? 0 : sums[4]);
    }

    private record Setup(String provider, String key, String model, @Nullable String baseUrl, String reasoning) {

        static Setup current() {
            ConfigManager config = ConfigManager.getManager();
            boolean openAi = "openai".equalsIgnoreCase(config.getNpcAiProvider());
            String key;
            if (openAi) {
                key = config.getOpenAiApiKey();
                if (key.isBlank()) key = env(MarketReview.API_KEY_ENV);
            } else {
                key = config.getAnthropicApiKey();
                if (key.isBlank()) key = env(ANTHROPIC_KEY_ENV);
            }
            String baseUrl = config.getNpcAiBaseUrl();
            return new Setup(openAi ? "openai" : "anthropic", key, openAi ? config.getNpcOpenAiModel() : config.getAnthropicModel(),
                    baseUrl.isBlank() ? null : baseUrl, config.getNpcOpenAiReasoning());
        }

        private static String env(String name) {
            String value = System.getenv(name);
            return value == null ? "" : value.trim();
        }

        // never the key itself: this ends up in log lines
        String signature() {
            return provider + "|" + model + "|" + baseUrl + "|" + reasoning + "|" + key.hashCode();
        }
    }

    private static synchronized Brain brain(Setup setup) {
        String signature = setup.signature();
        if (brain != null && signature.equals(brainSignature)) return brain;
        // the new one first: if it cannot be built, the old one must not stay behind closed under its old signature
        Brain old = brain;
        brain = null;
        brainSignature = null;
        if (old != null) old.close();
        if (stopped) throw new IllegalStateException("the plugin is stopping");
        Brain built = "openai".equals(setup.provider())
                ? new OpenAiBrain(setup.key(), setup.model(), setup.baseUrl(), setup.reasoning())
                : new AnthropicBrain(setup.key(), setup.model(), setup.baseUrl());
        brain = built;
        brainSignature = signature;
        Main.getInstance().getSLF4JLogger().info("town talk: the villagers think with {} ({})", setup.provider(), setup.model());
        return built;
    }

    /** In onDisable: from here on no villager asks the model any more, a request on its way is cut off. */
    public static synchronized void shutdown() {
        stopped = true;
        if (brain != null) {
            try {
                brain.close();
            } catch (RuntimeException e) {
                // closing a client must not stop the server from stopping
            }
        }
        brain = null;
        brainSignature = null;
    }


    /* the gate */

    /** Any thread, cheap: whether a villager may ask the model right now. */
    public static boolean ready() {
        if (stopped || switchedOff || !ConfigManager.getManager().isNpcAi()) return false;
        if (System.currentTimeMillis() < pausedUntil || overBudget()) return false;
        Setup setup = Setup.current();
        return !setup.key().isBlank() && !setup.signature().equals(brokenSignature);
    }

    private static boolean overBudget() {
        rollMonth();
        return microDollars.get() >= Math.round(ConfigManager.getManager().getNpcAiMonthlyBudget() * 1_000_000d);
    }

    private static void rollMonth() {
        YearMonth now = YearMonth.now(Market.ZONE);
        if (now.equals(month)) return;
        synchronized (TownAi.class) {
            if (now.equals(month)) return;
            month = now;
            microDollars.set(0);
            requests.set(0);
            failures.set(0);
            inputTokens.set(0);
            outputTokens.set(0);
        }
    }

    /** Whether an admin switched the smalltalk off until the next restart (any thread). */
    public static boolean switchedOff() {
        return switchedOff;
    }

    /** The admins' switch until the next restart (the lasting one is "npcAi" in the config). */
    public static void switchOff(boolean off) {
        switchedOff = off;
        if (!off) {
            pausedUntil = 0;
            brokenSignature = null;
            failuresInRow.set(0);
            rejectionsInRow.set(0);
        }
    }

    /**
     * What became of a question.
     *
     * @param sent   a request went to the provider (it counts for the player's share of the day, answered or not)
     * @param answer the model's answer, null when the villager should say a fixed line instead
     */
    public record Asked(boolean sent, @Nullable Brain.Answer answer) {
        static final Asked NOT_SENT = new Asked(false, null);
    }

    /**
     * Blocking, worker thread: asks the model once. No answer when the model is off, busy, over budget, or the request
     * was declined or failed. Never throws.
     */
    public static @NotNull Asked ask(@NotNull String shared, @NotNull String persona, @NotNull String user) {
        if (!ready()) return Asked.NOT_SENT;
        if (inFlight.incrementAndGet() > MAX_IN_FLIGHT) {
            inFlight.decrementAndGet();
            return Asked.NOT_SENT;
        }
        Setup setup = Setup.current();
        boolean sent = false;
        try {
            // a client that cannot be built (an address that is none) sends nothing
            Brain client = brain(setup);
            sent = true;
            Brain.Answer answer = client.reply(shared, persona, user);
            failuresInRow.set(0);
            rejectionsInRow.set(0);
            book(setup, answer, false);
            return new Asked(true, answer);
        } catch (Brain.BrainException e) {
            trouble(setup, e.trouble(), e.getMessage(), e.billed());
        } catch (RuntimeException e) {
            trouble(setup, Brain.Trouble.FAILED, e.toString(), null);
        } finally {
            inFlight.decrementAndGet();
        }
        return new Asked(sent, null);
    }

    private static void trouble(Setup setup, Brain.Trouble trouble, String message, @Nullable Brain.Answer billed) {
        lastTrouble = trouble + ": " + message;
        // a declined request says nothing about the setup, but it is on the bill
        if (trouble == Brain.Trouble.REFUSED) {
            book(setup, billed, false);
            return;
        }
        book(setup, null, true);
        if (trouble == Brain.Trouble.REJECTED) {
            if (rejectionsInRow.incrementAndGet() < REJECTIONS_BEFORE_OFF) return;
            rejectionsInRow.set(0);
            trouble = Brain.Trouble.FATAL;
        }
        switch (trouble) {
            case FATAL -> {
                brokenSignature = setup.signature();
                Main.getInstance().getSLF4JLogger().warn("town talk: the model is off until the config changes ({}); the villagers use their fixed lines", message);
            }
            case LIMITED -> {
                pausedUntil = System.currentTimeMillis() + PAUSE_WHEN_LIMITED_MILLIS;
                Main.getInstance().getSLF4JLogger().info("town talk: the provider is busy, a minute of fixed lines ({})", message);
            }
            default -> {
                if (failuresInRow.incrementAndGet() >= FAILURES_BEFORE_PAUSE) {
                    failuresInRow.set(0);
                    pausedUntil = System.currentTimeMillis() + PAUSE_AFTER_FAILURES_MILLIS;
                    Main.getInstance().getSLF4JLogger().warn("town talk: {} failures in a row, three minutes of fixed lines ({})",
                            FAILURES_BEFORE_PAUSE, message);
                }
            }
        }
    }

    // worker thread: counts the request, in memory for the gate and in the table for the month
    private static void book(Setup setup, @Nullable Brain.Answer answer, boolean failed) {
        rollMonth();
        long cost = answer == null ? 0 : cost(answer);
        long input = answer == null ? 0 : answer.inputTokens();
        long cached = answer == null ? 0 : answer.cachedTokens() + answer.cacheWriteTokens();
        long output = answer == null ? 0 : answer.outputTokens();
        microDollars.addAndGet(cost);
        requests.incrementAndGet();
        if (failed) failures.incrementAndGet();
        inputTokens.addAndGet(input + cached);
        outputTokens.addAndGet(output);
        try {
            Database.update("""
                    INSERT INTO town_ai_usage (month, provider, requests, failures, input_tokens, cached_tokens, output_tokens, micro_usd)
                    VALUES (?, ?, 1, ?, ?, ?, ?, ?)
                    ON CONFLICT (month, provider) DO UPDATE SET requests = town_ai_usage.requests + 1,
                        failures = town_ai_usage.failures + EXCLUDED.failures,
                        input_tokens = town_ai_usage.input_tokens + EXCLUDED.input_tokens,
                        cached_tokens = town_ai_usage.cached_tokens + EXCLUDED.cached_tokens,
                        output_tokens = town_ai_usage.output_tokens + EXCLUDED.output_tokens,
                        micro_usd = town_ai_usage.micro_usd + EXCLUDED.micro_usd""",
                    month.toString(), setup.provider(), failed ? 1 : 0, input, cached, output, cost);
        } catch (RuntimeException e) {
            // the count in memory still guards the budget until the next restart
            Main.getInstance().getSLF4JLogger().warn("town talk: usage could not be stored: {}", e.toString());
        }
    }

    /** Millionths of a dollar: a price per million tokens is exactly that per token. Rounded up. */
    static long cost(@NotNull Brain.Answer answer) {
        ConfigManager config = ConfigManager.getManager();
        double in = config.getNpcAiPriceInput();
        double out = config.getNpcAiPriceOutput();
        return (long) Math.ceil(answer.inputTokens() * in + answer.cachedTokens() * in * CACHE_READ_FACTOR
                + answer.cacheWriteTokens() * in * CACHE_WRITE_FACTOR + answer.outputTokens() * out);
    }


    /* for the admins (/dorf ki) */

    public static List<String> status() {
        ConfigManager config = ConfigManager.getManager();
        Setup setup = Setup.current();
        rollMonth();
        List<String> lines = new ArrayList<>();
        String state;
        if (!config.isNpcAi()) state = "§caus §7(npcAi in der Config)";
        else if (switchedOff) state = "§caus §7(bis zum Neustart, im Menü /dorf oder /dorf ki an)";
        else if (setup.key().isBlank()) state = "§caus §7(kein API-Schlüssel für " + setup.provider() + ")";
        else if (setup.signature().equals(brokenSignature)) state = "§caus §7(Fehler, bis die Config geändert wird)";
        else if (overBudget()) state = "§caus §7(Monatsbudget erreicht)";
        else if (System.currentTimeMillis() < pausedUntil) state = "§ePause §7(noch " + (pausedUntil - System.currentTimeMillis()) / 1000 + " s)";
        else state = "§aan";
        lines.add("§fKI-Gespräche: " + state);
        lines.add("§7Anbieter: §f" + setup.provider() + " §7Modell: §f" + setup.model());
        lines.add(String.format(Locale.GERMANY, "§7%s: §f%d §7Anfragen (%d fehlgeschlagen), §f%,d §7Tokens rein, §f%,d §7raus",
                month, requests.get(), failures.get(), inputTokens.get(), outputTokens.get()));
        lines.add(String.format(Locale.GERMANY, "§7Kosten diesen Monat: §f%.4f $ §7von §f%.2f §7Budget", microDollars.get() / 1_000_000d,
                config.getNpcAiMonthlyBudget()));
        String trouble = lastTrouble;
        if (trouble != null) lines.add("§7Letzte Störung: §f" + trouble.substring(0, Math.min(160, trouble.length())));
        return lines;
    }

}

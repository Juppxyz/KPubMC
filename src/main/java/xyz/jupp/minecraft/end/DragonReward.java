package xyz.jupp.minecraft.end;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.Nullable;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.database.BankLog;
import xyz.jupp.minecraft.database.Database;
import xyz.jupp.minecraft.economy.AdminSettings;
import xyz.jupp.minecraft.economy.Bank;
import xyz.jupp.minecraft.economy.Bankruptcy;
import xyz.jupp.minecraft.economy.Market;
import xyz.jupp.minecraft.economy.Treasury;
import xyz.jupp.minecraft.inventory.Items;
import xyz.jupp.minecraft.inventory.MainThread;
import xyz.jupp.minecraft.utils.Logger;
import xyz.jupp.minecraft.utils.Tasks;
import xyz.jupp.minecraft.utils.Text;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The reward for the first Ender Dragon of a season (owner's rules, 2026-12-11), paid out of the treasury when it dies:
 * 30 % of the state's free money (the ledger without the savers' deposits and the open bonds) shared by damage among
 * everybody with at least 5 % of the damage, and up to 20 % shared equally by all other participants (a few hits, or a
 * pillar crystal destroyed). A consolation prize is never more than the smallest prize for damage: otherwise one
 * player just under 5 % would get the whole 20 %, many times what somebody just over it gets. What it leaves stays in
 * the treasury. The payout never takes the treasury below the line where the state is broke: then both parts shrink
 * alike. No bonus for the last hit or for being first.
 * <p>
 * Once per season (market_meta 'dragon_paid', a season key): a dragon summoned again with crystals fights just as hard
 * but pays nothing, otherwise a group could farm half the treasury. The admins' emergency switch
 * {@link AdminSettings#STOP_DRAGON_REWARD} holds the payout back without using it up, also one still waiting. A payout
 * the database refused is tried again every minute until it goes through, and made at shutdown if it is still waiting;
 * the damage list is in the console with every failure. The day the first dragon died is kept apart ('dragon_killed'), for the villagers.
 */
public final class DragonReward {

    private DragonReward() {}

    static final String PAID_KEY = "dragon_paid";
    static final String KILLED_KEY = "dragon_killed";
    private static final long RETRY_TICKS = 60 * 20L;
    public static final double DAMAGE_SHARE = 0.30;
    public static final double CONSOLATION_SHARE = 0.20;
    /** From this share of the whole damage on, a player is paid by damage; below it the consolation prize. */
    public static final double DAMAGE_FROM = 0.05;
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd.MM.", Locale.ROOT);

    /** The first dragon's payout: the day, what the treasury paid, to how many. */
    public record Paid(LocalDate day, long total, int people) {}

    private record Result(boolean already, long total, Map<UUID, Long> byDamage, Map<UUID, Long> consolation, Map<UUID, Integer> percent) {}

    // what one payout is to pay: the players by damage (their damage), the others, the damage in percent
    private record Job(Map<UUID, Double> byDamage, List<UUID> others, Map<UUID, Integer> percent) {}

    private static volatile Paid paid;
    private static volatile @Nullable LocalDate killed;
    // when the first dragon died, in this run of the server (0: not in this run)
    private static volatile long killedAt;
    // the dragon event ends this long after the first dragon's death (the island is left, the egg fought over)
    private static final long EVENT_TAIL_MILLIS = 5 * 60_000L;
    // a payout on its way (main thread): a second dragon dying in the meantime waits for nothing
    private static boolean paying;
    // the payout still to make (main thread), and how often it was tried
    private static @Nullable Job pending;
    private static int attempts;

    /** Blocking, in onEnable after a season reset could have run. */
    public static void load() {
        paid = null;
        pending = null;
        paying = false;
        String day = Database.queryOne("SELECT value FROM market_meta WHERE key = ?", row -> row.getString(1), KILLED_KEY);
        try {
            killed = day == null ? null : LocalDate.parse(day);
        } catch (RuntimeException e) {
            killed = LocalDate.now(Market.ZONE);
        }
        String value = Database.queryOne("SELECT value FROM market_meta WHERE key = ?", row -> row.getString(1), PAID_KEY);
        if (value == null) return;
        try {
            JsonObject json = JsonParser.parseString(value).getAsJsonObject();
            paid = new Paid(LocalDate.parse(json.get("day").getAsString()), json.get("total").getAsLong(), json.get("people").getAsInt());
        } catch (RuntimeException e) {
            // a broken value still means: paid
            paid = new Paid(LocalDate.now(Market.ZONE), 0, 0);
        }
    }

    /** The payout of this season, null while the first dragon lives. Any thread. */
    public static @Nullable Paid paid() {
        return paid;
    }

    /** A dragon killed now would pay out (not paid this season, the switch is off). Any thread. */
    public static boolean offered() {
        return paid == null && !AdminSettings.stopped(AdminSettings.STOP_DRAGON_REWARD);
    }

    /** The day the first dragon of the season died, null while none has. Any thread. */
    public static @Nullable LocalDate killed() {
        return killed;
    }

    /** The first dragon of the season died in the last three days (the villagers know). Any thread. */
    public static boolean killedRecently() {
        LocalDate day = killed;
        return day != null && !day.isBefore(LocalDate.now(Market.ZONE).minusDays(3));
    }

    /**
     * The dragon event is on: the season's first dragon lives, or died less than five minutes ago (in this run of the
     * server). Any thread.
     */
    public static boolean eventRunning() {
        return killed == null || System.currentTimeMillis() - killedAt < EVENT_TAIL_MILLIS;
    }

    /** Main thread, DragonFight: a dragon died in the End; the first of the season is written down. */
    static void dragonDied() {
        if (killed != null) return;
        LocalDate today = LocalDate.now(Market.ZONE);
        killed = today;
        killedAt = System.currentTimeMillis();
        Tasks.asyncOrNow(() -> {
            try {
                Database.update("INSERT INTO market_meta (key, value) VALUES (?, ?) ON CONFLICT (key) DO NOTHING", KILLED_KEY, today.toString());
            } catch (RuntimeException e) {
                Main.getInstance().getSLF4JLogger().warn("the first dragon's death could not be saved: {}", e.toString());
            }
        });
    }

    /** For the AI market review: the payout of the last seven days, which is on purpose; null otherwise. */
    public static @Nullable String reviewNote() {
        Paid known = paid;
        if (known == null || known.total() <= 0 || known.day().isBefore(LocalDate.now(Market.ZONE).minusDays(7))) return null;
        return "Der erste Enderdrache der Saison wurde am " + known.day().format(DATE) + " besiegt. Nach der Regel der Admins hat die "
                + "Staatskasse dafür einmalig " + known.total() + " Schilling an " + known.people() + " Kämpfer ausgezahlt "
                + "(30 % des freien Geldes nach Schaden, bis zu 20 % als Trostpreis, nie unter die Pleite-Grenze). Diese Auszahlung ist gewollt.";
    }

    /** Main thread, DragonFight: the dragon of this fight died. Tells everybody, pays if this is the first. */
    static void finish(DragonFight.Fight fight) {
        Map<UUID, Double> damage = new LinkedHashMap<>();
        fight.damage.forEach((uuid, amount) -> {
            if (amount > 0) damage.put(uuid, amount);
        });
        Set<UUID> people = new LinkedHashSet<>(damage.keySet());
        people.addAll(fight.crystals);
        double total = damage.values().stream().mapToDouble(Double::doubleValue).sum();

        List<Map.Entry<UUID, Double>> ranked = new ArrayList<>(damage.entrySet());
        ranked.sort(Map.Entry.<UUID, Double>comparingByValue().reversed());
        List<String> top = new ArrayList<>();
        for (int i = 0; i < Math.min(3, ranked.size()); i++) {
            top.add("§f" + name(ranked.get(i).getKey()) + " §7(" + Math.round(ranked.get(i).getValue() * 100 / total) + " %)");
        }
        Bukkit.broadcast(Text.section(Main.getChatPrefix() + "§5Der Enderdrache ist besiegt!"
                + (top.isEmpty() ? "" : " §7Am meisten Schaden: " + String.join("§8, ", top))));
        Logger.console("dragon " + fight.dragon + " died: " + people.size() + " participants, " + Math.round(total) + " damage");
        if (people.isEmpty()) return;
        if (paid != null || paying) {
            Logger.console("dragon reward: already paid (or being paid) this season, nothing paid");
            return;
        }
        if (AdminSettings.stopped(AdminSettings.STOP_DRAGON_REWARD)) {
            Logger.console("dragon reward: held back by the admins' emergency switch, nothing paid");
            return;
        }

        // paid by damage: from 5 % of it on; if nobody reaches that (a crowd of equals), everybody who hit it
        Map<UUID, Double> byDamage = new LinkedHashMap<>();
        damage.forEach((uuid, amount) -> {
            if (amount >= total * DAMAGE_FROM) byDamage.put(uuid, amount);
        });
        if (byDamage.isEmpty()) byDamage.putAll(damage);
        List<UUID> others = new ArrayList<>();
        for (UUID uuid : people) {
            if (!byDamage.containsKey(uuid)) others.add(uuid);
        }
        Map<UUID, Integer> percent = new LinkedHashMap<>();
        byDamage.forEach((uuid, amount) -> percent.put(uuid, (int) Math.round(amount * 100 / total)));

        paying = true;
        pending = new Job(byDamage, others, percent);
        attempts = 0;
        attempt();
    }

    /*
     * Main thread: one try on a worker; a refused one is tried again a minute later, as long as it takes (giving up
     * would leave the reward open for the next dragon, which then pays it a second time). The admins' switch, turned
     * on in the meantime, holds it back.
     */
    private static void attempt() {
        Job job = pending;
        if (job == null) return;
        if (held(job)) return;
        int attempt = ++attempts;
        Tasks.async(() -> {
            Result result = null;
            try {
                result = pay(job);
            } catch (RuntimeException e) {
                Main.getInstance().getSLF4JLogger().error("dragon reward could not be paid (try {}, the next in a minute), the list: {}",
                        attempt, list(job), e);
            }
            Result done = result;
            MainThread.run(() -> {
                if (pending != job) return;
                if (done == null) {
                    Tasks.syncLater(RETRY_TICKS, DragonReward::attempt);
                    return;
                }
                pending = null;
                paying = false;
                announce(done);
            });
        });
    }

    // the switch was turned on while the payout waited: it is dropped, the reward stays open
    private static boolean held(Job job) {
        if (!AdminSettings.stopped(AdminSettings.STOP_DRAGON_REWARD)) return false;
        pending = null;
        paying = false;
        Logger.console("dragon reward: held back by the admins' emergency switch before it was paid, nothing paid; the list: " + list(job));
        return true;
    }

    /** onDisable, before the database closes: a payout still waiting (its task was cancelled) is made right here. */
    static void shutdown() {
        Job job = pending;
        if (job == null || held(job)) return;
        pending = null;
        try {
            pay(job);
        } catch (RuntimeException e) {
            Main.getInstance().getSLF4JLogger().error("dragon reward could not be paid at shutdown, nothing paid; the next dragon of the season "
                    + "pays it. If you pay these players by hand, turn on the switch 'Drachenbelohnung' in /wirtschaft first. The list: {}",
                    list(job), e);
        }
    }

    // for the console: who was to get what share, so the admins can pay by hand
    private static String list(Job job) {
        List<String> parts = new ArrayList<>();
        job.byDamage().forEach((uuid, amount) -> parts.add(name(uuid) + " " + uuid + " damage " + Math.round(amount)));
        job.others().forEach(uuid -> parts.add(name(uuid) + " " + uuid + " consolation"));
        return String.join("; ", parts);
    }

    // worker: one transaction under the treasury's payout lock, so nothing else spends the same money
    private static Result pay(Job job) {
        Map<UUID, Double> byDamage = job.byDamage();
        List<UUID> others = job.others();
        Map<UUID, Integer> percent = job.percent();
        Result result = Database.inTransaction(connection -> {
            Database.queryOne(connection, "SELECT pg_advisory_xact_lock(?)", row -> 1, Bank.INTEREST_LOCK);
            if (Database.queryOne(connection, "SELECT 1 FROM market_meta WHERE key = ?", row -> 1, PAID_KEY) != null) {
                return new Result(true, 0, Map.of(), Map.of(), Map.of());
            }
            Bankruptcy.Level level = Bankruptcy.level(connection);
            Long bonds = Database.queryOne(connection, "SELECT COALESCE(SUM(payout), 0) FROM state_bonds WHERE NOT repaid", row -> row.getLong(1));
            long free = level.free() - (bonds == null ? 0 : bonds);
            long room = Math.max(0, free - level.brokeBelow());
            long damagePool = Math.max(0, (long) Math.floor(free * DAMAGE_SHARE));
            long consolationPool = others.isEmpty() ? 0 : Math.max(0, (long) Math.floor(free * CONSOLATION_SHARE));
            long wanted = damagePool + consolationPool;
            if (wanted > room) {
                // never below the broke line: both parts shrink alike
                damagePool = wanted == 0 ? 0 : damagePool * room / wanted;
                consolationPool = wanted == 0 ? 0 : consolationPool * room / wanted;
            }
            double damageSum = byDamage.values().stream().mapToDouble(Double::doubleValue).sum();
            Map<UUID, Long> shares = new LinkedHashMap<>();
            for (Map.Entry<UUID, Double> entry : byDamage.entrySet()) {
                shares.put(entry.getKey(), damageSum <= 0 ? 0 : (long) Math.floor(damagePool * entry.getValue() / damageSum));
            }
            long smallest = shares.values().stream().mapToLong(Long::longValue).min().orElse(0);
            Map<UUID, Long> paidByDamage = new LinkedHashMap<>();
            Map<UUID, Long> paidConsolation = new LinkedHashMap<>();
            long total = 0;
            for (Map.Entry<UUID, Long> entry : shares.entrySet()) {
                long share = entry.getValue();
                if (credit(connection, entry.getKey(), share, "Schaden " + percent.getOrDefault(entry.getKey(), 0) + " %")) {
                    paidByDamage.put(entry.getKey(), share);
                    total += share;
                }
            }
            // never more than the smallest prize for damage (when there is one); the rest of the 20 % stays in the treasury
            long each = others.isEmpty() ? 0 : shares.isEmpty() ? consolationPool / others.size() : Math.min(consolationPool / others.size(), smallest);
            for (UUID uuid : others) {
                if (credit(connection, uuid, each, "Trostpreis")) {
                    paidConsolation.put(uuid, each);
                    total += each;
                }
            }
            JsonObject json = new JsonObject();
            json.addProperty("day", LocalDate.now(Market.ZONE).toString());
            json.addProperty("total", total);
            json.addProperty("people", paidByDamage.size() + paidConsolation.size());
            Database.update(connection, "INSERT INTO market_meta (key, value) VALUES (?, ?)", PAID_KEY, json.toString());
            Main.getInstance().getSLF4JLogger().info("dragon reward: free {}, broke line {}, pools {} + {} ({} each, at most the smallest "
                    + "damage prize {}), paid {} to {} players", free, level.brokeBelow(), damagePool, consolationPool, each, smallest, total,
                    paidByDamage.size() + paidConsolation.size());
            return new Result(false, total, paidByDamage, paidConsolation, percent);
        });
        if (!result.already()) {
            paid = new Paid(LocalDate.now(Market.ZONE), result.total(), result.byDamage().size() + result.consolation().size());
            Treasury.committed(-result.total());
        }
        return result;
    }

    // a player without a row (never on the server) gets nothing; the amount must fit the account (INTEGER)
    static boolean credit(java.sql.Connection connection, UUID player, long amount, String note) throws java.sql.SQLException {
        if (amount <= 0 || amount > Integer.MAX_VALUE) return false;
        if (Database.update(connection, "UPDATE players SET money = money + ? WHERE uuid = ? AND money + ? <= ?",
                (int) amount, player, amount, (long) Integer.MAX_VALUE) == 0) return false;
        Treasury.withdraw(connection, Treasury.Source.DRAGON_REWARD, amount, player);
        BankLog.add(connection, player, BankLog.DRAGON_REWARD, amount, note);
        return true;
    }

    private static void announce(@Nullable Result result) {
        if (result == null || result.already()) return;
        if (result.total() <= 0) {
            Bukkit.broadcast(Text.section(Main.getChatPrefix() + "§fDie Staatskasse ist zu leer: Für den ersten Drachen dieser Saison gibt es keine Belohnung."));
            return;
        }
        int count = result.byDamage().size() + result.consolation().size();
        Bukkit.broadcast(Text.section(Main.getChatPrefix() + "§fDie Staatskasse zahlt §a" + Items.format(result.total())
                + " Schilling §fan §e" + count + " §fKämpfer aus."));
        result.byDamage().forEach((uuid, amount) -> {
            Player player = Bukkit.getPlayer(uuid);
            if (player != null) player.sendMessage(Text.section(Main.getChatPrefix() + "§fDeine Drachenprämie: §a+" + Items.format(amount)
                    + " Schilling §7(" + result.percent().getOrDefault(uuid, 0) + " % des Schadens)"));
        });
        result.consolation().forEach((uuid, amount) -> {
            Player player = Bukkit.getPlayer(uuid);
            if (player != null) player.sendMessage(Text.section(Main.getChatPrefix() + "§fDein Trostpreis für den Drachenkampf: §a+"
                    + Items.format(amount) + " Schilling"));
        });
    }

    private static String name(UUID uuid) {
        String name = Bukkit.getOfflinePlayer(uuid).getName();
        return name == null ? "?" : name;
    }
}

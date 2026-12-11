package xyz.jupp.minecraft.jail;

import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.cache.CacheHandler;
import xyz.jupp.minecraft.cache.PlayerCacheObject;
import xyz.jupp.minecraft.database.Database;
import xyz.jupp.minecraft.utils.JailHandler;
import xyz.jupp.minecraft.utils.Logger;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * What the judge does with /bestrafung, logged in judge_actions (like every command in command_log, and on the console
 * like an admin's jail). A warrant of the judge is the state's (no fee, the treasury pays the bounty), with rules so it
 * is no way to farm bounties for friends:
 * <ul>
 *   <li>at most WANTED_PER_DAY warrants in 24 hours, and the same player at most once in REPEAT_DAYS (any judge),</li>
 *   <li>only on someone who is neither wanted nor in jail, never the judge or an admin,</li>
 *   <li>the state pays its bounty only once the wanted player was WAIT_SECONDS on the run where hunters can reach them
 *   (Loans.bounty; a catch arranged right after the warrant brings nothing from the state, and no team points),</li>
 *   <li>never to the judge or the judge's team: their kill brings no state money, and the Sheriff does not take such a head
 *   from them (DeathListener, Sheriff).</li>
 * </ul>
 * Database methods block.
 */
public final class JudgeWarrants {

    private JudgeWarrants() {}

    public static final int WANTED_PER_DAY = 3;
    public static final int REPEAT_DAYS = 7;
    public static final int WAIT_SECONDS = 30 * 60;
    public static final int JAIL_MAX_HOURS = JailHandler.DEATH_SENTENCE_HOURS;
    // the warrant the judge started is the running one if that began within this time of it (cache and database
    // write their own clocks, an escape or a new warrant starts later)
    private static final long SAME_WARRANT_MILLIS = 60_000L;

    /** A warrant of the judge: who started it, their team at the time, when it started (epoch millis). */
    public record Warrant(UUID judge, @Nullable String judgeTeam, long since) {}

    // the newest warrant of a judge per player
    private static final Map<UUID, Warrant> warrants = new ConcurrentHashMap<>();

    /** Blocking, in onEnable. */
    public static int load() {
        warrants.clear();
        Database.query("SELECT DISTINCT ON (target_uuid) target_uuid, judge_uuid, judge_team, created_ms FROM judge_actions "
                + "WHERE action = 'WANTED' ORDER BY target_uuid, created_ms DESC", row -> {
            warrants.put(row.getObject(1, UUID.class), new Warrant(row.getObject(2, UUID.class), row.getString(3), row.getLong(4)));
            return null;
        });
        return warrants.size();
    }

    /**
     * Any thread: the judge's warrant if it is the player's running one; wantedSince and jailEnd are the warrant's start
     * and end (0 = until caught, as every warrant of the judge).
     */
    public static @Nullable Warrant matching(@NotNull UUID player, long wantedSince, long jailEnd) {
        if (jailEnd != 0 || wantedSince <= 0) return null;
        Warrant warrant = warrants.get(player);
        return warrant != null && Math.abs(warrant.since() - wantedSince) <= SAME_WARRANT_MILLIS ? warrant : null;
    }

    /** The judge or someone of the judge's team (then) would get the head of this warrant. */
    public static boolean ownCircle(@NotNull Warrant warrant, @Nullable UUID hunter, @Nullable String hunterTeam) {
        return warrant.judge().equals(hunter) || (hunterTeam != null && hunterTeam.equals(warrant.judgeTeam()));
    }

    public enum Outcome { OK, LIMIT, REPEAT, BUSY }

    public record Result(Outcome outcome, int usedToday) {}

    /**
     * Worker: the judge's warrant on the target (until caught, the state's bounty), with the wanted broadcast; BUSY if
     * the target is wanted or jailed meanwhile. One at a time, so the limits hold.
     */
    public static synchronized Result want(@NotNull Player judge, @Nullable String judgeTeam, @NotNull Player target, @NotNull String reason) {
        long now = System.currentTimeMillis();
        Integer today = Database.queryOne("SELECT COUNT(*) FROM judge_actions WHERE judge_uuid = ? AND action = 'WANTED' AND created_ms > ?",
                row -> row.getInt(1), judge.getUniqueId(), now - 24L * 3600_000L);
        int used = today == null ? 0 : today;
        if (used >= WANTED_PER_DAY) return new Result(Outcome.LIMIT, used);
        Integer before = Database.queryOne("SELECT COUNT(*) FROM judge_actions WHERE target_uuid = ? AND action = 'WANTED' AND created_ms > ?",
                row -> row.getInt(1), target.getUniqueId(), now - REPEAT_DAYS * 24L * 3600_000L);
        if (before != null && before > 0) return new Result(Outcome.REPEAT, used);
        // logged first: a warrant the log does not know would pay like any other after a restart
        Long id = Database.queryOne("INSERT INTO judge_actions (judge_uuid, judge_name, judge_team, action, target_uuid, target_name, reason, created_ms) "
                        + "VALUES (?, ?, ?, 'WANTED', ?, ?, ?, ?) RETURNING id", row -> row.getLong(1),
                judge.getUniqueId(), judge.getName(), judgeTeam, target.getUniqueId(), target.getName(), reason, now);
        Warrant warrant = new Warrant(judge.getUniqueId(), judgeTeam, now);
        Warrant previous = warrants.put(target.getUniqueId(), warrant);
        if (!JailHandler.markWantedUntilCaughtIfFree(target, "Fahndung des Richters: " + reason)) {
            Database.update("DELETE FROM judge_actions WHERE id = ?", id);
            if (previous != null) warrants.put(target.getUniqueId(), previous);
            else warrants.remove(target.getUniqueId(), warrant);
            return new Result(Outcome.BUSY, used);
        }
        // paying the Bauamt bills of the target must not end the judge's warrant (as for an admin's)
        xyz.jupp.minecraft.building.Bauamt.warrantShared(target.getUniqueId());
        PlayerCacheObject pco = CacheHandler.getInstance().getPlayerInCache(target);
        Logger.console("Richter " + judge.getName() + ": Fahndung gegen " + target.getName() + " (seit " + pco.getWantedSince() + "). Grund: " + reason);
        return new Result(Outcome.OK, used + 1);
    }

    /** Worker: the judge put the target in jail (JailHandler.jailPlayer did it), logged. */
    public static void jailed(@NotNull Player judge, @Nullable String judgeTeam, @NotNull Player target, int minutes, @NotNull String reason) {
        log(judge, judgeTeam, "JAIL", target, minutes, reason, System.currentTimeMillis());
        Logger.console("Richter " + judge.getName() + ": " + target.getName() + " für " + minutes + " min ins Gefängnis. Grund: " + reason);
    }

    // the jail time goes into minutes (since jails start at one minute); hours stays empty, older rows have it
    private static void log(Player judge, @Nullable String judgeTeam, String action, Player target, @Nullable Integer minutes, String reason, long at) {
        try {
            Database.update("INSERT INTO judge_actions (judge_uuid, judge_name, judge_team, action, target_uuid, target_name, minutes, reason, created_ms) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    judge.getUniqueId(), judge.getName(), judgeTeam, action, target.getUniqueId(), target.getName(), minutes, reason, at);
        } catch (RuntimeException e) {
            // the punishment stands, the console line above still names it
            Main.getInstance().getSLF4JLogger().error("Judge action {} of {} on {} could not be logged", action, judge.getName(), target.getName(), e);
        }
    }
}

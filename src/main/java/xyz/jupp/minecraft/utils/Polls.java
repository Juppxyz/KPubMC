package xyz.jupp.minecraft.utils;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.block.Block;
import org.bukkit.block.Sign;
import org.bukkit.block.sign.Side;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.database.Database;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Polls on signs (/umfrage): an admin writes the question on a sign and starts the poll there; a right click votes yes,
 * a left click no, one vote per player that can be changed. The sign's last line shows the count. Polls and their votes
 * live in opinion_polls / opinion_votes and are kept in memory by the sign's position (read on any thread); the
 * database methods block (workers), the sign is drawn on the main thread.
 */
public final class Polls {

    private Polls() {}

    /** The line of the sign that shows the count (the question takes the three above it). */
    public static final int COUNT_LINE = 3;

    public record Pos(String world, int x, int y, int z) {
        public static Pos of(@NotNull Block block) {
            return new Pos(block.getWorld().getName(), block.getX(), block.getY(), block.getZ());
        }
    }

    public record Poll(int id, Pos pos, String question, boolean ended, int yes, int no) {
        Poll counted(int yes, int no) {
            return new Poll(id, pos, question, ended, yes, no);
        }
    }

    private static final Map<Pos, Poll> polls = new ConcurrentHashMap<>();

    /** Blocking, in onEnable: the polls with their counts; returns how many there are. */
    public static int load() {
        polls.clear();
        Database.query("""
                SELECT p.id, p.world, p.x, p.y, p.z, p.question, p.ended_at IS NOT NULL AS ended,
                       COUNT(*) FILTER (WHERE v.yes) AS yes, COUNT(*) FILTER (WHERE NOT v.yes) AS no
                FROM opinion_polls p LEFT JOIN opinion_votes v ON v.poll_id = p.id
                GROUP BY p.id ORDER BY p.id""", row -> {
            Pos pos = new Pos(row.getString("world"), row.getInt("x"), row.getInt("y"), row.getInt("z"));
            polls.put(pos, new Poll(row.getInt("id"), pos, row.getString("question"), row.getBoolean("ended"),
                    row.getInt("yes"), row.getInt("no")));
            return null;
        });
        return polls.size();
    }

    public static @Nullable Poll at(@NotNull Block block) {
        return polls.isEmpty() ? null : polls.get(Pos.of(block));
    }

    public static List<Poll> all() {
        return polls.values().stream().sorted((a, b) -> Integer.compare(a.id(), b.id())).toList();
    }

    /** Blocking: a new poll on the sign at pos; null if there is one already. */
    public static @Nullable Poll start(@NotNull Pos pos, @NotNull String question, @NotNull String by) {
        Integer id = Database.queryOne("""
                INSERT INTO opinion_polls (world, x, y, z, question, started_by) VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT (world, x, y, z) DO NOTHING RETURNING id""",
                row -> row.getInt(1), pos.world(), pos.x(), pos.y(), pos.z(), question, by);
        if (id == null) return null;
        Poll poll = new Poll(id, pos, question, false, 0, 0);
        polls.put(pos, poll);
        Main.getInstance().getSLF4JLogger().info("poll {} started by {}: {}", id, by, question);
        return poll;
    }

    /** Blocking: no more votes; the poll with its final count. */
    public static @Nullable Poll end(@NotNull Pos pos) {
        Poll poll = polls.get(pos);
        if (poll == null || poll.ended()) return poll;
        Database.update("UPDATE opinion_polls SET ended_at = now() WHERE id = ?", poll.id());
        Poll ended = new Poll(poll.id(), pos, poll.question(), true, poll.yes(), poll.no());
        polls.put(pos, ended);
        return ended;
    }

    /** Blocking: the poll and its votes are gone (the sign stays). */
    public static @Nullable Poll delete(@NotNull Pos pos) {
        Poll poll = polls.remove(pos);
        if (poll != null) Database.update("DELETE FROM opinion_polls WHERE id = ?", poll.id());
        return poll;
    }

    /** What a vote did. */
    public enum Vote { COUNTED, CHANGED, SAME, ENDED, GONE }

    public record VoteResult(Vote vote, @Nullable Poll poll) {}

    /** Blocking: the player's vote (yes or no), a second vote changes the first. One at a time, so the counts stay in order. */
    public static synchronized VoteResult vote(@NotNull Pos pos, @NotNull UUID player, boolean yes) {
        Poll poll = polls.get(pos);
        if (poll == null) return new VoteResult(Vote.GONE, null);
        if (poll.ended()) return new VoteResult(Vote.ENDED, poll);
        Boolean before = Database.queryOne("SELECT yes FROM opinion_votes WHERE poll_id = ? AND player_uuid = ?",
                row -> row.getBoolean(1), poll.id(), player);
        if (before != null && before == yes) return new VoteResult(Vote.SAME, poll);
        Database.update("""
                INSERT INTO opinion_votes (poll_id, player_uuid, yes) VALUES (?, ?, ?)
                ON CONFLICT (poll_id, player_uuid) DO UPDATE SET yes = EXCLUDED.yes, voted_at = now()""", poll.id(), player, yes);
        int[] count = Database.queryOne("""
                SELECT COUNT(*) FILTER (WHERE yes), COUNT(*) FILTER (WHERE NOT yes) FROM opinion_votes WHERE poll_id = ?""",
                row -> new int[]{row.getInt(1), row.getInt(2)}, poll.id());
        Poll counted = count == null ? poll : poll.counted(count[0], count[1]);
        // deleted meanwhile: the vote went with it (cascade), nothing to draw
        if (polls.replace(pos, counted) == null) return new VoteResult(Vote.GONE, null);
        return new VoteResult(before == null ? Vote.COUNTED : Vote.CHANGED, counted);
    }

    /** Main thread: the count on the sign's last line; waxed, so nobody writes on it by hand. */
    public static void draw(@NotNull Block block, @Nullable Poll poll) {
        if (!(block.getState() instanceof Sign sign)) return;
        sign.getSide(Side.FRONT).line(COUNT_LINE, poll == null ? Component.empty() : countLine(poll));
        sign.setWaxed(poll != null);
        sign.update(true, false);
    }

    // short enough for a sign (about 15 characters); dark colours, the sign's text is black by default
    private static Component countLine(Poll poll) {
        Component yes = Component.text((poll.ended() ? "" : "Ja ") + poll.yes(), NamedTextColor.DARK_GREEN);
        Component no = Component.text((poll.ended() ? "" : "Nein ") + poll.no(), NamedTextColor.DARK_RED);
        if (poll.ended()) return Component.text("Ende ").append(yes).append(Component.text(" : ")).append(no);
        return yes.append(Component.text(" | ")).append(no);
    }

}

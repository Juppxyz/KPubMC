package xyz.jupp.minecraft.utils;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.block.Block;
import org.bukkit.block.Sign;
import org.bukkit.block.sign.Side;
import org.bukkit.block.sign.SignSide;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.database.Database;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Polls on signs (/umfrage). An admin starts one on any sign (the question is what the sign says) and ends or removes
 * it by hand. A player types a question into the chat and hangs a sign for it on the opinion board: one poll at a time,
 * gone after {@link #PLAYER_DAYS} days, the sign with it. A right click votes yes, a left click no, one vote per player
 * that can be changed; the sign's last line shows the count. A removed poll stays in opinion_polls with its votes (the
 * admins' list). The running ones are kept in memory by the sign's position (read on any thread); the database methods
 * block (workers), the sign is drawn on the main thread.
 */
public final class Polls {

    private Polls() {}

    /** The line of the sign that shows the count (the question takes the three above it). */
    public static final int COUNT_LINE = 3;
    /** About as many characters as a sign line holds (90 pixels, most letters 6). */
    public static final int LINE_CHARS = 15;
    /** A player's poll runs this long. */
    public static final int PLAYER_DAYS = 3;
    public static final int PAGE_SIZE = 10;

    public record Pos(String world, int x, int y, int z) {
        public static Pos of(@NotNull Block block) {
            return new Pos(block.getWorld().getName(), block.getX(), block.getY(), block.getZ());
        }
    }

    /** A running poll; an admin's has no owner and no end time (expiresAt 0). */
    public record Poll(int id, Pos pos, String question, String startedBy, @Nullable UUID owner, long expiresAt,
                       boolean ended, int yes, int no) {
        Poll counted(int yes, int no) {
            return new Poll(id, pos, question, startedBy, owner, expiresAt, ended, yes, no);
        }

        Poll asEnded() {
            return new Poll(id, pos, question, startedBy, owner, expiresAt, true, yes, no);
        }
    }

    private static final Map<Pos, Poll> polls = new ConcurrentHashMap<>();

    /** Blocking, in onEnable: the running polls with their counts; returns how many there are. */
    public static int load() {
        polls.clear();
        Database.query("""
                SELECT p.id, p.world, p.x, p.y, p.z, p.question, p.started_by, p.owner_uuid, p.expires_at,
                       p.ended_at IS NOT NULL AS ended,
                       COUNT(*) FILTER (WHERE v.yes) AS yes, COUNT(*) FILTER (WHERE NOT v.yes) AS no
                FROM opinion_polls p LEFT JOIN opinion_votes v ON v.poll_id = p.id
                WHERE p.removed_at IS NULL
                GROUP BY p.id ORDER BY p.id""", row -> {
            Pos pos = new Pos(row.getString("world"), row.getInt("x"), row.getInt("y"), row.getInt("z"));
            polls.put(pos, new Poll(row.getInt("id"), pos, row.getString("question"), row.getString("started_by"),
                    row.getObject("owner_uuid", UUID.class), millis(row.getTimestamp("expires_at")),
                    row.getBoolean("ended"), row.getInt("yes"), row.getInt("no")));
            return null;
        });
        return polls.size();
    }

    private static long millis(@Nullable Timestamp time) {
        return time == null ? 0 : time.getTime();
    }

    public static @Nullable Poll at(@NotNull Block block) {
        return polls.isEmpty() ? null : polls.get(Pos.of(block));
    }

    public static List<Poll> all() {
        return polls.values().stream().sorted((a, b) -> Integer.compare(a.id(), b.id())).toList();
    }

    /** The player's running poll, null if none. */
    public static @Nullable Poll ofOwner(@NotNull UUID player) {
        for (Poll poll : polls.values()) {
            if (player.equals(poll.owner())) return poll;
        }
        return null;
    }

    /** The players' polls whose time is up. */
    public static List<Poll> expired() {
        long now = System.currentTimeMillis();
        return polls.values().stream().filter(poll -> poll.expiresAt() != 0 && poll.expiresAt() <= now).toList();
    }

    /** Blocking: an admin's poll on the sign at pos; null if the sign has one already. */
    public static @Nullable Poll start(@NotNull Pos pos, @NotNull String question, @NotNull String by) {
        Integer id = Database.queryOne("""
                INSERT INTO opinion_polls (world, x, y, z, question, started_by) VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT DO NOTHING RETURNING id""",
                row -> row.getInt(1), pos.world(), pos.x(), pos.y(), pos.z(), question, by);
        if (id == null) return null;
        Poll poll = new Poll(id, pos, question, by, null, 0, false, 0, 0);
        polls.put(pos, poll);
        Main.getInstance().getSLF4JLogger().info("poll {} started by {}: {}", id, by, question);
        return poll;
    }

    /** Blocking: a player's poll on the sign at pos, for PLAYER_DAYS days; null if the player or the sign has one already. */
    public static @Nullable Poll startForPlayer(@NotNull Pos pos, @NotNull String question, @NotNull UUID owner, @NotNull String name) {
        Poll poll = Database.queryOne("""
                INSERT INTO opinion_polls (world, x, y, z, question, started_by, owner_uuid, expires_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, now() + make_interval(days => ?))
                ON CONFLICT DO NOTHING RETURNING id, expires_at""",
                row -> new Poll(row.getInt(1), pos, question, name, owner, millis(row.getTimestamp(2)), false, 0, 0),
                pos.world(), pos.x(), pos.y(), pos.z(), question, name, owner, PLAYER_DAYS);
        if (poll == null) return null;
        polls.put(pos, poll);
        Main.getInstance().getSLF4JLogger().info("poll {} started by player {}: {}", poll.id(), name, question);
        return poll;
    }

    /** Blocking: no more votes; the poll with its final count. */
    public static @Nullable Poll end(@NotNull Pos pos) {
        Poll poll = polls.get(pos);
        if (poll == null || poll.ended()) return poll;
        Database.update("UPDATE opinion_polls SET ended_at = now() WHERE id = ?", poll.id());
        Poll ended = poll.asEnded();
        polls.put(pos, ended);
        return ended;
    }

    /** Blocking: the poll is over and off the sign; it stays with its votes for the admins' list. */
    public static @Nullable Poll remove(@NotNull Pos pos) {
        Poll poll = polls.remove(pos);
        if (poll == null) return null;
        Database.update("UPDATE opinion_polls SET removed_at = now(), ended_at = COALESCE(ended_at, now()) WHERE id = ?", poll.id());
        Main.getInstance().getSLF4JLogger().info("poll {} removed: {} yes, {} no", poll.id(), poll.yes(), poll.no());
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
        // removed meanwhile: nothing to draw
        if (polls.replace(pos, counted) == null) return new VoteResult(Vote.GONE, null);
        return new VoteResult(before == null ? Vote.COUNTED : Vote.CHANGED, counted);
    }


    /* the admins' list: every poll there was */

    /** A poll of the list; ended, expires and removed are null where they did not happen (or do not apply). */
    public record Entry(int id, String question, String startedBy, boolean byPlayer, Instant started,
                        @Nullable Instant ended, @Nullable Instant expires, @Nullable Instant removed, int yes, int no) {}

    public record Page(List<Entry> entries, int total) {}

    /** Blocking: page (from 0) of all polls, the newest first. */
    public static Page history(int page) {
        int[] total = {0};
        List<Entry> entries = Database.query("""
                SELECT p.id, p.question, p.started_by, p.owner_uuid IS NOT NULL AS by_player, p.started_at, p.ended_at,
                       p.expires_at, p.removed_at,
                       COUNT(*) FILTER (WHERE v.yes) AS yes, COUNT(*) FILTER (WHERE NOT v.yes) AS no, COUNT(*) OVER () AS total
                FROM opinion_polls p LEFT JOIN opinion_votes v ON v.poll_id = p.id
                GROUP BY p.id ORDER BY p.id DESC LIMIT ? OFFSET ?""", row -> {
            total[0] = row.getInt("total");
            return new Entry(row.getInt("id"), row.getString("question"), row.getString("started_by"), row.getBoolean("by_player"),
                    instant(row, "started_at"), instant(row, "ended_at"), instant(row, "expires_at"), instant(row, "removed_at"),
                    row.getInt("yes"), row.getInt("no"));
        }, PAGE_SIZE, page * PAGE_SIZE);
        if (entries.isEmpty() && page > 0) total[0] = Database.queryOne("SELECT COUNT(*) FROM opinion_polls", row -> row.getInt(1));
        return new Page(entries, total[0]);
    }

    private static @Nullable Instant instant(ResultSet row, String column) throws SQLException {
        Timestamp time = row.getTimestamp(column);
        return time == null ? null : time.toInstant();
    }


    /* the sign */

    /** A question on the three lines of a sign, broken between words; null if it does not fit (or is empty). */
    public static @Nullable List<String> wrap(@NotNull String question) {
        List<String> lines = new ArrayList<>();
        StringBuilder line = new StringBuilder();
        for (String word : question.trim().split("\\s+")) {
            if (word.isEmpty()) continue;
            if (!line.isEmpty() && line.length() + 1 + word.length() > LINE_CHARS) {
                lines.add(line.toString());
                line.setLength(0);
            }
            // a word longer than a line goes over two
            while (word.length() > LINE_CHARS) {
                lines.add(word.substring(0, LINE_CHARS));
                word = word.substring(LINE_CHARS);
            }
            if (!line.isEmpty()) line.append(' ');
            line.append(word);
        }
        if (!line.isEmpty()) lines.add(line.toString());
        return lines.isEmpty() || lines.size() > COUNT_LINE ? null : lines;
    }

    /** Main thread: the question on the sign's top lines, waxed at once (a player's poll, written by the server). */
    public static void write(@NotNull Block block, @NotNull List<String> lines) {
        if (!(block.getState() instanceof Sign sign)) return;
        SignSide front = sign.getSide(Side.FRONT);
        for (int line = 0; line <= COUNT_LINE; line++) {
            front.line(line, Component.text(line < lines.size() ? lines.get(line) : ""));
        }
        sign.setWaxed(true);
        sign.update(true, false);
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
        // the separator gets its own colour, else it takes the green of the yes count it is appended to
        Component separator = Component.text(poll.ended() ? " : " : " | ", NamedTextColor.DARK_GRAY);
        if (poll.ended()) return Component.text("Ende ").append(yes).append(separator).append(no);
        return Component.empty().append(yes).append(separator).append(no);
    }

}

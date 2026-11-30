package xyz.jupp.minecraft.town;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.jupp.minecraft.database.Database;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * What one villager remembers about one player (a row of town_memory): how often they talked, a few notes about the
 * player, the last lines of their talk and the hints already given. Small on purpose: it is sent along with every
 * request to the model. Immutable; {@link #after} gives the memory after one more exchange.
 *
 * @param notes   short facts the player told about themself, oldest first
 * @param history the last lines, "S: ..." said by the player and "D: ..." by the villager
 * @param hints   ids of the hints this villager already gave the player
 */
public record TalkMemory(int talks, long firstTalk, long lastTalk, @NotNull List<String> notes, @NotNull List<String> history,
                         @NotNull Set<String> hints) {

    static final TalkMemory NONE = new TalkMemory(0, 0, 0, List.of(), List.of(), Set.of());

    static final int MAX_NOTES = 5;
    static final int MAX_HISTORY = 8;
    static final int MAX_LINE = 200;
    static final String PLAYER = "S: ";
    static final String VILLAGER = "D: ";

    /** The memory after the player said {@code said} (null: only spoke to the villager) and the villager answered. */
    TalkMemory after(@Nullable String said, @NotNull String answer, @Nullable String note, @Nullable String hintId, long now) {
        List<String> lines = new ArrayList<>(history);
        if (said != null) lines.add(PLAYER + clip(said));
        lines.add(VILLAGER + clip(answer));
        while (lines.size() > MAX_HISTORY) lines.removeFirst();

        List<String> known = new ArrayList<>(notes);
        if (note != null && !note.isBlank() && known.stream().noneMatch(note::equalsIgnoreCase)) {
            known.add(note);
            while (known.size() > MAX_NOTES) known.removeFirst();
        }
        Set<String> given = hints;
        if (hintId != null) {
            given = new LinkedHashSet<>(hints);
            given.add(hintId);
        }
        return new TalkMemory(talks + 1, firstTalk == 0 ? now : firstTalk, now, List.copyOf(known), List.copyOf(lines), Set.copyOf(given));
    }

    private static String clip(String text) {
        String line = text.replace('\n', ' ').replace('\r', ' ');
        return line.length() <= MAX_LINE ? line : Talk.head(line, MAX_LINE);
    }


    /* table town_memory (blocking) */

    /** Everything the villagers remember about the player, by villager id. */
    static Map<String, TalkMemory> load(@NotNull UUID player) {
        Map<String, TalkMemory> memories = new HashMap<>();
        Database.query("SELECT npc, talks, first_talk, last_talk, notes, history, hints FROM town_memory WHERE player_uuid = ?", row -> {
            memories.put(row.getString(1), new TalkMemory(row.getInt(2), row.getTimestamp(3).getTime(), row.getTimestamp(4).getTime(),
                    split(row.getString(5), "\n"), split(row.getString(6), "\n"), Set.copyOf(split(row.getString(7), ","))));
            return null;
        }, player);
        return memories;
    }

    static void save(@NotNull UUID player, @NotNull String npc, @NotNull TalkMemory memory) {
        Database.update("""
                INSERT INTO town_memory (player_uuid, npc, talks, first_talk, last_talk, notes, history, hints)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (player_uuid, npc) DO UPDATE SET talks = EXCLUDED.talks, last_talk = EXCLUDED.last_talk,
                    notes = EXCLUDED.notes, history = EXCLUDED.history, hints = EXCLUDED.hints""",
                player, npc, memory.talks(), new Timestamp(memory.firstTalk()), new Timestamp(memory.lastTalk()),
                String.join("\n", memory.notes()), String.join("\n", memory.history()), String.join(",", memory.hints()));
    }

    /**
     * Blocking, once per key: these villagers forget what they themselves said earlier, with every player (the rest of
     * what they know stays). For a role that changed: the old lines stand under "Du:" in every prompt, and the rules
     * tell the model to stand by them (Marit had a tent, Henriette worked at the station). Returns how many rows.
     */
    public static int forgetOwnLinesOnce(@NotNull String key, @NotNull List<String> npcs) {
        return Database.inTransaction(connection -> {
            if (Database.update(connection, "INSERT INTO market_meta (key, value) VALUES (?, '1') ON CONFLICT (key) DO NOTHING", key) == 0) return 0;
            int cleared = 0;
            for (String npc : npcs) cleared += Database.update(connection, "UPDATE town_memory SET history = '' WHERE npc = ? AND history <> ''", npc);
            return cleared;
        });
    }

    /** Admins: the villagers forget the player. Returns how many did. */
    static int forget(@NotNull UUID player) {
        return Database.update("DELETE FROM town_memory WHERE player_uuid = ?", player);
    }

    private static List<String> split(@Nullable String text, String separator) {
        if (text == null || text.isEmpty()) return List.of();
        List<String> parts = new ArrayList<>();
        for (String part : text.split(separator)) {
            if (!part.isBlank()) parts.add(part);
        }
        return List.copyOf(parts);
    }

}

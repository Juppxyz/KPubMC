package xyz.jupp.minecraft.town;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.inventory.Items;
import xyz.jupp.minecraft.team.Teams;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * What the villagers say and know, read once at startup from three files of the plugin jar: {@code town/cast.json}
 * (who they are: the persona an AI plays), {@code town/lines.json} (their fixed lines, used without an AI and for the
 * small remarks at the counter) and {@code town/world.json} (what there is on the server, and the hints they drop).
 * A file of the same name in {@code plugins/kpub/town/} replaces the built-in one, so texts can be changed without a
 * new jar. Everything here is read on any thread after the load; a missing or broken file leaves plain defaults.
 */
public final class TownTexts {

    private TownTexts() {}

    /** The kinds of fixed lines. {name} stands for the player, {hint} (only in HINT) for the hint. */
    public enum Kind {
        /** the first time a player speaks to the villager */
        FIRST,
        /** hello to someone they know */
        GREET,
        /** a remark about themselves, the town or the day */
        CHAT,
        /** when the player says something and no AI answers */
        DEFLECT,
        /** when the player hits them */
        HIT,
        /** when the counter opens */
        SHOP,
        /** after a purchase */
        THANKS,
        /** how they pass on a hint, with {hint} */
        HINT,
        /** a keeper after closing time, standing somewhere else than at the stall */
        OFF,
        /** what a keeper tells about tomorrow's wares after a round, with {wares} */
        TIP,
        /** a keeper after closing time who does not understand: nothing about the stall, the work or ordering */
        OFF_DEFLECT,
        /** a keeper after closing time who is hit */
        OFF_HIT
    }

    public record Persona(@NotNull String about, @NotNull String persona, @NotNull String style, @NotNull List<String> topics) {}

    /** A hint the villagers drop; its text with the prices of the moment filled in (see {@link #world()}). */
    public record Hint(@NotNull String id, @NotNull String topic, @NotNull String text) {
        @Override
        public @NotNull String text() {
            return prices(text);
        }
    }

    // a keeper's own deflect and hit lines are written for the open stall (the oven, the barrel, "order something"):
    // after closing time the keeper says one of the plain ones below unless they have "off_deflect"/"off_hit" lines
    private static final Map<Kind, List<String>> DEFAULT_LINES = Map.ofEntries(
            Map.entry(Kind.FIRST, List.of("Ein neues Gesicht! Willkommen in der Stadt, {name}.")),
            Map.entry(Kind.GREET, List.of("Na, {name}? Auch wieder da.", "Tag, {name}.")),
            Map.entry(Kind.CHAT, List.of("Ruhiger Tag heute.", "Man kommt ja zu nichts.")),
            Map.entry(Kind.DEFLECT, List.of("Hm. Da fragst du den Falschen.", "Darüber muss ich erst nachdenken.")),
            Map.entry(Kind.HIT, List.of("He! Lass das.", "Aua! Was soll das?")),
            Map.entry(Kind.SHOP, List.of("Schau dich ruhig um.")),
            Map.entry(Kind.THANKS, List.of("Danke dir!")),
            Map.entry(Kind.HINT, List.of("Hab ich neulich gehört: {hint}")),
            Map.entry(Kind.OFF, List.of("Feierabend. Der Laden macht morgen früh wieder auf.", "Heute verkaufe ich nichts mehr. Morgen wieder.")),
            Map.entry(Kind.TIP, List.of("Unter uns: Morgen gibt es bei mir {wares}.")),
            Map.entry(Kind.OFF_DEFLECT, List.of("Hm. Da fragst du den Falschen.", "Feierabend ist Feierabend, da denk ich an nichts Schweres.",
                    "Da bin ich überfragt, ehrlich.")),
            Map.entry(Kind.OFF_HIT, List.of("He! Lass das.", "Aua! Nicht mal nach Feierabend hat man seine Ruhe.", "Was soll das? Ich hab frei!")));

    /**
     * The texts of Fritzi's Extrablatt (rumors.json): per kind of news its sentences ({team} or {player} is filled in),
     * and the small lists around them.
     */
    public record Rumours(@NotNull Map<String, List<String>> kinds, @NotNull List<String> gossip, @NotNull List<String> broke,
                          @NotNull List<String> nothing, @NotNull List<String> inventedTeams) {}

    private static volatile Rumours rumours = new Rumours(Map.of(), List.of(), List.of(), List.of(), List.of());

    public static @NotNull Rumours rumours() {
        return rumours;
    }

    private static volatile Map<String, Persona> personas = Map.of();
    private static volatile Map<String, Map<Kind, List<String>>> lines = Map.of();
    private static volatile List<Hint> hints = List.of();
    private static volatile String world = "";


    /** Blocking (file access), in onEnable and on /dorf texte. Returns a short summary for the log. */
    public static String load() {
        Map<String, Persona> loadedPersonas = new HashMap<>();
        JsonObject cast = read("cast.json");
        if (cast != null) {
            for (Map.Entry<String, JsonElement> entry : cast.entrySet()) {
                if (!entry.getValue().isJsonObject()) continue;
                JsonObject json = entry.getValue().getAsJsonObject();
                loadedPersonas.put(entry.getKey(), new Persona(string(json, "about"), string(json, "persona"), string(json, "style"),
                        strings(json.get("topics"))));
            }
        }

        Map<String, Map<Kind, List<String>>> loadedLines = new HashMap<>();
        JsonObject spoken = read("lines.json");
        if (spoken != null) {
            for (Map.Entry<String, JsonElement> entry : spoken.entrySet()) {
                if (!entry.getValue().isJsonObject()) continue;
                JsonObject json = entry.getValue().getAsJsonObject();
                Map<Kind, List<String>> byKind = new EnumMap<>(Kind.class);
                for (Kind kind : Kind.values()) {
                    List<String> texts = strings(json.get(kind.name().toLowerCase()));
                    if (!texts.isEmpty()) byKind.put(kind, texts);
                }
                loadedLines.put(entry.getKey(), byKind);
            }
        }

        List<Hint> loadedHints = new ArrayList<>();
        String loadedWorld = "";
        JsonObject knowledge = read("world.json");
        if (knowledge != null) {
            loadedWorld = string(knowledge, "facts");
            JsonElement array = knowledge.get("hints");
            if (array != null && array.isJsonArray()) {
                for (JsonElement element : array.getAsJsonArray()) {
                    if (!element.isJsonObject()) continue;
                    JsonObject json = element.getAsJsonObject();
                    String id = string(json, "id");
                    String text = string(json, "text");
                    if (!id.isEmpty() && !text.isEmpty()) loadedHints.add(new Hint(id, string(json, "topic"), text));
                }
            }
        }

        Map<String, List<String>> kinds = new HashMap<>();
        JsonObject told = read("rumors.json");
        if (told != null && told.has("kinds") && told.get("kinds").isJsonObject()) {
            for (Map.Entry<String, JsonElement> entry : told.getAsJsonObject("kinds").entrySet()) {
                List<String> sentences = strings(entry.getValue());
                if (!sentences.isEmpty()) kinds.put(entry.getKey(), sentences);
            }
        }
        rumours = told == null ? new Rumours(Map.of(), List.of(), List.of(), List.of(), List.of())
                : new Rumours(Map.copyOf(kinds), strings(told.get("gossip")), strings(told.get("broke")), strings(told.get("nothing")),
                strings(told.get("inventedTeams")));

        personas = Map.copyOf(loadedPersonas);
        lines = Map.copyOf(loadedLines);
        hints = List.copyOf(loadedHints);
        world = loadedWorld;
        return loadedPersonas.size() + " personas, " + loadedLines.size() + " line sets, " + loadedHints.size() + " hints, "
                + kinds.size() + " kinds of rumours";
    }

    public static @NotNull Persona persona(@NotNull Resident resident) {
        Persona persona = personas.get(resident.id());
        return persona != null ? persona : new Persona("", "", "", List.of());
    }

    /** The resident's lines of that kind, plain defaults if they have none. Never empty. */
    public static @NotNull List<String> lines(@NotNull Resident resident, @NotNull Kind kind) {
        Map<Kind, List<String>> own = lines.get(resident.id());
        List<String> texts = own == null ? null : own.get(kind);
        return texts != null ? texts : DEFAULT_LINES.get(kind);
    }

    public static @NotNull List<Hint> hints() {
        return hints;
    }

    /**
     * What there is on the server, as background for the AI. {teamCost} and {soloCost} in world.json stand for what
     * founding a team and going alone cost right now (the admins change both in /wirtschaft).
     */
    public static @NotNull String world() {
        return prices(world);
    }

    private static String prices(String text) {
        if (text.indexOf('{') < 0) return text;
        return text.replace("{teamCost}", Items.format(Teams.creationCost())).replace("{soloCost}", Items.format(Teams.soloCost()));
    }


    /* files */

    private static @Nullable JsonObject read(String name) {
        Path override = Paths.get("").toAbsolutePath().resolve("plugins/kpub/town/" + name);
        try {
            String content;
            if (Files.isRegularFile(override)) {
                content = Files.readString(override, StandardCharsets.UTF_8);
            } else {
                try (InputStream in = Main.getInstance().getResource("town/" + name)) {
                    if (in == null) {
                        Main.getInstance().getSLF4JLogger().warn("town texts: town/{} is missing in the jar", name);
                        return null;
                    }
                    content = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                }
            }
            JsonElement element = JsonParser.parseString(content);
            if (element.isJsonObject()) return element.getAsJsonObject();
            Main.getInstance().getSLF4JLogger().warn("town texts: {} is no JSON object", name);
        } catch (Exception e) {
            Main.getInstance().getSLF4JLogger().warn("town texts: {} could not be read: {}", name, e.toString());
        }
        return null;
    }

    private static String string(JsonObject json, String key) {
        JsonElement element = json.get(key);
        return element == null || !element.isJsonPrimitive() ? "" : element.getAsString().trim();
    }

    private static List<String> strings(@Nullable JsonElement element) {
        if (element == null || !element.isJsonArray()) return List.of();
        List<String> texts = new ArrayList<>();
        for (JsonElement entry : (JsonArray) element) {
            if (entry.isJsonPrimitive() && !entry.getAsString().isBlank()) texts.add(entry.getAsString().trim());
        }
        return List.copyOf(texts);
    }

}

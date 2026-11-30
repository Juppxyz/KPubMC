package xyz.jupp.minecraft.town;

import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.BlockDisplay;
import org.bukkit.entity.Display;
import org.bukkit.entity.Player;
import org.bukkit.entity.TextDisplay;
import org.bukkit.util.Transformation;
import org.jetbrains.annotations.NotNull;
import org.joml.AxisAngle4f;
import org.joml.Vector3f;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.utils.PermissionsUtil;
import xyz.jupp.minecraft.utils.Text;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * For the admins while they set the town up: every spot shown in the world, as a small glowing block above it with a
 * label (its name, what it is for, who stands there, which way it faces). The colour says what a spot is for. Only the admins who switched it on see the
 * marks, and it switches itself off after a while.
 * <p>
 * The marks are display entities that are never saved and only exist while someone has the mode on. Nothing runs for
 * them on its own: they are brought up to date with the pass that places the villagers (every few seconds) and when a
 * spot is set or removed, only in chunks that are loaded anyway. All of it on the main thread.
 */
public final class SpotMarks {

    private SpotMarks() {}

    private static final long LASTS_MILLIS = 30 * 60_000L;
    // above a villager's head and name, so a mark is seen whether someone stands there or not
    private static final double BLOCK_UP = 2.7;
    private static final double LABEL_UP = 3.2;
    private static final float BLOCK_SIZE = 0.35f;

    private record Mark(BlockDisplay block, TextDisplay label, String shown) {

        boolean valid() {
            return block.isValid() && label.isValid();
        }

        void remove() {
            block.remove();
            label.remove();
        }
    }

    // who sees the marks, and until when
    private static final Map<UUID, Long> VIEWERS = new HashMap<>();
    private static final Map<String, Mark> MARKS = new HashMap<>();

    public static boolean shows(@NotNull Player player) {
        Long until = VIEWERS.get(player.getUniqueId());
        return until != null && until > System.currentTimeMillis();
    }

    /** How long the marks stay on, for the texts. */
    public static int minutes() {
        return (int) (LASTS_MILLIS / 60_000);
    }

    /** Switches the marks on or off for the admin. Returns whether they see them now. */
    public static boolean toggle(@NotNull Player player) {
        boolean on = VIEWERS.remove(player.getUniqueId()) == null;
        if (on) VIEWERS.put(player.getUniqueId(), System.currentTimeMillis() + LASTS_MILLIS);
        else hide(player);
        refresh();
        return on;
    }

    /** On quit. */
    static void forget(@NotNull UUID player) {
        if (VIEWERS.remove(player) != null) refresh();
    }

    /** In onDisable: the marks go with the plugin. */
    public static void shutdown() {
        VIEWERS.clear();
        clear();
    }

    private static void clear() {
        for (Mark mark : MARKS.values()) mark.remove();
        MARKS.clear();
    }

    private static void hide(Player player) {
        for (Mark mark : MARKS.values()) {
            if (!mark.valid()) continue;
            player.hideEntity(Main.getInstance(), mark.block());
            player.hideEntity(Main.getInstance(), mark.label());
        }
    }

    /** With the pass that places the villagers, and after a spot was set or removed: the marks as things stand now. */
    static void refresh() {
        if (VIEWERS.isEmpty()) {
            if (!MARKS.isEmpty()) clear();
            return;
        }
        long now = System.currentTimeMillis();
        List<Player> viewers = new ArrayList<>();
        for (Iterator<Map.Entry<UUID, Long>> it = VIEWERS.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<UUID, Long> viewer = it.next();
            Player player = Bukkit.getPlayer(viewer.getKey());
            if (player != null && viewer.getValue() > now && PermissionsUtil.isPlayerAdmin(player)) {
                viewers.add(player);
                continue;
            }
            it.remove();
            if (player != null) {
                hide(player);
                player.sendMessage(Main.getChatPrefix() + "§7Die Plätze werden nicht mehr angezeigt. Wieder an: §f/dorf platz zeigen §7oder im Menü.");
            }
        }
        if (viewers.isEmpty()) {
            clear();
            return;
        }

        Map<String, List<String>> standing = new HashMap<>();
        for (Resident resident : Resident.ALL) {
            String spot = TownNpcs.spotOf(resident);
            if (spot != null) standing.computeIfAbsent(spot, name -> new ArrayList<>()).add(resident.name());
        }
        Set<String> there = new HashSet<>();
        for (TownNpcs.Spot spot : TownNpcs.spots()) {
            there.add(spot.name());
            Location at = spot.location();
            Mark mark = MARKS.get(spot.name());
            // only in a chunk that is loaded anyway: nothing here loads one
            if (at == null || !at.getWorld().isChunkLoaded(at.getBlockX() >> 4, at.getBlockZ() >> 4)) {
                if (mark != null) {
                    mark.remove();
                    MARKS.remove(spot.name());
                }
                continue;
            }
            List<String> who = standing.getOrDefault(spot.name(), List.of());
            String shown = spot.stored() + "|" + who;
            if (mark == null || !mark.valid() || !mark.shown().equals(shown)) {
                if (mark != null) mark.remove();
                mark = mark(spot, at, who, shown);
                MARKS.put(spot.name(), mark);
            }
            // also for whoever switched the marks on just now; showing twice does nothing
            for (Player viewer : viewers) {
                viewer.showEntity(Main.getInstance(), mark.block());
                viewer.showEntity(Main.getInstance(), mark.label());
            }
        }
        for (Iterator<Map.Entry<String, Mark>> it = MARKS.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, Mark> mark = it.next();
            if (there.contains(mark.getKey())) continue;
            mark.getValue().remove();
            it.remove();
        }
    }

    private static Mark mark(TownNpcs.Spot spot, Location at, List<String> who, String shown) {
        World world = at.getWorld();
        boolean round = spot.use().equals(TownNpcs.Spot.ROUND);
        boolean night = spot.use().equals(TownNpcs.Spot.NIGHT);
        boolean always = spot.use().equals(TownNpcs.Spot.ALWAYS);
        Resident alone = spot.eveningOwner();
        Material material = round ? Material.LIME_CONCRETE : night ? Material.BLUE_CONCRETE : always ? Material.WHITE_CONCRETE
                : alone != null ? Material.PURPLE_CONCRETE : Material.ORANGE_CONCRETE;
        Color glow = round ? Color.LIME : night ? Color.AQUA : always ? Color.WHITE : alone != null ? Color.FUCHSIA : Color.ORANGE;
        BlockDisplay block = world.spawn(new Location(world, at.getX(), at.getY() + BLOCK_UP, at.getZ(), at.getYaw(), 0), BlockDisplay.class, display -> {
            display.setPersistent(false);
            display.setVisibleByDefault(false);
            display.setBlock(material.createBlockData());
            // a small cube with its middle over the spot
            display.setTransformation(new Transformation(new Vector3f(-BLOCK_SIZE / 2, 0, -BLOCK_SIZE / 2), new AxisAngle4f(),
                    new Vector3f(BLOCK_SIZE, BLOCK_SIZE, BLOCK_SIZE), new AxisAngle4f()));
            display.setGlowing(true);
            display.setGlowColorOverride(glow);
            display.setBrightness(new Display.Brightness(15, 15));
        });
        Resident owner = Resident.byId(spot.use());
        StringBuilder text = new StringBuilder("§e").append(spot.name()).append('\n')
                .append(round ? "§aRunde" : night ? "§bAbend" : always ? "§fTag und Nacht" : alone != null ? "§dEigener Abend-Platz: " + alone.name()
                        : "§6Eigener Platz: " + (owner == null ? spot.use() : owner.name()));
        if (!who.isEmpty()) text.append('\n').append("§fSteht hier: ").append(String.join(", ", who));
        text.append('\n').append("§7Blick: ").append(facing(spot.yaw()));
        TextDisplay label = world.spawn(new Location(world, at.getX(), at.getY() + LABEL_UP, at.getZ()), TextDisplay.class, display -> {
            display.setPersistent(false);
            display.setVisibleByDefault(false);
            display.setBillboard(Display.Billboard.CENTER);
            display.text(Text.section(text.toString()));
            display.setBrightness(new Display.Brightness(15, 15));
        });
        return new Mark(block, label, shown);
    }

    private static final String[] FACINGS = {"Süden", "Südwesten", "Westen", "Nordwesten", "Norden", "Nordosten", "Osten", "Südosten"};

    // yaw 0 looks south, 90 west
    private static String facing(float yaw) {
        return FACINGS[Math.floorMod(Math.round(yaw / 45f), 8)];
    }

    /** For the menu and the command: how many spots have a mark right now. */
    public static int count() {
        return MARKS.size();
    }

    /** What an admin is told when they switch the marks on or off. */
    public static @NotNull String told(boolean on) {
        if (!on) return "§fDie Plätze werden nicht mehr angezeigt.";
        return "§fDie Plätze werden angezeigt §7(" + count() + " in geladenen Chunks): über jedem ein leuchtender Block mit Name, Zweck und wer dort steht. "
                + "§aGrün §7Runde, §bBlau §7Abend, §fWeiß §7Tag und Nacht, §6Orange §7eigener Platz, §dLila §7eigener Abend-Platz. Nur du siehst das; nach " + minutes() + " Minuten geht es von selbst aus.";
    }

}

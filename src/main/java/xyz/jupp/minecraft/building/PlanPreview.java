package xyz.jupp.minecraft.building;

import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.structure.StructureRotation;
import org.bukkit.entity.BlockDisplay;
import org.bukkit.entity.Display;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Transformation;
import org.jetbrains.annotations.NotNull;
import org.joml.AxisAngle4f;
import org.joml.Vector3f;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.utils.ActionBar;
import xyz.jupp.minecraft.utils.Text;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The building plan's preview: the template stands in the world as blocks only its player sees, the way the town's
 * spots are shown to the admins. A right click with the plan on a block puts it there: that cell is the front left
 * corner of the bottom layer, the build reaches forward and to the right, its front facing the way the player looks.
 * A right click into the air takes it down, sneaking + right click into the air mirrors it.
 * <p>
 * Shown is only what is still to do: a slightly smaller block where a piece is missing, the right block glowing orange
 * over a wrong one, red glass where a gap has to stay empty, a thin frame around the box. A placed block takes its mark
 * away. A big template shows its lowest layers first; the rest follows while the player builds. A complete copy is
 * reported to the Bauamt like a last placed block (the last step may have been taking a stray block away).
 * <p>
 * Costs: the marks are display entities, never saved, sent only to the player; nothing ticks for them but the entity
 * tracker. At most {@link #SHOWN} marks per player and {@link #TOTAL} on the server, at most
 * {@link #SPAWNS_PER_TICK} spawned in a tick by all previews together, a new place or mirror at most every
 * {@link #CHANGE_GAP_MILLIS} ms per player. A pass every few ticks runs only while a preview exists: it reads the template's
 * cells when a block in the box changed, otherwise every two seconds (water, explosions). Never loads a chunk.
 * All of it on the main thread.
 */
final class PlanPreview {

    private PlanPreview() {}

    static final int SHOWN = 600;
    static final int TOTAL = 2400;
    private static final int SPAWNS_PER_TICK = 150;
    private static final long CHANGE_GAP_MILLIS = 500;
    private static final long PERIOD_TICKS = 5;
    // passes without a block change in the box before the cells are read anyway
    private static final int QUIET_PASSES = 8;
    private static final double RANGE = 128;
    private static final long CLICK_GAP_MILLIS = 250;
    private static final float FRAME_WIDTH = 0.05f;
    private static final Color FRAME_GLOW = Color.fromRGB(0x7FD4FF);
    // the edges stand in one corner: seen from the far side of a big box too (1 = 64 blocks)
    private static final float FRAME_VIEW_RANGE = 4f;

    private static final class Preview {
        final UUID player;
        final int templateId;
        final UUID world;
        final int anchorX, anchorY, anchorZ;
        final BlockFace facing;
        boolean mirrored;
        // the box as laid out last and the turn its marks show; sizeX < 0 before the first layout
        int ox, oy, oz, sizeX = -1, sizeY, sizeZ;
        Blueprint.Variant variant;
        final Map<Long, Mark> marks = new HashMap<>();
        final List<BlockDisplay> frame = new ArrayList<>();
        boolean dirty = true, more;
        int quiet;
        String status = "";

        Preview(UUID player, int templateId, UUID world, int anchorX, int anchorY, int anchorZ, BlockFace facing) {
            this.player = player;
            this.templateId = templateId;
            this.world = world;
            this.anchorX = anchorX;
            this.anchorY = anchorY;
            this.anchorZ = anchorZ;
            this.facing = facing;
        }

        boolean contains(int x, int y, int z) {
            return sizeX > 0 && x >= ox && x < ox + sizeX && y >= oy && y < oy + sizeY && z >= oz && z < oz + sizeZ;
        }

        void clearMarks() {
            marks.values().forEach(mark -> mark.display().remove());
            marks.clear();
            frame.forEach(BlockDisplay::remove);
            frame.clear();
        }
    }

    private record Mark(BlockDisplay display, Blueprint.Fault fault) {}

    private static final Map<UUID, Preview> PREVIEWS = new HashMap<>();
    private static final Map<UUID, Long> CLICKS = new HashMap<>();
    private static final Map<UUID, Long> CHANGES = new HashMap<>();
    private static BukkitTask task;
    // marks spawned in the current tick by all previews together
    private static int spawnTick, spawnedInTick;


    /* the controls */

    /**
     * Main thread: whether this right click is the second half of the last one (a click on a block can send a click
     * into the air after it); remembers it either way.
     */
    static boolean echo(@NotNull Player player) {
        long now = System.currentTimeMillis();
        Long last = CLICKS.put(player.getUniqueId(), now);
        return last != null && now - last < CLICK_GAP_MILLIS;
    }

    static boolean has(@NotNull Player player) {
        return PREVIEWS.containsKey(player.getUniqueId());
    }

    // a preview set up or mirrored a moment ago: clicking faster only reads and redraws the box again and again
    private static boolean tooSoon(Player player) {
        long now = System.currentTimeMillis();
        Long last = CHANGES.get(player.getUniqueId());
        if (last != null && now - last < CHANGE_GAP_MILLIS) return true;
        CHANGES.put(player.getUniqueId(), now);
        return false;
    }

    /** Main thread: the preview of the template with this cell as the front left corner of its bottom layer. */
    static void place(@NotNull Player player, @NotNull Blueprint template, @NotNull Block corner) {
        if (tooSoon(player)) return;
        BlockFace facing = switch (player.getFacing()) {
            case EAST, SOUTH, WEST -> player.getFacing();
            default -> BlockFace.NORTH;
        };
        Preview old = PREVIEWS.remove(player.getUniqueId());
        if (old != null) old.clearMarks();
        Preview preview = new Preview(player.getUniqueId(), template.id(), corner.getWorld().getUID(),
                corner.getX(), corner.getY(), corner.getZ(), facing);
        PREVIEWS.put(player.getUniqueId(), preview);
        if (task == null) task = Bukkit.getScheduler().runTaskTimer(Main.getInstance(), PlanPreview::pass, PERIOD_TICKS, PERIOD_TICKS);
        if (old == null) {
            tell(player, "§fVorschau §e" + template.name() + " §fsteht. §7Der angeklickte Platz ist die Ecke vorne links unten, "
                    + "der Bau geht von dir aus nach vorn und rechts. Rechtsklick in die Luft schaltet aus, Schleichen + Rechtsklick in die Luft spiegelt.");
        } else {
            ActionBar.show(player, Text.of("§6Vorschau §e" + template.name() + " §7versetzt"));
        }
        update(preview);
    }

    /** Main thread: the player's preview, mirrored. */
    static void mirror(@NotNull Player player) {
        Preview preview = PREVIEWS.get(player.getUniqueId());
        if (preview == null || tooSoon(player)) return;
        preview.mirrored = !preview.mirrored;
        preview.dirty = true;
        ActionBar.show(player, Text.of("§6Vorschau §7gespiegelt"));
        update(preview);
    }

    /** Main thread: the player takes the preview down. */
    static void off(@NotNull Player player) {
        if (remove(player.getUniqueId())) ActionBar.show(player, Text.of("§7Vorschau aus."));
    }

    static void forget(@NotNull UUID player) {
        remove(player);
        CLICKS.remove(player);
        CHANGES.remove(player);
    }

    /** In onDisable: the marks go with the plugin. */
    static void shutdown() {
        PREVIEWS.values().forEach(Preview::clearMarks);
        PREVIEWS.clear();
        if (task != null) task.cancel();
        task = null;
    }

    /** Main thread: a block was placed or broken (by anyone); a preview whose box holds it is read again soon. */
    static void changed(@NotNull Block block) {
        if (PREVIEWS.isEmpty()) return;
        UUID world = block.getWorld().getUID();
        for (Preview preview : PREVIEWS.values()) {
            if (preview.world.equals(world) && preview.contains(block.getX(), block.getY(), block.getZ())) preview.dirty = true;
        }
    }

    private static boolean remove(UUID player) {
        Preview preview = PREVIEWS.remove(player);
        if (preview == null) return false;
        preview.clearMarks();
        return true;
    }


    /* keeping it up to date */

    private static void pass() {
        if (PREVIEWS.isEmpty()) {
            task.cancel();
            task = null;
            return;
        }
        for (Preview preview : List.copyOf(PREVIEWS.values())) {
            if (preview.dirty || preview.more || ++preview.quiet >= QUIET_PASSES) update(preview);
        }
    }

    private static void update(Preview preview) {
        if (PREVIEWS.get(preview.player) != preview) return;
        Player player = Bukkit.getPlayer(preview.player);
        Blueprint template = Bauamt.template(preview.templateId);
        if (player == null || template == null) {
            remove(preview.player);
            if (player != null) ActionBar.show(player, Text.of("§7Vorschau aus: die Vorlage gibt es nicht mehr."));
            return;
        }
        World world = player.getWorld();
        if (!world.getUID().equals(preview.world) || far(player, preview)) {
            remove(preview.player);
            ActionBar.show(player, Text.of("§7Vorschau aus: du bist zu weit weg."));
            return;
        }
        Blueprint.Variant variant = template.oriented(rotation(preview), preview.mirrored);
        layOut(preview, variant);
        // the pass comes back; a chunk at the edge may be on its way in
        if (!Blueprint.chunksLoaded(world, preview.ox, preview.oz, preview.sizeX, preview.sizeZ)) return;
        preview.dirty = false;
        preview.more = false;
        preview.quiet = 0;

        List<Blueprint.Problem> problems = Blueprint.problems(world, preview.ox, preview.oy, preview.oz, variant);
        if (problems.isEmpty()) {
            remove(preview.player);
            complete(player, world, template, variant, preview);
            return;
        }
        // what to put right first, then the missing pieces from the bottom up; the same order every pass, so a mark
        // only changes when its cell does
        problems.sort(Comparator.comparingInt((Blueprint.Problem problem) -> problem.missing() ? 1 : 0)
                .thenComparingInt(Blueprint.Problem::y).thenComparingInt(Blueprint.Problem::x).thenComparingInt(Blueprint.Problem::z));
        int limit = limit();
        Map<Long, Blueprint.Problem> wanted = new LinkedHashMap<>();
        for (Blueprint.Problem problem : problems) {
            if (wanted.size() >= limit) break;
            wanted.putIfAbsent(Block.getBlockKey(problem.x(), problem.y(), problem.z()), problem);
        }
        for (Iterator<Map.Entry<Long, Mark>> it = preview.marks.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<Long, Mark> entry = it.next();
            Blueprint.Problem problem = wanted.get(entry.getKey());
            Mark mark = entry.getValue();
            if (problem != null && problem.fault() == mark.fault() && mark.display().isValid()) continue;
            mark.display().remove();
            it.remove();
        }
        int tick = Bukkit.getCurrentTick();
        if (tick != spawnTick) {
            spawnTick = tick;
            spawnedInTick = 0;
        }
        for (Map.Entry<Long, Blueprint.Problem> entry : wanted.entrySet()) {
            if (preview.marks.containsKey(entry.getKey())) continue;
            if (spawnedInTick >= SPAWNS_PER_TICK) {
                preview.more = true;
                break;
            }
            BlockDisplay display = PlanCheck.spawn(world, entry.getValue(), true);
            // another plugin stopped the spawn: the next pass tries again, not this one over and over
            if (!display.isValid()) break;
            player.showEntity(Main.getInstance(), display);
            preview.marks.put(entry.getKey(), new Mark(display, entry.getValue().fault()));
            spawnedInTick++;
        }
        frame(preview, world, player);
        status(preview, player, template, variant, problems, wanted.size());
    }

    private static boolean far(Player player, Preview preview) {
        if (preview.sizeX < 0) return false;
        Location at = player.getLocation();
        double dx = at.getX() - (preview.ox + preview.sizeX / 2.0), dz = at.getZ() - (preview.oz + preview.sizeZ / 2.0);
        return dx * dx + dz * dz > RANGE * RANGE;
    }

    // every preview gets its share of the server's marks
    private static int limit() {
        return Math.min(SHOWN, Math.max(1, TOTAL / Math.max(1, PREVIEWS.size())));
    }

    // the template's north side faces the way the player looks; the mirror flips left and right as the player sees it
    private static StructureRotation rotation(Preview preview) {
        int turns = switch (preview.facing) {
            case EAST -> 1;
            case SOUTH -> 2;
            case WEST -> 3;
            default -> 0;
        };
        if (preview.mirrored) turns += 2;
        return StructureRotation.values()[turns % 4];
    }

    // the box from the corner: forward is where the player looked, right is a quarter turn clockwise from it
    private static void layOut(Preview preview, Blueprint.Variant variant) {
        int forwardX = preview.facing.getModX(), forwardZ = preview.facing.getModZ();
        int rightX = -forwardZ, rightZ = forwardX;
        int depth = forwardX != 0 ? variant.sizeX() : variant.sizeZ();
        int width = rightX != 0 ? variant.sizeX() : variant.sizeZ();
        int farX = preview.anchorX + (depth - 1) * forwardX + (width - 1) * rightX;
        int farZ = preview.anchorZ + (depth - 1) * forwardZ + (width - 1) * rightZ;
        int ox = Math.min(preview.anchorX, farX), oz = Math.min(preview.anchorZ, farZ);
        // the same blocks in the same box: marks stay. Any change of any template loads all of them anew, so a new
        // object alone says nothing; mirrored or really changed, the cells hold other blocks
        boolean sameBox = ox == preview.ox && oz == preview.oz && preview.oy == preview.anchorY;
        if (sameBox && (variant == preview.variant || sameBlocks(variant, preview.variant))) {
            preview.variant = variant;
            return;
        }
        // mirrored or the template changed: other blocks in the cells
        preview.clearMarks();
        preview.variant = variant;
        preview.ox = ox;
        preview.oy = preview.anchorY;
        preview.oz = oz;
        preview.sizeX = variant.sizeX();
        preview.sizeY = variant.sizeY();
        preview.sizeZ = variant.sizeZ();
        preview.status = "";
    }

    private static boolean sameBlocks(Blueprint.Variant one, Blueprint.Variant other) {
        return other != null && one.sizeX() == other.sizeX() && one.sizeY() == other.sizeY() && one.sizeZ() == other.sizeZ()
                && one.blocks().equals(other.blocks()) && one.props().equals(other.props());
    }

    // twelve thin glowing edges around the box; all of them stand in its corner cell, which is loaded
    private static void frame(Preview preview, World world, Player player) {
        boolean intact = preview.frame.size() == 12;
        for (BlockDisplay edge : preview.frame) intact &= edge.isValid();
        if (intact) return;
        preview.frame.forEach(BlockDisplay::remove);
        preview.frame.clear();
        float sx = preview.sizeX, sy = preview.sizeY, sz = preview.sizeZ, half = FRAME_WIDTH / 2;
        for (float a : new float[]{0, sy}) {
            for (float b : new float[]{0, sz}) preview.frame.add(edge(world, preview, player, new Vector3f(0, a - half, b - half), new Vector3f(sx, FRAME_WIDTH, FRAME_WIDTH)));
        }
        for (float a : new float[]{0, sx}) {
            for (float b : new float[]{0, sz}) preview.frame.add(edge(world, preview, player, new Vector3f(a - half, 0, b - half), new Vector3f(FRAME_WIDTH, sy, FRAME_WIDTH)));
        }
        for (float a : new float[]{0, sx}) {
            for (float b : new float[]{0, sy}) preview.frame.add(edge(world, preview, player, new Vector3f(a - half, b - half, 0), new Vector3f(FRAME_WIDTH, FRAME_WIDTH, sz)));
        }
    }

    private static BlockDisplay edge(World world, Preview preview, Player player, Vector3f from, Vector3f size) {
        BlockDisplay edge = world.spawn(new Location(world, preview.ox, preview.oy, preview.oz), BlockDisplay.class, display -> {
            display.setVisibleByDefault(false);
            display.setPersistent(false);
            display.setBlock(Material.WHITE_CONCRETE.createBlockData());
            display.setTransformation(new Transformation(from, new AxisAngle4f(), size, new AxisAngle4f()));
            display.setGlowing(true);
            display.setGlowColorOverride(FRAME_GLOW);
            display.setBrightness(new Display.Brightness(15, 15));
            display.setViewRange(FRAME_VIEW_RANGE);
        });
        player.showEntity(Main.getInstance(), edge);
        return edge;
    }

    // the copy is done: reported like a last placed block; a copy the Bauamt knows already only gets the bar
    private static void complete(Player player, World world, Blueprint template, Blueprint.Variant variant, Preview preview) {
        ActionBar.show(player, Text.of("§a§lAlles nach Plan gebaut. §7Vorschau aus."));
        if (!template.enabled()) {
            tell(player, "§fFür §e" + template.name() + " §fvergibt das Bauamt gerade keine Förderung.");
            return;
        }
        Bauamt.Finished finished = Bauamt.report(player, world, template, variant, preview.ox, preview.oy, preview.oz);
        if (finished.kind() == Bauamt.Finish.BLOCKED) {
            tell(player, "§fDein §e" + template.name() + " §fsteckt in einem anderen Bauwerk des Bauamts. Das zählt nicht als neue Kopie.");
        }
    }

    // on the action bar whenever the count changes: how far the copy is
    private static void status(Preview preview, Player player, Blueprint template, Blueprint.Variant variant,
                               List<Blueprint.Problem> problems, int shown) {
        int missing = 0, wrong = 0, extra = 0;
        for (Blueprint.Problem problem : problems) {
            if (problem.missing()) missing++;
            else if (problem.extra()) extra++;
            else wrong++;
        }
        int right = variant.pieces() - missing - wrong, faults = wrong + extra;
        StringBuilder text = new StringBuilder("§6Bauplan §e").append(template.name()).append("§7: §f").append(right)
                .append(" §7von §f").append(variant.pieces()).append(" §7Teilen richtig");
        if (faults > 0) text.append(" §7· §6").append(faults).append(" falsch");
        if (shown < problems.size()) text.append(" §7· untere Ebenen zuerst");
        String status = text.toString();
        if (status.equals(preview.status)) return;
        preview.status = status;
        ActionBar.show(player, Text.of(status));
    }

    private static void tell(Player player, String message) {
        player.sendMessage(Main.getChatPrefix() + message);
    }

    /** For tests and /leistung: marks of all previews together. */
    static int marks() {
        int count = 0;
        for (Preview preview : PREVIEWS.values()) count += preview.marks.size() + preview.frame.size();
        return count;
    }

}

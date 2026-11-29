package xyz.jupp.minecraft.town;

import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.bukkit.entity.Villager;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.config.ConfigManager;
import xyz.jupp.minecraft.database.Database;
import xyz.jupp.minecraft.utils.Npcs;
import xyz.jupp.minecraft.utils.Tasks;
import xyz.jupp.minecraft.utils.Text;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The villagers of the town in the world. A resident is recognized by the id in the villager's data
 * ({@code kpubmc:town_npc}), not by its name. They stand still (no AI, no gravity, no collision), cannot be hurt and
 * never despawn, like the other NPCs.
 * <p>
 * The only thing that runs for them is the glance: every {@link #LOOK_TICKS} ticks a villager turns its head to the
 * nearest player within a few blocks and back when nobody is near. That is one distance check per villager and nearby
 * player, and a rotation is only sent when it really changed. Main thread only.
 */
public final class TownNpcs {

    private TownNpcs() {}

    private static final NamespacedKey ID = new NamespacedKey(Main.getInstance(), "town_npc");
    private static final NamespacedKey HOME_YAW = new NamespacedKey(Main.getInstance(), "town_yaw");
    private static final NamespacedKey SINCE = new NamespacedKey(Main.getInstance(), "town_since");
    private static final String META = "town_npc.";

    /*
     * Which villager of a resident counts, by resident id: the time it was placed, or minus the time the resident was
     * removed. A copy standing in a chunk that was not loaded when the resident was placed anew or removed cannot be
     * reached then; it goes when its chunk loads. A resident nothing is known about (a new database for an old world)
     * is simply taken over, never deleted.
     */
    private static final Map<String, Long> CURRENT = new ConcurrentHashMap<>();

    /** Blocking, in onEnable. */
    public static void load() {
        SPOTS.clear();
        Database.query("SELECT key, value FROM market_meta WHERE key LIKE 'town\\_spot.%'", row -> {
            Spot spot = Spot.parse(row.getString(1).substring(SPOT_META.length()), row.getString(2));
            if (spot != null) SPOTS.put(spot.name(), spot);
            return null;
        });
        CURRENT.clear();
        Database.query("SELECT key, value FROM market_meta WHERE key LIKE 'town\\_npc.%'", row -> {
            try {
                CURRENT.put(row.getString(1).substring(META.length()), Long.parseLong(row.getString(2)));
            } catch (NumberFormatException ignored) {
                // not written by this class
            }
            return null;
        });
    }

    private static void remember(String id, long value) {
        CURRENT.put(id, value);
        Tasks.asyncOrNow(() -> {
            try {
                Database.update("INSERT INTO market_meta (key, value) VALUES (?, ?) ON CONFLICT (key) DO UPDATE SET value = EXCLUDED.value",
                        META + id, Long.toString(value));
            } catch (RuntimeException e) {
                Main.getInstance().getSLF4JLogger().warn("town villager {} could not be noted: {}", id, e.toString());
            }
        });
    }

    private static final int LOOK_TICKS = 5;
    private static final double LOOK_RANGE_SQUARED = 5 * 5;
    // smaller turns are not worth a packet
    private static final float MIN_TURN_DEGREES = 3f;

    /** A villager in a loaded chunk; it never moves, so its place is read once. */
    private static final class Standing {
        final Villager villager;
        final Resident resident;
        final double x, y, z;
        final float homeYaw;
        float yaw, pitch;

        Standing(Villager villager, Resident resident) {
            this.villager = villager;
            this.resident = resident;
            Location at = villager.getLocation();
            this.x = at.getX();
            this.y = at.getY() + (resident.child() ? 0.8 : 1.6);
            this.z = at.getZ();
            Float home = villager.getPersistentDataContainer().get(HOME_YAW, PersistentDataType.FLOAT);
            this.homeYaw = home != null ? home : at.getYaw();
            this.yaw = at.getYaw();
            this.pitch = at.getPitch();
        }
    }

    private static final Map<UUID, Standing> LOADED = new HashMap<>();


    /* who is who */

    /** The resident behind the entity, null for everything else. Cheap: only villagers are looked at more closely. */
    public static @Nullable Resident of(@Nullable Entity entity) {
        if (entity == null || entity.getType() != EntityType.VILLAGER) return null;
        Standing standing = LOADED.get(entity.getUniqueId());
        if (standing != null) return standing.resident;
        return Resident.byId(entity.getPersistentDataContainer().get(ID, PersistentDataType.STRING));
    }

    /** The loaded villager of the resident, null if it is not spawned or its chunk is not loaded. */
    public static @Nullable Villager find(@NotNull Resident resident) {
        for (Standing standing : LOADED.values()) {
            if (standing.resident == resident && standing.villager.isValid()) return standing.villager;
        }
        return null;
    }

    /** Whether the resident was placed and not removed since, wherever it stands (any thread). */
    public static boolean inTown(@NotNull Resident resident) {
        Long current = CURRENT.get(resident.id());
        return current != null && current >= 0;
    }

    /** The other residents standing within that many blocks of this one, if it stands in a loaded chunk (main thread). */
    public static List<Resident> near(@NotNull Resident resident, double blocks) {
        List<Resident> near = new ArrayList<>();
        Villager villager = find(resident);
        if (villager == null) return near;
        Location at = villager.getLocation();
        for (Standing standing : LOADED.values()) {
            if (standing.resident == resident || near.contains(standing.resident) || !standing.villager.isValid()) continue;
            if (standing.villager.getWorld() != at.getWorld()) continue;
            double dx = standing.x - at.getX(), dz = standing.z - at.getZ();
            if (dx * dx + dz * dz <= blocks * blocks && Math.abs(standing.villager.getLocation().getY() - at.getY()) <= blocks) near.add(standing.resident);
        }
        return near;
    }

    public static List<Resident> loaded() {
        List<Resident> residents = new ArrayList<>();
        for (Standing standing : LOADED.values()) {
            if (standing.villager.isValid() && !residents.contains(standing.resident)) residents.add(standing.resident);
        }
        return residents;
    }


    /* spawning (admins) */

    /**
     * Puts the resident where the location is, facing its way; the one from before is replaced (it moves). Null if the
     * spawn was refused (the mob limit, another plugin): then the old one stays.
     */
    public static @Nullable Villager spawn(@NotNull Location at, @NotNull Resident resident) {
        Location place = at.clone();
        place.setPitch(0);
        long since = System.currentTimeMillis();
        // set up before it enters the world: it never has a tick with AI, gravity or a push from someone standing there
        Villager villager = place.getWorld().spawn(place, Villager.class, fresh -> {
            PersistentDataContainer data = fresh.getPersistentDataContainer();
            data.set(ID, PersistentDataType.STRING, resident.id());
            data.set(HOME_YAW, PersistentDataType.FLOAT, place.getYaw());
            data.set(SINCE, PersistentDataType.LONG, since);
            dress(fresh, resident);
        });
        if (!villager.isValid()) return null;
        villager.setRotation(place.getYaw(), 0);
        removeLoaded(resident);
        remember(resident.id(), since);
        track(villager, resident);
        return villager;
    }

    // name, looks and standing still; run again when a chunk loads, so a changed name or look arrives without respawning
    private static void dress(Villager villager, Resident resident) {
        villager.customName(Text.entityName(resident.entityName()));
        // the townsfolk only show their name to whoever looks at them
        villager.setCustomNameVisible(resident.keeper());
        villager.setProfession(resident.profession());
        villager.setVillagerType(resident.type());
        // a level above 1 keeps the profession without a workstation
        villager.setVillagerLevel(2);
        if (resident.child()) {
            villager.setBaby();
            villager.setAgeLock(true);
        } else {
            villager.setAdult();
        }
        villager.setInvulnerable(true);
        villager.setAI(false);
        villager.setGravity(false);
        villager.setCollidable(false);
        villager.setCanPickupItems(false);
        Npcs.keep(villager);
    }

    /**
     * Removes the resident: the loaded villagers now (returns how many), one in a chunk that is not loaded as soon as
     * that chunk loads.
     */
    public static int remove(@NotNull Resident resident) {
        remember(resident.id(), -System.currentTimeMillis());
        return removeLoaded(resident);
    }

    /**
     * The villager died (the admins' /kill; nothing else hurts it): if it was the resident's last one, the resident is
     * gone from the town, as after {@link #remove}. Otherwise the others would go on sending players to it.
     */
    static void died(@NotNull Entity entity) {
        Standing standing = LOADED.remove(entity.getUniqueId());
        if (standing != null && find(standing.resident) == null) remember(standing.resident.id(), -System.currentTimeMillis());
    }

    private static int removeLoaded(Resident resident) {
        int removed = 0;
        for (Iterator<Standing> it = LOADED.values().iterator(); it.hasNext(); ) {
            Standing standing = it.next();
            if (standing.resident != resident) continue;
            standing.villager.remove();
            it.remove();
            removed++;
        }
        return removed;
    }


    /* wandering: the townsfolk without a shop stand somewhere else every few hours (the owner: every two to three) */

    /** A place a wandering resident can stand at, set by the admins ({@code /dorf platz}). */
    public record Spot(@NotNull String name, @NotNull String world, double x, double y, double z, float yaw) {

        static @Nullable Spot parse(String name, String stored) {
            String[] parts = stored.split(";");
            if (parts.length != 5 || name.isEmpty()) return null;
            try {
                return new Spot(name, parts[0], Double.parseDouble(parts[1]), Double.parseDouble(parts[2]), Double.parseDouble(parts[3]),
                        Float.parseFloat(parts[4]));
            } catch (NumberFormatException e) {
                return null;
            }
        }

        String stored() {
            return world + ";" + x + ";" + y + ";" + z + ";" + yaw;
        }

        /** Null while its world is not loaded. */
        @Nullable Location location() {
            World there = Bukkit.getWorld(world);
            return there == null ? null : new Location(there, x, y, z, yaw, 0);
        }
    }

    private static final String SPOT_META = "town_spot.";
    private static final Map<String, Spot> SPOTS = new ConcurrentHashMap<>();
    // how long a wanderer stays at one spot
    private static final long WANDER_MILLIS = 150 * 60_000L;
    private static final long WANDER_CHECK_TICKS = 1_200;
    // nobody walks off in the middle of a talk: while the player they spoke with a moment ago still stands this close
    private static final double TALKING_SQUARED = 8 * 8;
    // the admins' "next round now" (/dorf platz wechsel); gone with a restart, the clock decides again then
    private static volatile long wanderShift;

    /** Whether the admins set any spot, so the wanderers wander (any thread). */
    public static boolean hasSpots() {
        return !SPOTS.isEmpty();
    }

    /** The spots, by name. */
    public static List<Spot> spots() {
        List<Spot> spots = new ArrayList<>(SPOTS.values());
        spots.sort(Comparator.comparing(Spot::name));
        return spots;
    }

    /** Main thread: a spot where the admin stands, facing the same way; one of that name is replaced. */
    public static void setSpot(@NotNull String name, @NotNull Location at) {
        Spot spot = new Spot(name, at.getWorld().getName(), Math.floor(at.getX()) + 0.5, at.getY(), Math.floor(at.getZ()) + 0.5, at.getYaw());
        SPOTS.put(name, spot);
        Tasks.asyncOrNow(() -> {
            try {
                Database.update("INSERT INTO market_meta (key, value) VALUES (?, ?) ON CONFLICT (key) DO UPDATE SET value = EXCLUDED.value",
                        SPOT_META + name, spot.stored());
            } catch (RuntimeException e) {
                Main.getInstance().getSLF4JLogger().warn("town spot {} could not be stored: {}", name, e.toString());
            }
        });
    }

    /** Main thread. False if there was none of that name. */
    public static boolean removeSpot(@NotNull String name) {
        if (SPOTS.remove(name) == null) return false;
        Tasks.asyncOrNow(() -> {
            try {
                Database.update("DELETE FROM market_meta WHERE key = ?", SPOT_META + name);
            } catch (RuntimeException e) {
                Main.getInstance().getSLF4JLogger().warn("town spot {} could not be removed: {}", name, e.toString());
            }
        });
        return true;
    }

    /** Until the wanderers change their spots the next time. */
    public static long untilWanderMillis() {
        return WANDER_MILLIS - Math.floorMod(System.currentTimeMillis(), WANDER_MILLIS);
    }

    /** Main thread, admins: the next round right now, also for those a player is standing with. */
    public static void wanderNow() {
        wanderShift++;
        wander(true);
    }

    /**
     * Who stands where in this period (any thread). The spots are walked through in an order that is shuffled anew
     * once everyone could have stood at each of them, and everyone moves one spot on per period: within such a round
     * nobody stays and no two share a spot; when the order is shuffled anew, one may happen to keep its spot for
     * another period. It follows from the clock alone, a restart changes nothing. With fewer spots than wanderers
     * some have none for a period: they are out of town then ({@link #away}); who that is changes every period.
     */
    public static Map<Resident, Spot> places() {
        Map<Resident, Spot> places = new LinkedHashMap<>();
        List<Spot> spots = spots();
        if (spots.isEmpty()) return places;
        long period = Math.floorDiv(System.currentTimeMillis(), WANDER_MILLIS) + wanderShift;
        int size = spots.size();
        long round = Math.floorDiv(period, (long) size);
        // neighbouring seeds give neighbouring first numbers in java.util.Random: spread them first
        long seed = (round ^ (round >>> 33)) * 0xff51afd7ed558ccdL;
        Collections.shuffle(spots, new Random(seed ^ (seed >>> 33)));
        List<Resident> wanderers = new ArrayList<>();
        for (Resident resident : Resident.ALL) {
            if (resident.wanders() && inTown(resident)) wanderers.add(resident);
        }
        int count = wanderers.size();
        if (count <= size) {
            // a spot for everyone: each one a spot further per period
            int shift = (int) Math.floorMod(period, (long) size);
            for (int i = 0; i < count; i++) places.put(wanderers.get(i), spots.get((i + shift) % size));
        } else {
            // too few spots: the spots go round among the wanderers, so everyone has one again and again
            int first = (int) Math.floorMod(period, (long) count);
            for (int i = 0; i < size; i++) places.put(wanderers.get((i + first) % count), spots.get(i));
        }
        return places;
    }

    /**
     * A wanderer who has no spot in this period (fewer spots than wanderers): out of town until their turn comes, not
     * standing in someone else's spot. Any thread.
     */
    public static boolean away(@NotNull Resident resident) {
        return resident.wanders() && !SPOTS.isEmpty() && inTown(resident) && !places().containsKey(resident);
    }

    private static boolean at(Location one, Location other) {
        if (one.getWorld() != other.getWorld()) return false;
        double dx = one.getX() - other.getX(), dz = one.getZ() - other.getZ();
        return dx * dx + dz * dz < 0.5 && Math.abs(one.getY() - other.getY()) < 2;
    }

    // only a real talk holds a wanderer, and only for as long as an answer would still reach them: someone who merely
    // stands near would otherwise hold up the whole round (each one's next spot is the one another one leaves)
    private static boolean inTalk(Resident resident, Location at) {
        for (Player player : at.getWorld().getPlayers()) {
            if (player.getLocation().distanceSquared(at) <= TALKING_SQUARED && Talk.talkingTo(player, resident)) return true;
        }
        return false;
    }

    // once a minute: whoever does not stand where the period puts them goes there, if nothing speaks against it now
    private static void wander(boolean now) {
        if (SPOTS.isEmpty()) return;
        Map<Resident, Location> moves = new LinkedHashMap<>();
        Map<Resident, Spot> places = places();
        // who has no spot this period leaves the town (the villager goes; whoever has a spot again gets a new one there)
        for (Resident resident : Resident.ALL) {
            if (!resident.wanders() || places.containsKey(resident) || !inTown(resident)) continue;
            Villager villager = find(resident);
            if (villager == null || (!now && inTalk(resident, villager.getLocation()))) continue;
            puff(villager.getLocation());
            removeLoaded(resident);
        }
        for (Map.Entry<Resident, Spot> place : places.entrySet()) {
            Location target = place.getValue().location();
            // only into a chunk that is loaded anyway: nothing here loads one
            if (target == null || !target.getWorld().isChunkLoaded(target.getBlockX() >> 4, target.getBlockZ() >> 4)) continue;
            Villager villager = find(place.getKey());
            if (villager != null && at(villager.getLocation(), target)) continue;
            if (!now && villager != null && inTalk(place.getKey(), villager.getLocation())) continue;
            moves.put(place.getKey(), target);
        }
        // nobody steps onto a spot whose wanderer stays for now; who leaves in this same round makes room, and one
        // who has no spot this period is on the way out of town
        boolean changed = true;
        while (changed) {
            changed = false;
            for (Iterator<Map.Entry<Resident, Location>> it = moves.entrySet().iterator(); it.hasNext(); ) {
                Map.Entry<Resident, Location> move = it.next();
                for (Standing standing : LOADED.values()) {
                    if (standing.resident == move.getKey() || !places.containsKey(standing.resident) || !standing.villager.isValid()) continue;
                    if (at(standing.villager.getLocation(), move.getValue()) && !moves.containsKey(standing.resident)) {
                        it.remove();
                        changed = true;
                        break;
                    }
                }
            }
        }
        for (Map.Entry<Resident, Location> move : moves.entrySet()) moveTo(move.getKey(), move.getValue());
    }

    private static void moveTo(Resident resident, Location target) {
        Villager villager = find(resident);
        if (villager == null) {
            // stands in a chunk that is not loaded: a new one here, the old one goes when its chunk loads
            if (spawn(target, resident) != null) puff(target);
            return;
        }
        puff(villager.getLocation());
        villager.getPersistentDataContainer().set(HOME_YAW, PersistentDataType.FLOAT, target.getYaw());
        if (!villager.teleport(target)) return;
        villager.setRotation(target.getYaw(), 0);
        // its place is read once per villager: read it again
        track(villager, resident);
        puff(target);
    }

    // a little dust where one left and where one arrived
    private static void puff(Location at) {
        at.getWorld().spawnParticle(Particle.POOF, at.getX(), at.getY() + 1, at.getZ(), 8, 0.2, 0.5, 0.2, 0.01);
    }


    /* loaded villagers */

    /** In onEnable: the villagers already loaded, and the glance. */
    public static void start() {
        LOADED.clear();
        for (World world : Bukkit.getWorlds()) {
            for (Villager villager : world.getEntitiesByClass(Villager.class)) loadedEntity(villager);
        }
        Bukkit.getScheduler().runTaskTimer(Main.getInstance(), TownNpcs::glance, 40L, LOOK_TICKS);
        Bukkit.getScheduler().runTaskTimer(Main.getInstance(), () -> wander(false), WANDER_CHECK_TICKS, WANDER_CHECK_TICKS);
    }

    static void loadedEntity(@NotNull Entity entity) {
        if (entity.getType() != EntityType.VILLAGER) return;
        Resident resident = Resident.byId(entity.getPersistentDataContainer().get(ID, PersistentDataType.STRING));
        if (resident == null) return;
        Villager villager = (Villager) entity;
        long since = villager.getPersistentDataContainer().getOrDefault(SINCE, PersistentDataType.LONG, 0L);
        Long current = CURRENT.get(resident.id());
        if (current != null && since < Math.abs(current)) {
            // left behind in a chunk that was not loaded when the resident was placed anew or removed
            villager.remove();
            return;
        }
        if (current == null || since > Math.abs(current)) {
            // nothing known (a new database), or newer than what was known: this one counts
            removeLoaded(resident);
            remember(resident.id(), since);
        }
        dress(villager, resident);
        track(villager, resident);
    }

    static void unloadedEntity(@NotNull Entity entity) {
        if (entity.getType() == EntityType.VILLAGER) LOADED.remove(entity.getUniqueId());
    }

    private static void track(Villager villager, Resident resident) {
        LOADED.put(villager.getUniqueId(), new Standing(villager, resident));
    }

    private static void glance() {
        // nobody online: nobody to look at and nobody who would see it
        if (LOADED.isEmpty() || Bukkit.getOnlinePlayers().isEmpty() || !ConfigManager.getManager().isNpcLookAt()) return;
        // where the players' eyes are, read once per world and run; the villagers then only compare numbers
        Map<World, List<double[]>> eyes = new HashMap<>(2);
        for (Iterator<Standing> it = LOADED.values().iterator(); it.hasNext(); ) {
            Standing standing = it.next();
            Villager villager = standing.villager;
            if (!villager.isValid()) {
                it.remove();
                continue;
            }
            double[] nearest = null;
            double nearestSquared = LOOK_RANGE_SQUARED;
            for (double[] eye : eyes.computeIfAbsent(villager.getWorld(), TownNpcs::eyes)) {
                double dx = eye[0] - standing.x, dy = eye[1] - standing.y, dz = eye[2] - standing.z;
                double squared = dx * dx + dy * dy + dz * dz;
                if (squared < nearestSquared) {
                    nearestSquared = squared;
                    nearest = eye;
                }
            }
            float yaw = standing.homeYaw;
            float pitch = 0;
            if (nearest != null) {
                double dx = nearest[0] - standing.x, dy = nearest[1] - standing.y, dz = nearest[2] - standing.z;
                yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
                pitch = (float) -Math.toDegrees(Math.atan2(dy, Math.sqrt(dx * dx + dz * dz)));
                pitch = Math.max(-40f, Math.min(40f, pitch));
            }
            if (Math.abs(wrap(yaw - standing.yaw)) < MIN_TURN_DEGREES && Math.abs(pitch - standing.pitch) < MIN_TURN_DEGREES) continue;
            standing.yaw = yaw;
            standing.pitch = pitch;
            villager.setRotation(yaw, pitch);
        }
    }

    // the eye positions of the players a villager would look at (no spectators, nobody invisible or dead)
    private static List<double[]> eyes(World world) {
        List<Player> players = world.getPlayers();
        List<double[]> eyes = new ArrayList<>(players.size());
        for (Player player : players) {
            if (player.getGameMode() == GameMode.SPECTATOR || player.isInvisible() || player.isDead()) continue;
            Location eye = player.getEyeLocation();
            eyes.add(new double[]{eye.getX(), eye.getY(), eye.getZ()});
        }
        return eyes;
    }

    private static float wrap(float degrees) {
        degrees %= 360f;
        if (degrees >= 180f) degrees -= 360f;
        if (degrees < -180f) degrees += 360f;
        return degrees;
    }

}

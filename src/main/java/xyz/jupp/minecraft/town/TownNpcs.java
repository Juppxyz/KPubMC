package xyz.jupp.minecraft.town;

import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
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
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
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


    /* loaded villagers */

    /** In onEnable: the villagers already loaded, and the glance. */
    public static void start() {
        LOADED.clear();
        for (World world : Bukkit.getWorlds()) {
            for (Villager villager : world.getEntitiesByClass(Villager.class)) loadedEntity(villager);
        }
        Bukkit.getScheduler().runTaskTimer(Main.getInstance(), TownNpcs::glance, 40L, LOOK_TICKS);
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

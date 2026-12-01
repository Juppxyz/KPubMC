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
import xyz.jupp.minecraft.commands.SpecCommand;
import xyz.jupp.minecraft.config.ConfigManager;
import xyz.jupp.minecraft.database.Database;
import xyz.jupp.minecraft.utils.Npcs;
import xyz.jupp.minecraft.utils.Tasks;
import xyz.jupp.minecraft.utils.Text;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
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
        HOMES.clear();
        Database.query("SELECT key, value FROM market_meta WHERE key LIKE 'town\\_home.%'", row -> {
            Spot home = Spot.parse(row.getString(1).substring(HOME_META.length()), row.getString(2));
            if (home != null) HOMES.put(home.name(), home);
            return null;
        });
        CLOSING.clear();
        Database.query("SELECT key FROM market_meta WHERE key LIKE 'town\\_night.%'", row -> {
            CLOSING.add(row.getString(1).substring(NIGHT_META.length()));
            return null;
        });
        STAYING.clear();
        Database.query("SELECT key FROM market_meta WHERE key LIKE 'town\\_round.%'", row -> {
            STAYING.add(row.getString(1).substring(ROUND_META.length()));
            return null;
        });
        CHOICE.clear();
        Database.query("SELECT key, value FROM market_meta WHERE key LIKE 'town\\_only.%'", row -> {
            Set<String> names = new TreeSet<>();
            for (String name : row.getString(2).split(",")) {
                if (!name.isBlank()) names.add(name.trim());
            }
            if (!names.isEmpty()) CHOICE.put(row.getString(1).substring(ONLY_META.length()), Collections.unmodifiableSet(names));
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


    /*
     * Where everyone stands. Nobody walks (no pathfinding, nothing per tick): a villager just stands somewhere else
     * from time to time.
     *  - The townsfolk without a shop take turns at the spots of the round, a spot further every period. The admins
     *    can take one of them out of the round: that one stands where they were put.
     *  - A resident with spots of their own takes turns at those (a keeper behind the counter, then at the door).
     *  - Whoever the admins marked stands somewhere else at night (the in-game night): at one of the evening spots
     *    until morning. A keeper closes for that and only talks, and without an evening spot is out of town for the
     *    night; someone without a shop then stays where the day has them. "Only changes at night" is: out of the
     *    round, somewhere else at night.
     *  - A spot for day and night is a spot of the round, and at night a spot of the evening as well whenever nobody
     *    of the round stands there (one who is somewhere else at night leaves it empty).
     *  - The admins can give a resident a choice of spots: of the spots of the round and of the evening they then only
     *    stand at the chosen ones.
     * Who gets no spot in a pool that is too small is out of town for that time. All of it follows from the clock
     * and the admins' settings; a pass every few seconds puts whoever stands wrong where they belong.
     */

    /**
     * A place to stand at, set by the admins ({@code /dorf platz}).
     *
     * @param use what it is for: {@link #ROUND}, {@link #NIGHT}, {@link #ALWAYS}, the id of the resident whose own spot it
     *            is (by day), or {@link #eveningOf} for a resident's own spot of the evening
     */
    public record Spot(@NotNull String name, @NotNull String use, @NotNull String world, double x, double y, double z, float yaw) {

        /** The spots the townsfolk without a shop take turns at. */
        public static final String ROUND = "runde";
        /** The spots of the evening: where keepers stand after closing time, and whoever else is somewhere else at night. */
        public static final String NIGHT = "nacht";
        /** Spots for day and night: of the round, and at night of the evening as well while nobody of the round stands there. */
        public static final String ALWAYS = "tagnacht";
        // in front of a resident's id: their own spots of the evening (no ';', that parts the stored form)
        private static final String EVENING_OF = NIGHT + ":";

        /** The use of a spot of the evening that is this resident's alone: nobody else is sent there. */
        public static @NotNull String eveningOf(@NotNull Resident resident) {
            return EVENING_OF + resident.id();
        }

        /** Whose own spot of the evening a use stands for, null if it is none. */
        public static @Nullable Resident eveningOwnerOf(@NotNull String use) {
            return use.startsWith(EVENING_OF) ? Resident.byId(use.substring(EVENING_OF.length())) : null;
        }

        public @Nullable Resident eveningOwner() {
            return eveningOwnerOf(use);
        }

        /** Whether the townsfolk of the round take turns here: a spot of the round, or one for day and night. */
        public boolean ofRound() {
            return use.equals(ROUND) || use.equals(ALWAYS);
        }

        /** Whether it is one of the shared spots of the evening: a spot of the evening, or one for day and night. */
        public boolean ofEvening() {
            return use.equals(NIGHT) || use.equals(ALWAYS);
        }

        // whether the spot is one of a pool: the round and the evening take the spots for day and night as well
        boolean of(String pool) {
            return pool.equals(ROUND) ? ofRound() : pool.equals(NIGHT) ? ofEvening() : use.equals(pool);
        }

        static @Nullable Spot parse(String name, String stored) {
            String[] parts = stored.split(";");
            // the first spots had no use yet: they are spots of the round
            if (parts.length == 5) parts = (ROUND + ";" + stored).split(";");
            if (parts.length != 6 || name.isEmpty()) return null;
            try {
                return new Spot(name, parts[0], parts[1], Double.parseDouble(parts[2]), Double.parseDouble(parts[3]),
                        Double.parseDouble(parts[4]), Float.parseFloat(parts[5]));
            } catch (NumberFormatException e) {
                return null;
            }
        }

        static Spot at(String name, String use, Location at) {
            return new Spot(name, use, at.getWorld().getName(), Math.floor(at.getX()) + 0.5, at.getY(), Math.floor(at.getZ()) + 0.5, at.getYaw());
        }

        String stored() {
            return use + ";" + world + ";" + x + ";" + y + ";" + z + ";" + yaw;
        }

        /** Null while its world is not loaded. */
        @Nullable Location location() {
            World there = Bukkit.getWorld(world);
            return there == null ? null : new Location(there, x, y, z, yaw, 0);
        }
    }

    private static final String SPOT_META = "town_spot.";
    private static final String HOME_META = "town_home.";
    private static final String NIGHT_META = "town_night.";
    private static final String ROUND_META = "town_round.";
    private static final String ONLY_META = "town_only.";
    private static final Map<String, Spot> SPOTS = new ConcurrentHashMap<>();
    // where the admins put a resident (/dorf spawn): a keeper's stall, to come back to in the morning
    private static final Map<String, Spot> HOMES = new ConcurrentHashMap<>();
    // who stands somewhere else at night (a keeper closes for that)
    private static final Set<String> CLOSING = ConcurrentHashMap.newKeySet();
    // the townsfolk without a shop the admins took out of the round
    private static final Set<String> STAYING = ConcurrentHashMap.newKeySet();
    // the spots a resident is limited to, by resident id: names of spots of the round and of the evening (never empty, never changed);
    // a name that is no spot the resident can use right now (setUse) rests: it limits no pool
    private static final Map<String, Set<String>> CHOICE = new ConcurrentHashMap<>();
    // how long a wanderer stays at one spot
    private static final long WANDER_MILLIS = 150 * 60_000L;
    private static final long ARRANGE_TICKS = 100;
    // nobody walks off in the middle of a talk: while the player they spoke with a moment ago still stands this close
    private static final double TALKING_SQUARED = 8 * 8;
    // the in-game night: from dusk, when beds can be used, until the sun is back
    private static final long NIGHT_FROM = 13_000;
    private static final long NIGHT_UNTIL = 23_000;
    // the admins' "next round now" (/dorf platz wechsel); gone with a restart, the clock decides again then
    private static volatile long wanderShift;
    // what the last pass found, for any thread: who is out of town, which keepers are off duty, who stands at which spot
    private static volatile Set<String> away = Set.of();
    private static volatile Set<String> offDuty = Set.of();
    private static volatile Map<String, String> standingAt = Map.of();

    private static void store(String key, @Nullable String value) {
        Tasks.asyncOrNow(() -> {
            try {
                if (value == null) {
                    Database.update("DELETE FROM market_meta WHERE key = ?", key);
                } else {
                    Database.update("INSERT INTO market_meta (key, value) VALUES (?, ?) ON CONFLICT (key) DO UPDATE SET value = EXCLUDED.value", key, value);
                }
            } catch (RuntimeException e) {
                Main.getInstance().getSLF4JLogger().warn("town setting {} could not be stored: {}", key, e.toString());
            }
        });
    }

    /** Whether the admins set any spot of the round, so the townsfolk without a shop wander (any thread). */
    public static boolean hasSpots() {
        for (Spot spot : SPOTS.values()) {
            if (spot.ofRound()) return true;
        }
        return false;
    }

    /** The spots, by use and name. */
    public static List<Spot> spots() {
        List<Spot> spots = new ArrayList<>(SPOTS.values());
        spots.sort(Comparator.comparing(Spot::use).thenComparing(Spot::name));
        return spots;
    }

    /** Main thread: a spot where the admin stands, facing the same way; one of that name is replaced. */
    public static void setSpot(@NotNull String name, @NotNull String use, @NotNull Location at) {
        Spot spot = Spot.at(name, use, at);
        Spot before = SPOTS.put(name, spot);
        store(SPOT_META + name, spot.stored());
        // moved, it stays in the choices; used for something else now, it is another spot that happens to have the name
        if (before != null && !before.use().equals(use)) unchoose(name);
        // an own spot of the evening only counts for someone who is somewhere else at night
        Resident alone = spot.eveningOwner();
        if (alone != null) setChangesAtNight(alone, true);
        SpotMarks.refresh();
    }

    /**
     * What giving a spot another use did: the spot as it was, and who has it in their choice of spots: those it
     * counts for now, and those it rests with (it stays in their choice and counts again once it is one they can use).
     */
    public record UseChange(@NotNull Spot before, @NotNull List<Resident> counting, @NotNull List<Resident> resting) {
    }

    /**
     * Main thread, admins ({@code /dorf platz art}, the menu): the spot of that name is for something else from now
     * on, at the same place and facing the same way. Nobody's choice of spots loses it: where it is in a choice it
     * counts for what it is now (a spot of the round that is for day and night now limits a chooser's evening as well),
     * and with someone who cannot use it any more (a keeper and a spot of the round) it rests until it is a spot they
     * can use again; a choice that names no spot of a pool does not limit that pool. Null if there is no spot of that
     * name; nothing changes if it already has that use.
     */
    public static @Nullable UseChange setUse(@NotNull String name, @NotNull String use) {
        Spot before = SPOTS.get(name);
        if (before == null) return null;
        if (before.use().equals(use)) return new UseChange(before, List.of(), List.of());
        List<Resident> counting = new ArrayList<>();
        List<Resident> resting = new ArrayList<>();
        Spot spot = new Spot(name, use, before.world(), before.x(), before.y(), before.z(), before.yaw());
        for (Resident resident : Resident.ALL) {
            if (!choice(resident).contains(name)) continue;
            (choosable(resident, spot) ? counting : resting).add(resident);
        }
        SPOTS.put(name, spot);
        store(SPOT_META + name, spot.stored());
        // an own spot of the evening only counts for someone who is somewhere else at night
        Resident alone = spot.eveningOwner();
        if (alone != null) setChangesAtNight(alone, true);
        SpotMarks.refresh();
        return new UseChange(before, counting, resting);
    }

    /** Main thread. False if there was none of that name. Nobody's choice of spots keeps a spot that is gone. */
    public static boolean removeSpot(@NotNull String name) {
        if (SPOTS.remove(name) == null) return false;
        store(SPOT_META + name, null);
        unchoose(name);
        SpotMarks.refresh();
        return true;
    }

    private static void unchoose(String name) {
        for (Map.Entry<String, Set<String>> choice : List.copyOf(CHOICE.entrySet())) {
            if (!choice.getValue().contains(name)) continue;
            Set<String> left = new TreeSet<>(choice.getValue());
            left.remove(name);
            choose(choice.getKey(), left);
        }
    }

    /**
     * Whether the admins marked the resident as standing somewhere else at night: a keeper closes and stands at an
     * evening spot, someone without a shop just stands at one (any thread).
     */
    public static boolean changesAtNight(@NotNull Resident resident) {
        return CLOSING.contains(resident.id());
    }

    /** Main thread, admins. */
    public static void setChangesAtNight(@NotNull Resident resident, boolean changes) {
        if (changes ? CLOSING.add(resident.id()) : CLOSING.remove(resident.id())) store(NIGHT_META + resident.id(), changes ? "1" : null);
    }

    /** Whether the resident takes turns at the spots of the round: someone without a shop the admins did not take out of it (any thread). */
    public static boolean inRound(@NotNull Resident resident) {
        return resident.wanders() && !STAYING.contains(resident.id());
    }

    /** Main thread, admins: out of the round, the resident stands where they were put (and somewhere else at night, if that is set). */
    public static void setInRound(@NotNull Resident resident, boolean in) {
        if (!resident.wanders()) return;
        if (in ? STAYING.remove(resident.id()) : STAYING.add(resident.id())) store(ROUND_META + resident.id(), in ? null : "0");
    }

    /** Whether a name in the resident's choice rests: it names a spot they cannot use as it is now (any thread). */
    public static boolean rests(@NotNull Resident resident, @NotNull String name) {
        Spot spot = SPOTS.get(name);
        return spot != null && !choosable(resident, spot);
    }

    /** The spots the resident is limited to, by name; empty if the admins chose none, so every spot will do (any thread). */
    public static Set<String> choice(@NotNull Resident resident) {
        return CHOICE.getOrDefault(resident.id(), Set.of());
    }

    /**
     * Main thread, admins: the only spots of the round and of the evening the resident stands at from now on; none
     * means every spot again. A choice counts per kind of spot: someone with chosen spots of the round only still
     * stands at any spot of the evening. A spot for day and night counts for both.
     */
    public static void setChoice(@NotNull Resident resident, @NotNull Collection<String> names) {
        choose(resident.id(), names);
    }

    private static void choose(String id, Collection<String> names) {
        Set<String> chosen = Collections.unmodifiableSet(new TreeSet<>(names));
        if (chosen.isEmpty()) {
            if (CHOICE.remove(id) != null) store(ONLY_META + id, null);
        } else if (!chosen.equals(CHOICE.put(id, chosen))) {
            store(ONLY_META + id, String.join(",", chosen));
        }
    }

    /** The spot of that name, null if there is none (any thread). */
    public static @Nullable Spot spot(@NotNull String name) {
        return SPOTS.get(name);
    }

    /**
     * Whether a spot can be part of the resident's choice: a spot of the evening (also one for day and night) for
     * anyone, a spot of the round for the townsfolk without a shop. A resident's own spots are theirs alone anyway.
     */
    public static boolean choosable(@NotNull Resident resident, @NotNull Spot spot) {
        return spot.ofEvening() || (spot.ofRound() && resident.wanders());
    }

    /**
     * Whether the resident really stands somewhere else every few hours: in the round, with spots to go to, and not
     * limited to a single one of them (any thread).
     */
    public static boolean roams(@NotNull Resident resident) {
        if (!inRound(resident) || !hasSpots()) return false;
        int chosen = 0;
        for (String name : choice(resident)) {
            Spot spot = SPOTS.get(name);
            if (spot != null && spot.ofRound()) chosen++;
        }
        return chosen != 1;
    }

    /** A spot that lies where the admins put the resident, null if there is none (any thread). */
    public static @Nullable Spot spotAtHome(@NotNull Resident resident) {
        Spot home = HOMES.get(resident.id());
        if (home == null) return null;
        for (Spot spot : SPOTS.values()) {
            if (on(spot, home.world(), home.x(), home.y(), home.z())) return spot;
        }
        return null;
    }

    /** Another resident in town who was put at the very same place, null if there is none: only one of them can stand there (any thread). */
    public static @Nullable Resident sharesHome(@NotNull Resident resident) {
        Spot home = HOMES.get(resident.id());
        if (home == null || !standsAtHome(resident)) return null;
        for (Resident other : Resident.ALL) {
            Spot theirs = other == resident || !inTown(other) || !standsAtHome(other) ? null : HOMES.get(other.id());
            if (theirs != null && on(theirs, home.world(), home.x(), home.y(), home.z())) return other;
        }
        return null;
    }

    // whether the place the admins put the resident is where they stand by day (as in wishes()): not for someone in the
    // round while there are spots of the round, nor for a keeper with spots of their own
    private static boolean standsAtHome(Resident resident) {
        if (inRound(resident)) return !hasSpots();
        if (resident.wanders()) return true;
        for (Spot spot : SPOTS.values()) {
            if (spot.use().equals(resident.id())) return false;
        }
        return true;
    }

    // the same test as at(): two villagers there would stand in each other
    private static boolean on(Spot spot, String world, double x, double y, double z) {
        double dx = spot.x() - x, dz = spot.z() - z;
        return spot.world().equals(world) && dx * dx + dz * dz < SAME_PLACE_SQUARED && Math.abs(spot.y() - y) < 2;
    }

    // a villager is 0.6 blocks wide: two closer than that stand in each other, two further apart only side by side (the
    // two at the butcher's counter); a wider test made the second of two neighbours lose their place for good
    private static final double SAME_PLACE_SQUARED = 0.6 * 0.6;

    /** Whether the admins set any shared spot of the evening, also one for day and night (any thread). */
    public static boolean hasEveningSpots() {
        for (Spot spot : SPOTS.values()) {
            if (spot.ofEvening()) return true;
        }
        return false;
    }

    /** Whether the resident has spots of the evening of their own (any thread). */
    public static boolean hasOwnEvening(@NotNull Resident resident) {
        String use = Spot.eveningOf(resident);
        for (Spot spot : SPOTS.values()) {
            if (spot.use().equals(use)) return true;
        }
        return false;
    }

    /**
     * Main thread, admins ({@code /dorf spawn}): puts the resident here and remembers the place as theirs, the one a
     * keeper comes back to in the morning. Null if the spawn was refused.
     */
    public static @Nullable Villager place(@NotNull Location at, @NotNull Resident resident) {
        Villager villager = spawn(at, resident);
        if (villager != null) setHome(resident, at);
        return villager;
    }

    // exactly where they were put (a spot is the middle of its block, a stall can be closer to the counter than that)
    private static void setHome(Resident resident, Location at) {
        Spot home = new Spot(resident.id(), resident.id(), at.getWorld().getName(), at.getX(), at.getY(), at.getZ(), at.getYaw());
        HOMES.put(resident.id(), home);
        store(HOME_META + resident.id(), home.stored());
    }

    /** Where the admins put the resident (their stall), null if that is not known or its world is not loaded. */
    public static @Nullable Location homeOf(@NotNull Resident resident) {
        Spot home = HOMES.get(resident.id());
        return home == null ? null : home.location();
    }

    /** Until the round changes the next time. */
    public static long untilWanderMillis() {
        return WANDER_MILLIS - Math.floorMod(System.currentTimeMillis(), WANDER_MILLIS);
    }

    /** Main thread, admins: the next round right now, also for those in a talk. */
    public static void wanderNow() {
        wanderShift++;
        arrange(true);
    }

    /** Out of town right now: no spot in a pool that is too small or among the chosen ones, or a keeper at home for the night (any thread). */
    public static boolean away(@NotNull Resident resident) {
        return away.contains(resident.id());
    }

    /** A keeper after closing time: the shop is shut until morning, they only talk (any thread). */
    public static boolean offDuty(@NotNull Resident resident) {
        return offDuty.contains(resident.id());
    }

    /** The name of the spot the resident stands at, null if they stand at no spot (any thread). */
    public static @Nullable String spotOf(@NotNull Resident resident) {
        return standingAt.get(resident.id());
    }

    /** Main thread, for the admins' list: who is meant to stand at which spot right now. */
    public static Map<Resident, Spot> places() {
        Map<Resident, Spot> places = new LinkedHashMap<>();
        for (Map.Entry<Resident, Wish> wish : wishes().entrySet()) {
            if (wish.getValue().spot() != null) places.put(wish.getKey(), wish.getValue().spot());
        }
        return places;
    }

    /** Where a resident belongs right now: at a place, out of town, or simply where they are. */
    private record Wish(@Nullable Spot spot, @Nullable Location at, boolean gone, boolean off) {

        static Wish stay(boolean off) {
            return new Wish(null, null, false, off);
        }

        static Wish gone(boolean off) {
            return new Wish(null, null, true, off);
        }

        // a spot in a world that is not loaded is no place to go to
        static Wish at(Spot spot, boolean off, boolean named) {
            Location at = spot.location();
            return at == null ? stay(off) : new Wish(named ? spot : null, at, false, off);
        }
    }

    // the spots of one use in the order of this round: shuffled anew once everyone could have stood at each of them
    private static List<Spot> ring(String use, long period) {
        return ring(use, period, List.of());
    }

    /*
     * ... without the spots on which someone stands who is not part of this turn-taking (a stall, the place of someone
     * the admins took out of the round, or wherever such a one stands for lack of a place of their own): nobody could
     * step onto such a spot, and whoever waits for a spot keeps the next one waiting for theirs.
     */
    private static List<Spot> ring(String use, long period, List<Location> occupied) {
        List<Spot> spots = new ArrayList<>();
        for (Spot spot : SPOTS.values()) {
            if (!spot.of(use)) continue;
            boolean free = true;
            for (Location there : occupied) {
                if (on(spot, there.getWorld().getName(), there.getX(), there.getY(), there.getZ())) free = false;
            }
            if (free) spots.add(spot);
        }
        if (spots.size() < 2) return spots;
        spots.sort(Comparator.comparing(Spot::name));
        long round = Math.floorDiv(period, (long) spots.size());
        // neighbouring seeds give neighbouring first numbers in java.util.Random: spread them first
        long seed = (round ^ (round >>> 33)) * 0xff51afd7ed558ccdL + use.hashCode();
        Collections.shuffle(spots, new Random(seed ^ (seed >>> 33)));
        return spots;
    }

    /*
     * Who of them stands at which spot in this period. Everyone moves one spot on per period: within a round nobody
     * stays and no two share a spot; when the order is shuffled anew, one may happen to keep its spot once. With
     * fewer spots than residents the spots go round among them, and who has none is left out for that period.
     */
    private static Map<Resident, Spot> share(List<Spot> spots, List<Resident> who, long period) {
        Map<Resident, Spot> places = new LinkedHashMap<>();
        int size = spots.size();
        int count = who.size();
        if (size == 0 || count == 0) return places;
        if (count <= size) {
            int shift = (int) Math.floorMod(period, (long) size);
            for (int i = 0; i < count; i++) places.put(who.get(i), spots.get((i + shift) % size));
        } else {
            int first = (int) Math.floorMod(period, (long) count);
            for (int i = 0; i < size; i++) places.put(who.get((i + first) % count), spots.get(i));
        }
        return places;
    }

    /*
     * Who of them stands at which spot of the pool in this period, going by the admins' choice of spots. Those with a
     * choice among these spots are placed first, the smallest choice before the others; residents with the same choice
     * take turns at it the way everyone else does at what is left. All keepers go before everyone without a shop (only
     * the evening has both): a keeper without a spot is out of town for the night, the other one just stays where they
     * are, even if a keeper stands at the only spot chosen for them. Without any choice, and with keepers only or none
     * at all, this is share() and nothing else.
     */
    private static Map<Resident, Spot> assign(List<Spot> pool, List<Resident> who, long period) {
        Map<Resident, Spot> places = new LinkedHashMap<>();
        if (pool.isEmpty() || who.isEmpty()) return places;
        Map<Set<String>, List<Resident>> keepers = new LinkedHashMap<>();
        Map<Set<String>, List<Resident>> others = new LinkedHashMap<>();
        List<Resident> freeKeepers = new ArrayList<>();
        List<Resident> free = new ArrayList<>();
        for (Resident resident : who) {
            Set<String> chosen = CHOICE.get(resident.id());
            Set<String> here = new TreeSet<>();
            if (chosen != null) {
                for (Spot spot : pool) {
                    if (chosen.contains(spot.name())) here.add(spot.name());
                }
            }
            // a choice that names no spot of this pool does not limit them here
            if (here.isEmpty()) (resident.keeper() ? freeKeepers : free).add(resident);
            else (resident.keeper() ? keepers : others).computeIfAbsent(here, names -> new ArrayList<>()).add(resident);
        }
        List<List<Resident>> turns = new ArrayList<>();
        List<Set<String>> choices = new ArrayList<>();
        for (Map<Set<String>, List<Resident>> limited : List.of(keepers, others)) {
            // a stable sort: among equally small choices the one of the resident named first goes first
            List<Map.Entry<Set<String>, List<Resident>>> groups = new ArrayList<>(limited.entrySet());
            groups.sort(Comparator.comparingInt(group -> group.getKey().size()));
            for (Map.Entry<Set<String>, List<Resident>> group : groups) {
                turns.add(group.getValue());
                choices.add(group.getKey());
            }
            turns.add(limited == keepers ? freeKeepers : free);
            choices.add(Set.of());
        }
        Set<String> taken = new HashSet<>();
        for (int i = 0; i < turns.size(); i++) {
            if (turns.get(i).isEmpty()) continue;
            Set<String> chosen = choices.get(i);
            List<Spot> theirs = new ArrayList<>();
            for (Spot spot : pool) {
                if ((chosen.isEmpty() || chosen.contains(spot.name())) && !taken.contains(spot.name())) theirs.add(spot);
            }
            // chosen spots by name, not in the order of the round: with two of them that is one, then the other, every period
            if (!chosen.isEmpty()) theirs.sort(Comparator.comparing(Spot::name));
            for (Map.Entry<Resident, Spot> place : share(theirs, turns.get(i), period).entrySet()) {
                places.put(place.getKey(), place.getValue());
                taken.add(place.getValue().name());
            }
        }
        return places;
    }

    // night where the resident's stall is
    private static boolean isNight(Resident resident) {
        Spot home = HOMES.get(resident.id());
        World world = home == null ? null : Bukkit.getWorld(home.world());
        if (world == null) {
            Villager villager = find(resident);
            world = villager != null ? villager.getWorld() : Bukkit.getWorlds().getFirst();
        }
        long time = world.getTime();
        return time >= NIGHT_FROM && time < NIGHT_UNTIL;
    }

    // where everyone who was placed belongs right now (main thread)
    private static Map<Resident, Wish> wishes() {
        long period = Math.floorDiv(System.currentTimeMillis(), WANDER_MILLIS) + wanderShift;
        Map<Resident, Wish> wishes = new LinkedHashMap<>();
        List<Resident> wanderers = new ArrayList<>();
        // who has a place to come back to in the morning: only they leave for the night
        Set<Resident> settled = new HashSet<>();
        // where those stand who are not part of the round
        List<Location> fixed = new ArrayList<>();
        boolean round = hasSpots();
        for (Resident resident : Resident.ALL) {
            if (!inTown(resident)) continue;
            /*
             * Where someone stands before anything here moves them for the first time is theirs: the stall a keeper
             * comes back to in the morning, and where anyone stands again when their spots are taken away. Those
             * placed before this was remembered get it now; whoever is not loaded gets it when they are.
             */
            if (!HOMES.containsKey(resident.id())) {
                Villager villager = find(resident);
                if (villager != null) {
                    // the way they were put, not the way the head is turned to someone right now
                    Location here = villager.getLocation();
                    Float yaw = villager.getPersistentDataContainer().get(HOME_YAW, PersistentDataType.FLOAT);
                    if (yaw != null) here.setYaw(yaw);
                    setHome(resident, here);
                }
            }
            if (HOMES.containsKey(resident.id())) settled.add(resident);
            if (inRound(resident)) {
                wanderers.add(resident);
                if (round) settled.add(resident);
                continue;
            }
            // someone without a shop who is out of the round has no spots of their own: they stand where they were put
            List<Spot> own = resident.wanders() ? List.of() : ring(resident.id(), period);
            // the own spots in turn, else where the admins put them
            Wish wish;
            if (!own.isEmpty()) {
                settled.add(resident);
                wish = Wish.at(own.get((int) Math.floorMod(period, (long) own.size())), false, true);
            } else {
                wish = home(resident, false);
            }
            // two who were put at the very same place: the one named first stands there, the other stays where they are
            // (and so does not leave for the night either: there would be no place to come back to in the morning)
            if (wish.at() != null) {
                for (Location taken : fixed) {
                    if (!at(taken, wish.at())) continue;
                    wish = Wish.stay(false);
                    settled.remove(resident);
                    break;
                }
            }
            if (wish.at() != null) fixed.add(wish.at());
            wishes.put(resident, wish);
        }
        // the round goes on by day and by night for everyone in it: who is somewhere else at night leaves their spot
        // empty until morning, so nobody else of the round has to move at dusk and at dawn (a spot for day and night
        // left that way is one of the evening's tonight)
        List<Location> occupied = new ArrayList<>();
        if (round) {
            // where those stand who are not part of the round, by day and by night alike (nothing changes at dusk and dawn)
            for (Map.Entry<Resident, Wish> other : wishes.entrySet()) {
                Location stands = other.getValue().at();
                if (stands == null && !other.getValue().gone()) {
                    Villager villager = find(other.getKey());
                    if (villager != null) stands = villager.getLocation();
                }
                if (stands != null) occupied.add(stands);
            }
        }
        List<Spot> spots = ring(Spot.ROUND, period, occupied);
        Map<Resident, Spot> walking = assign(spots, wanderers, period);
        for (Resident resident : wanderers) {
            Spot spot = walking.get(resident);
            wishes.put(resident, !round ? home(resident, false) : spot == null ? Wish.gone(false) : Wish.at(spot, false, true));
        }
        List<Resident> out = new ArrayList<>();
        for (Resident resident : Resident.ALL) {
            if (wishes.containsKey(resident) && settled.contains(resident) && CLOSING.contains(resident.id()) && isNight(resident)) out.add(resident);
        }
        if (!out.isEmpty()) {
            // another order every night
            long night = Math.floorDiv(Bukkit.getWorlds().getFirst().getFullTime(), 24_000L);
            // who has spots of the evening of their own stands at one of them, each night at the next; nobody else is ever
            // sent there, so the place is theirs alone (a keeper has closed, as at any other spot of the evening)
            for (Iterator<Resident> it = out.iterator(); it.hasNext(); ) {
                Resident resident = it.next();
                List<Spot> own = ring(Spot.eveningOf(resident), night);
                if (own.isEmpty()) continue;
                Spot spot = own.get((int) Math.floorMod(night, (long) own.size()));
                // in a world that is not loaded it is no place to go to: then the evening is for them as for everyone else
                if (spot.location() == null) continue;
                wishes.put(resident, Wish.at(spot, resident.keeper(), true));
                it.remove();
            }
            // as with the round: no spot on which someone stands who does not leave tonight (also a spot for day and
            // night someone of the round stands at)
            List<Location> staying = new ArrayList<>();
            for (Map.Entry<Resident, Wish> other : wishes.entrySet()) {
                if (other.getValue().at() != null && !out.contains(other.getKey())) staying.add(other.getValue().at());
            }
            /*
             * Someone without a shop who gets no spot tonight stays where the day has them, and that may be a spot of
             * the evening as well (one for day and night): then nobody else is sent there tonight either. Each pass that
             * finds one keeps at least one more of them where they are, so this ends.
             */
            Map<Resident, Spot> evening;
            Set<Resident> kept = new HashSet<>();
            while (true) {
                evening = assign(ring(Spot.NIGHT, night, staying), out, night);
                boolean again = false;
                for (Resident resident : out) {
                    Spot spot = evening.get(resident);
                    Location day = wishes.get(resident).at();
                    if (resident.keeper() || (spot != null && spot.location() != null) || day == null || kept.contains(resident)) continue;
                    for (Spot taken : evening.values()) {
                        if (!on(taken, day.getWorld().getName(), day.getX(), day.getY(), day.getZ())) continue;
                        kept.add(resident);
                        staying.add(day);
                        again = true;
                        break;
                    }
                }
                if (!again) break;
            }
            for (Resident resident : out) {
                Spot spot = evening.get(resident);
                // a keeper has closed: at an evening spot, or at home until morning. Someone without a shop is
                // somewhere else only if there is a spot for them, else the night changes nothing for them.
                if (resident.keeper()) wishes.put(resident, spot == null ? Wish.gone(true) : Wish.at(spot, true, true));
                else if (spot != null && spot.location() != null) wishes.put(resident, Wish.at(spot, false, true));
            }
        }
        return wishes;
    }

    // back where the admins put them; who has no such place stays where they are (never "nowhere": someone who was
    // out of town would otherwise not come back when their spots are taken away)
    private static Wish home(Resident resident, boolean off) {
        Spot home = HOMES.get(resident.id());
        return home == null ? Wish.stay(off) : Wish.at(home, off, false);
    }

    private static boolean at(Location one, Location other) {
        if (one.getWorld() != other.getWorld()) return false;
        double dx = one.getX() - other.getX(), dz = one.getZ() - other.getZ();
        return dx * dx + dz * dz < SAME_PLACE_SQUARED && Math.abs(one.getY() - other.getY()) < 2;
    }

    // only a real talk or an open counter holds someone, and only for as long as an answer would still reach them:
    // someone who merely stands near would otherwise hold up the whole round (each one's next spot is one another leaves)
    private static boolean inTalk(Resident resident, Location at) {
        for (Player player : at.getWorld().getPlayers()) {
            if (player.getLocation().distanceSquared(at) > TALKING_SQUARED) continue;
            if (Talk.talkingTo(player, resident) || TownShopView.openWith(player, resident)) return true;
        }
        return false;
    }

    // a talk holds someone who should be somewhere else, but whoever changes at night not for long: the night lasts about
    // eight minutes, and after closing time every click on a keeper is a talk (with a full spawn they would never leave)
    private static final long HOLD_MAX_MILLIS = 60_000;
    // since when such a one is held where they no longer belong (main thread, at most one entry per resident)
    private static final Map<String, Long> WRONG_SINCE = new HashMap<>();

    private static boolean held(Resident resident, Villager villager) {
        if (!inTalk(resident, villager.getLocation())) return false;
        if (!CLOSING.contains(resident.id())) return true;
        long since = WRONG_SINCE.computeIfAbsent(resident.id(), id -> System.currentTimeMillis());
        return System.currentTimeMillis() - since < HOLD_MAX_MILLIS;
    }

    // every few seconds: whoever does not stand where they belong goes there, if nothing speaks against it right now
    private static void arrange(boolean now) {
        // nothing set at all: nobody has ever been moved (with a remembered place, a pass also brings back whoever was
        // out of town when the last spot or the night closing was taken away)
        if (SPOTS.isEmpty() && CLOSING.isEmpty() && HOMES.isEmpty()) {
            if (!away.isEmpty()) away = Set.of();
            if (!offDuty.isEmpty()) offDuty = Set.of();
            if (!standingAt.isEmpty()) standingAt = Map.of();
            return;
        }
        Map<Resident, Wish> wishes = wishes();
        Set<String> resting = new HashSet<>();
        for (Map.Entry<Resident, Wish> wish : wishes.entrySet()) {
            if (!wish.getValue().off()) continue;
            resting.add(wish.getKey().id());
            // closing time: the counter shuts for whoever still stands at it
            if (!offDuty.contains(wish.getKey().id())) TownShopView.closeFor(wish.getKey());
        }
        offDuty = Set.copyOf(resting);

        Map<Resident, Location> moves = new LinkedHashMap<>();
        for (Map.Entry<Resident, Wish> entry : wishes.entrySet()) {
            Resident resident = entry.getKey();
            Wish wish = entry.getValue();
            Villager villager = find(resident);
            if (wish.gone()) {
                // out of town: the villager goes; whoever has a place again gets a new one there
                if (villager != null && (now || !held(resident, villager))) {
                    puff(villager.getLocation());
                    removeLoaded(resident);
                    WRONG_SINCE.remove(resident.id());
                }
                continue;
            }
            Location target = wish.at();
            // only into a chunk that is loaded anyway: nothing here loads one
            if (target == null || !target.getWorld().isChunkLoaded(target.getBlockX() >> 4, target.getBlockZ() >> 4)) continue;
            if (villager != null && at(villager.getLocation(), target)) {
                WRONG_SINCE.remove(resident.id());
                continue;
            }
            if (!now && villager != null && held(resident, villager)) continue;
            WRONG_SINCE.remove(resident.id());
            moves.put(resident, target);
        }
        // nobody steps onto a place whose resident stays for now; who leaves in this same pass makes room
        boolean changed = true;
        while (changed) {
            changed = false;
            for (Iterator<Map.Entry<Resident, Location>> it = moves.entrySet().iterator(); it.hasNext(); ) {
                Map.Entry<Resident, Location> move = it.next();
                for (Standing standing : LOADED.values()) {
                    Wish other = wishes.get(standing.resident);
                    if (standing.resident == move.getKey() || other == null || !standing.villager.isValid()) continue;
                    // who merely stays where they are does not block; who is to leave town but is held by a talk still stands there
                    if (other.at() == null && !other.gone()) continue;
                    if (at(standing.villager.getLocation(), move.getValue()) && !moves.containsKey(standing.resident)) {
                        it.remove();
                        changed = true;
                        break;
                    }
                }
            }
        }
        for (Map.Entry<Resident, Location> move : moves.entrySet()) moveTo(move.getKey(), move.getValue());

        // what is true after this pass, for the talks and the lists
        Set<String> gone = new HashSet<>();
        Map<String, String> spots = new HashMap<>();
        for (Map.Entry<Resident, Wish> entry : wishes.entrySet()) {
            Wish wish = entry.getValue();
            Villager villager = find(entry.getKey());
            if (wish.gone() && villager == null) gone.add(entry.getKey().id());
            if (wish.spot() != null && villager != null && at(villager.getLocation(), wish.at())) spots.put(entry.getKey().id(), wish.spot().name());
        }
        away = Set.copyOf(gone);
        standingAt = Map.copyOf(spots);
    }

    private static void moveTo(Resident resident, Location target) {
        Villager villager = find(resident);
        if (villager == null) {
            // stands in a chunk that is not loaded, or was out of town: a new one here (an old one goes when its chunk loads)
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
        Bukkit.getScheduler().runTaskTimer(Main.getInstance(), () -> {
            arrange(false);
            // the admins' marks of the spots follow who stands where (does nothing while nobody has them on)
            SpotMarks.refresh();
        }, ARRANGE_TICKS, ARRANGE_TICKS);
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
            // nor an admin hidden with /spec: nobody would see what the villagers look at
            if (player.getGameMode() == GameMode.SPECTATOR || player.isInvisible() || player.isDead()
                    || SpecCommand.getSpecMode(player.getUniqueId())) continue;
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

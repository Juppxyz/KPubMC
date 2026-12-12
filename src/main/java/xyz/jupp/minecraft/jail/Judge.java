package xyz.jupp.minecraft.jail;

import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.cache.CacheHandler;
import xyz.jupp.minecraft.cache.PlayerCacheObject;
import xyz.jupp.minecraft.database.Database;
import xyz.jupp.minecraft.utils.CombatLock;
import xyz.jupp.minecraft.utils.JailHandler;
import xyz.jupp.minecraft.utils.Logger;
import xyz.jupp.minecraft.utils.Text;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The judge ("Richter"): one player the admins name (market_meta, kept over a season reset; naming another replaces
 * them). With /richter the judge takes up the office and lays it down again. While in office the judge
 * <ul>
 *   <li>deals no damage at all: whatever names the judge as its cause (a hit, an arrow, a potion, TNT, a pet, thorns),</li>
 *   <li>cannot be hurt by other players, but the world still hurts: mobs, falling, lava, fire, drowning, hunger,</li>
 *   <li>wears a separate inventory: the normal one is kept in the player's own data (PDC), which is saved in the same file
 *   as the inventory, so a crash or a restart never keeps one without the other; it comes back when the office ends,</li>
 *   <li>has a blue R in the tab list (JailHandler.refreshPlayerName) and may jail and start warrants (JudgeWarrants).</li>
 * </ul>
 * The office ends by hand, when the judge leaves the server, dies (at the respawn), is jailed or wanted, is replaced, and
 * when the plugin stops. Main thread unless noted.
 */
public final class Judge {

    private Judge() {}

    public static final String PREFIX = "§9§lR §8| ";
    /** After laying the office down by hand the judge still hurts no player for this long: no ambush out of the office. */
    public static final int GRACE_SECONDS = 10;
    private static final long SWITCH_COOLDOWN_MILLIS = 10_000L;
    private static final String KEY_UUID = "judge.uuid";
    private static final String KEY_NAME = "judge.name";

    // in office: the normal inventory, kept while the judge wears the judge's one (its presence is the office)
    private static final NamespacedKey NORMAL = new NamespacedKey(Main.getInstance(), "judge_normal");
    // out of office: the judge's inventory, kept until the next time in office
    private static final NamespacedKey ROBE = new NamespacedKey(Main.getInstance(), "judge_inventory");

    private static volatile UUID judge;
    private static volatile String judgeName;

    // online players in office (their PDC holds NORMAL): the quick check for every hit
    private static final Set<UUID> inOffice = ConcurrentHashMap.newKeySet();
    private static final Map<UUID, Integer> graceUntilTick = new HashMap<>();
    private static final Map<UUID, Long> lastSwitch = new HashMap<>();

    public enum End { BY_HAND, LEFT, DIED, LAW, REPLACED, SHUTDOWN, REJOINED }

    /* who the judge is */

    /** Blocking, in onEnable. */
    public static void load() {
        String uuid = Database.queryOne("SELECT value FROM market_meta WHERE key = ?", row -> row.getString(1), KEY_UUID);
        String name = Database.queryOne("SELECT value FROM market_meta WHERE key = ?", row -> row.getString(1), KEY_NAME);
        try {
            judge = uuid == null ? null : UUID.fromString(uuid);
        } catch (IllegalArgumentException e) {
            judge = null;
        }
        judgeName = judge == null ? null : name;
    }

    public static @Nullable UUID current() {
        return judge;
    }

    public static @Nullable String name() {
        return judgeName;
    }

    public static boolean isJudge(@NotNull Player player) {
        return player.getUniqueId().equals(judge);
    }

    public static boolean isJudge(@NotNull UUID uuid) {
        return uuid.equals(judge);
    }

    /** Blocking: the admins name a judge (null: nobody); the one before is no judge any more. */
    public static void appoint(@Nullable UUID uuid, @Nullable String name, @NotNull String by) {
        Database.inTransaction(connection -> {
            if (uuid == null) {
                Database.update(connection, "DELETE FROM market_meta WHERE key IN (?, ?)", KEY_UUID, KEY_NAME);
            } else {
                for (String[] pair : new String[][]{{KEY_UUID, uuid.toString()}, {KEY_NAME, name == null ? "?" : name}}) {
                    Database.update(connection, "INSERT INTO market_meta (key, value) VALUES (?, ?) ON CONFLICT (key) DO UPDATE SET value = EXCLUDED.value",
                            pair[0], pair[1]);
                }
            }
            return null;
        });
        judge = uuid;
        judgeName = uuid == null ? null : name;
        Logger.console("Richter: " + (uuid == null ? "keiner mehr" : name + " (" + uuid + ")") + ", von " + by);
    }

    /* the office */

    public static boolean isActive(@NotNull Player player) {
        return !inOffice.isEmpty() && inOffice.contains(player.getUniqueId());
    }

    /** Nobody online is in office: the quick way out for every hit. Any thread. */
    public static boolean nobodyInOffice() {
        return inOffice.isEmpty();
    }

    /** Somebody laid the office down by hand a moment ago (the quick check for every hit). */
    public static boolean hasGrace() {
        if (graceUntilTick.isEmpty()) return false;
        int now = Bukkit.getCurrentTick();
        graceUntilTick.values().removeIf(until -> until <= now);
        return !graceUntilTick.isEmpty();
    }

    /** Laid the office down by hand a moment ago: no damage to players yet. */
    public static boolean inGrace(@NotNull Player player) {
        if (graceUntilTick.isEmpty()) return false;
        Integer until = graceUntilTick.get(player.getUniqueId());
        if (until == null) return false;
        if (until > Bukkit.getCurrentTick()) return true;
        graceUntilTick.remove(player.getUniqueId());
        return false;
    }

    /** The R in the tab list and the chat, "" outside the office. */
    public static String prefix(@NotNull Player player) {
        return isActive(player) ? PREFIX : "";
    }

    /** Why the judge cannot take up the office right now, null if they can. */
    public static @Nullable String refusal(@NotNull Player player) {
        if (!isJudge(player)) return "§cDu bist nicht der Richter.";
        if (isActive(player)) return "§fDu bist schon im Amt.";
        if (player.isDead()) return "§cTot geht das nicht.";
        PlayerCacheObject pco = CacheHandler.getInstance().getPlayerInCache(player);
        if (pco.isJail()) return "§cIm Gefängnis geht das nicht.";
        if (pco.isWanted()) return "§cWer gesucht wird, kann nicht Richter sein. §7(Erst die Fahndung loswerden.)";
        if (CombatLock.isInCombat(player)) return "§cIm Kampf geht das nicht.";
        // the normal inventory would be put away with the egg in it
        if (xyz.jupp.minecraft.end.DragonEgg.carries(player)) return "§cMit dem §5Drachenei §cgeht das nicht. §7(Erst hinstellen.)";
        long wait = cooldownLeft(player);
        if (wait > 0) return "§fWarte noch §e" + (wait + 999) / 1000 + "s§f.";
        return null;
    }

    private static long cooldownLeft(Player player) {
        Long last = lastSwitch.get(player.getUniqueId());
        return last == null ? 0 : last + SWITCH_COOLDOWN_MILLIS - System.currentTimeMillis();
    }

    /**
     * Takes up the office: the normal inventory is kept, the judge's one comes out. Call it outside an inventory click
     * (it closes what is open, so nothing is left on the cursor). null if done, else why not.
     */
    public static @Nullable String takeUp(@NotNull Player player) {
        String refusal = refusal(player);
        if (refusal != null) return refusal;
        player.closeInventory();
        if (!putOn(player)) return "§cDas Richter-Inventar ließ sich gerade nicht tauschen. §7Bitte einem Admin melden.";
        inOffice.add(player.getUniqueId());
        graceUntilTick.remove(player.getUniqueId());
        lastSwitch.put(player.getUniqueId(), System.currentTimeMillis());
        refreshName(player);
        Logger.console("Richter " + player.getName() + " hat das Amt angetreten");
        Bukkit.broadcast(Text.section("§8» §7" + player.getName() + " hat das Richteramt angetreten."));
        return null;
    }

    /**
     * Ends the office of a player wearing the judge's inventory: the normal inventory comes back, what they carry now
     * is kept as the judge's inventory. A dead player keeps it until the respawn (a dead player's inventory is not
     * carried over). true if the office ended.
     */
    public static boolean end(@NotNull Player player, @NotNull End why) {
        if (!player.getPersistentDataContainer().has(NORMAL)) {
            inOffice.remove(player.getUniqueId());
            return false;
        }
        if (player.isDead()) return false;
        // whatever is on the cursor goes back into the inventory first (a closed view returns it)
        player.closeInventory();
        if (!takeOff(player)) {
            player.sendMessage(Main.getChatPrefix() + "§cDein Inventar ließ sich gerade nicht zurücktauschen, du bleibst im Amt. §7Bitte einem Admin melden.");
            return false;
        }
        inOffice.remove(player.getUniqueId());
        lastSwitch.put(player.getUniqueId(), System.currentTimeMillis());
        if (why == End.BY_HAND) graceUntilTick.put(player.getUniqueId(), Bukkit.getCurrentTick() + GRACE_SECONDS * 20);
        Logger.console("Richter " + player.getName() + ": Amt beendet (" + why + ")");
        if (why == End.SHUTDOWN) return true;
        // also when leaving: the quit message names the player without the R
        refreshName(player);
        if (why == End.LEFT) return true;
        // the quiet line when the R goes away in front of everyone (not after a death or a return to the server)
        if (why == End.BY_HAND || why == End.LAW || why == End.REPLACED) {
            Bukkit.broadcast(Text.section("§8» §7" + player.getName() + " hat das Richteramt abgelegt."));
        }
        String note = switch (why) {
            case BY_HAND -> "§fDu bist nicht mehr im Amt, dein Inventar ist zurück. §7Noch " + GRACE_SECONDS
                    + " Sekunden kannst du niemanden verletzen.";
            case DIED -> "§fMit deinem Tod endete dein Richteramt. §7Dein eigenes Inventar ist zurück, das Richter-Inventar lag bei dir.";
            case LAW -> "§cIm Gefängnis oder auf der Fahndung kannst du nicht Richter sein. §7Dein Inventar ist zurück.";
            case REPLACED -> "§fDu bist nicht mehr Richter. §7Dein Inventar ist zurück.";
            case REJOINED -> "§fDein Richteramt endete, als du den Server verlassen hast. §7Dein Inventar ist zurück.";
            default -> null;
        };
        if (note != null) player.sendMessage(Main.getChatPrefix() + note);
        return true;
    }

    /** True if the player still wears the judge's inventory from before (a crash, a death): the office is over then. */
    public static boolean wearsRobe(@NotNull Player player) {
        return player.getPersistentDataContainer().has(NORMAL);
    }

    /** onDisable: everyone in office gets their own inventory back before the server saves them. */
    public static void shutdown() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (wearsRobe(player) && !player.isDead()) end(player, End.SHUTDOWN);
        }
        inOffice.clear();
    }

    /** A player left: the in-memory marks go (the inventory was handled before). */
    public static void forget(@NotNull UUID uuid) {
        inOffice.remove(uuid);
        graceUntilTick.remove(uuid);
    }

    private static void refreshName(Player player) {
        JailHandler.refreshPlayerName(player, CacheHandler.getInstance().getPlayerInCache(player));
    }

    /* the two inventories; each swap happens inside one tick, the player's file is saved between ticks */

    private static boolean putOn(Player player) {
        PersistentDataContainer data = player.getPersistentDataContainer();
        if (data.has(NORMAL)) return false;
        PlayerInventory inventory = player.getInventory();
        ItemStack[] robe;
        byte[] normal;
        try {
            byte[] stored = data.get(ROBE, PersistentDataType.BYTE_ARRAY);
            robe = fit(stored == null ? new ItemStack[0] : ItemStack.deserializeItemsFromBytes(stored), inventory.getSize());
            normal = serialize(inventory.getContents());
        } catch (RuntimeException e) {
            Main.getInstance().getSLF4JLogger().error("Judge inventory of {} could not be put on", player.getName(), e);
            return false;
        }
        if (robe == null) {
            Main.getInstance().getSLF4JLogger().error("Judge inventory of {} has more items than slots", player.getName());
            return false;
        }
        // nothing below can fail half-way
        data.set(NORMAL, PersistentDataType.BYTE_ARRAY, normal);
        data.remove(ROBE);
        inventory.setContents(robe);
        player.updateInventory();
        return true;
    }

    private static boolean takeOff(Player player) {
        PersistentDataContainer data = player.getPersistentDataContainer();
        byte[] stored = data.get(NORMAL, PersistentDataType.BYTE_ARRAY);
        if (stored == null) return false;
        PlayerInventory inventory = player.getInventory();
        ItemStack[] normal;
        ItemStack[] robe = inventory.getContents();
        byte[] robeBytes;
        try {
            normal = fit(ItemStack.deserializeItemsFromBytes(stored), inventory.getSize());
            robeBytes = serialize(robe);
        } catch (RuntimeException e) {
            Main.getInstance().getSLF4JLogger().error("Normal inventory of judge {} could not be given back", player.getName(), e);
            return false;
        }
        if (normal == null) {
            Main.getInstance().getSLF4JLogger().error("Normal inventory of judge {} has more items than slots", player.getName());
            return false;
        }
        // never overwrite a kept judge's inventory (there should be none while the normal one is kept)
        byte[] old = data.get(ROBE, PersistentDataType.BYTE_ARRAY);
        if (old != null) {
            NamespacedKey spare = new NamespacedKey(Main.getInstance(), "judge_inventory_" + System.currentTimeMillis());
            data.set(spare, PersistentDataType.BYTE_ARRAY, old);
            Main.getInstance().getSLF4JLogger().warn("Judge {} had a second judge's inventory, kept as {}", player.getName(), spare);
        }
        if (isEmpty(robe)) data.remove(ROBE);
        else data.set(ROBE, PersistentDataType.BYTE_ARRAY, robeBytes);
        data.remove(NORMAL);
        inventory.setContents(normal);
        player.updateInventory();
        return true;
    }

    private static byte[] serialize(ItemStack[] items) {
        ItemStack[] copy = new ItemStack[items.length];
        for (int i = 0; i < items.length; i++) copy[i] = items[i] == null ? ItemStack.empty() : items[i];
        return ItemStack.serializeItemsAsBytes(copy);
    }

    // the stored items laid into the player's slots; null if they need more slots than there are (nothing is dropped)
    private static @Nullable ItemStack[] fit(ItemStack[] items, int size) {
        ItemStack[] contents = new ItemStack[size];
        for (int i = 0; i < items.length; i++) {
            boolean empty = items[i] == null || items[i].isEmpty();
            if (i < size) contents[i] = empty ? null : items[i];
            else if (!empty) return null;
        }
        return contents;
    }

    private static boolean isEmpty(ItemStack[] items) {
        for (ItemStack item : items) if (item != null && !item.isEmpty()) return false;
        return true;
    }
}

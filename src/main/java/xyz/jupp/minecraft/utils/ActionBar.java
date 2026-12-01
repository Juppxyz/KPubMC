package xyz.jupp.minecraft.utils;

import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.NotNull;
import xyz.jupp.minecraft.Main;

import java.lang.reflect.Method;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The action bar is shared: KPubMC's messages (combat, compass, votes, ...) and the casino's (its display at a machine
 * and in its gold mine). The area hints at the spawn and in foreign team areas stay on screen by being sent again
 * (PlayerMovementListener); they wait while anything else is on the bar, so they never draw over it.
 */
public final class ActionBar {

    private ActionBar() {}

    // the client shows an action bar for 3 s, the last of them fading
    private static final long VISIBLE_MS = 3000;
    private static final Map<UUID, Long> busyUntil = new ConcurrentHashMap<>();

    /** A message on the bar (anything but an area hint); the area hint waits until it has faded. Any thread. */
    public static void show(@NotNull Player player, @NotNull Component message) {
        player.sendActionBar(message);
        busyUntil.put(player.getUniqueId(), System.currentTimeMillis() + VISIBLE_MS);
    }

    /** Main thread: whether something other than the area hint is on the player's bar. */
    public static boolean busy(@NotNull Player player) {
        UUID uuid = player.getUniqueId();
        Long until = busyUntil.get(uuid);
        if (until != null) {
            if (until > System.currentTimeMillis()) return true;
            busyUntil.remove(uuid, until);
        }
        return casinoBusy(player);
    }

    public static void forget(@NotNull UUID uuid) {
        busyUntil.remove(uuid);
    }


    /* KPubCasino: closed source, no API for this */

    // sessions().inSession(player) while the player plays at a machine, mine().inMine(player) in its gold mine; in both
    // the casino writes the bar every few ticks. Looked up by name once per casino instance; if that fails (another
    // version) the casino counts as never busy, logged once
    private static final String CASINO = "KPubCasino";
    private static Plugin casino;
    private static Method sessions, inSession, mine, inMine;

    /** Main thread: whether the casino is showing its own bar to the player (it goes first). */
    public static boolean casinoBusy(@NotNull Player player) {
        Plugin plugin = Bukkit.getPluginManager().getPlugin(CASINO);
        if (plugin == null || !plugin.isEnabled()) return false;
        if (plugin != casino) bind(plugin);
        try {
            return asks(sessions, inSession, plugin, player) || asks(mine, inMine, plugin, player);
        } catch (ReflectiveOperationException | RuntimeException e) {
            Main.getInstance().getSLF4JLogger().warn("casino action bar check failed, area hints no longer wait for the casino", e);
            sessions = null;
            mine = null;
            return false;
        }
    }

    // the part (sessions or mine) may be missing while the casino reloads
    private static boolean asks(Method getter, Method check, Plugin plugin, Player player) throws ReflectiveOperationException {
        if (getter == null) return false;
        Object part = getter.invoke(plugin);
        return part != null && (boolean) check.invoke(part, player);
    }

    private static void bind(Plugin plugin) {
        casino = plugin;
        sessions = inSession = mine = inMine = null;
        try {
            Method sessionsGetter = plugin.getClass().getMethod("sessions");
            inSession = sessionsGetter.getReturnType().getMethod("inSession", Player.class);
            sessions = sessionsGetter;
        } catch (NoSuchMethodException e) {
            Main.getInstance().getSLF4JLogger().warn("KPubCasino has no sessions().inSession(Player), area hints may draw over its machine display");
        }
        try {
            Method mineGetter = plugin.getClass().getMethod("mine");
            inMine = mineGetter.getReturnType().getMethod("inMine", Player.class);
            mine = mineGetter;
        } catch (NoSuchMethodException e) {
            Main.getInstance().getSLF4JLogger().warn("KPubCasino has no mine().inMine(Player), area hints may draw over its gold mine display");
        }
    }

}

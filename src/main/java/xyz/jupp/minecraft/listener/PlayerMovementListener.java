package xyz.jupp.minecraft.listener;

import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.team.Relations;
import xyz.jupp.minecraft.team.TeamAreaEffects;
import xyz.jupp.minecraft.cache.CacheHandler;
import xyz.jupp.minecraft.cache.ChunkCache;
import xyz.jupp.minecraft.cache.ChunkCacheObject;
import xyz.jupp.minecraft.cache.PlayerCacheObject;
import xyz.jupp.minecraft.cache.TeamCacheObject;
import xyz.jupp.minecraft.utils.ActionBar;
import xyz.jupp.minecraft.utils.JailHandler;
import xyz.jupp.minecraft.utils.Locations;
import xyz.jupp.minecraft.utils.Text;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;


/**
 * The area hints in the action bar. The spawn (and its build zones) and a foreign team's area keep theirs on screen
 * while the player is inside, the wilderness and the player's own area show it once (it fades). A kept hint is sent
 * again before it fades, unless something else is on the bar (the casino, a combat countdown, ...: {@link ActionBar}).
 */
public class PlayerMovementListener implements Listener {

    private static final String SEPARATOR = " §8┃ ";
    private static final Component WILDERNESS = Text.of("§aWildnis");
    private static final Component UNKNOWN_TEAM = Text.of("§cDatenfehler: unbekanntes Team");
    private static final String OWN_TEAM_AREA = "Dein Team-Gebiet";

    // the spawn areas (the server's, no team) in the same form as a team's area: PvP on, no mob griefing (explosions
    // break nothing there), locked for players; a build zone is open. The opinion board has no hint of its own, it
    // counts as spawn
    private static final Component SPAWN_AREA = Text.of(area("§fSpawn", true, false, false));
    private static final Component BUILD_ZONE = Text.of(area("§fBauzone", true, false, true));

    // the client shows an action bar for 60 ticks, fading in the last 20: sent again well before
    private static final long REFRESH_TICKS = 30;

    // one rule of an area: a green tick allowed, a red cross not (the colour alone would not do for everyone)
    private static String rule(String name, boolean allowed) {
        return (allowed ? "§a✔ §7" : "§c✘ §7") + name;
    }

    // interaction: strangers may use things there
    private static String area(String name, boolean pvp, boolean mobGriefing, boolean interact) {
        return name + SEPARATOR + rule("PvP", pvp) + "  " + rule("Mobgriefing", mobGriefing) + "  " + rule("Zugriff", interact);
    }

    // a team's name in its colour
    private static String teamName(TeamCacheObject team) {
        String color = team.getTeamColor();
        return (color.startsWith("§") ? color : "§f") + team.getTeamName();
    }

    // the team whose area a player stood in after the last chunk change (absent: wilderness); main thread only
    private final Map<UUID, String> areaOf = new HashMap<>();
    // whether a player stood in a spawn area (SPAWN) or one of its build zones (BUILD) at the last block change; absent:
    // neither. Spawn areas are not chunk-aligned, so checked per block, which is a few comparisons; main thread only
    private final Map<UUID, Locations.Kind> spawnOf = new HashMap<>();
    // the hint that stays on the player's screen (spawn, a foreign team's area); absent: none; main thread only
    private final Map<UUID, Component> kept = new HashMap<>();

    public PlayerMovementListener() {
        Bukkit.getScheduler().runTaskTimer(Main.getInstance(), this::refresh, REFRESH_TICKS, REFRESH_TICKS);
    }

    @EventHandler
    public void onMove(PlayerMoveEvent e) {
        // turning the head only: nothing to do
        if (!e.hasChangedBlock()) return;

        Player player = e.getPlayer();
        Location from = e.getFrom();
        Location to = e.getTo();

        if (e.hasExplicitlyChangedBlock()) JailHandler.handlePossibleEscape(player);
        if (!sameChunk(from, to)) enteredChunk(player, to);
        spawnZone(player, to);
    }

    // a warp or another teleport into an area counts like walking in
    @EventHandler(ignoreCancelled = true, priority = EventPriority.MONITOR)
    public void onTeleport(PlayerTeleportEvent e) {
        if (!sameChunk(e.getFrom(), e.getTo())) enteredChunk(e.getPlayer(), e.getTo());
        spawnZone(e.getPlayer(), e.getTo());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        UUID uuid = e.getPlayer().getUniqueId();
        areaOf.remove(uuid);
        spawnOf.remove(uuid);
        kept.remove(uuid);
        ActionBar.forget(uuid);
    }

    // a respawn moves the player without a move or teleport event: the next area counts as entered from outside
    @EventHandler(priority = EventPriority.MONITOR)
    public void onRespawn(PlayerRespawnEvent e) {
        UUID uuid = e.getPlayer().getUniqueId();
        areaOf.remove(uuid);
        spawnOf.remove(uuid);
        kept.remove(uuid);
    }

    // a hint on entering; one that stays is sent again by refresh. The casino's own bar goes first
    private void hint(Player player, Component text, boolean stays) {
        if (stays) kept.put(player.getUniqueId(), text);
        else kept.remove(player.getUniqueId());
        if (!ActionBar.casinoBusy(player)) player.sendActionBar(text);
    }

    private void refresh() {
        for (Map.Entry<UUID, Component> entry : kept.entrySet()) {
            Player player = Bukkit.getPlayer(entry.getKey());
            if (player != null && !ActionBar.busy(player)) player.sendActionBar(entry.getValue());
        }
    }

    // entering or leaving a spawn area or a build zone in it: what holds there, like the hint of a team's area
    private void spawnZone(Player player, Location to) {
        Locations.Kind now = Locations.zoneAt(Locations.Kind.BUILD, to) != null ? Locations.Kind.BUILD
                : Locations.isLocationASpawn(to) ? Locations.Kind.SPAWN : null;
        UUID uuid = player.getUniqueId();
        Locations.Kind before = now == null ? spawnOf.remove(uuid) : spawnOf.put(uuid, now);
        if (now == before) return;
        if (now == Locations.Kind.BUILD) hint(player, BUILD_ZONE, true);
        else if (now == Locations.Kind.SPAWN) hint(player, SPAWN_AREA, true);
        // out of the spawn: into a team's area its own hint has come already (no team may claim next to the spawn)
        else if (!areaOf.containsKey(uuid)) hint(player, WILDERNESS, false);
    }

    // chunk coordinates from the block coordinates, getChunk() would look the chunk up (and could load it)
    private static boolean sameChunk(Location from, Location to) {
        return from.getWorld().equals(to.getWorld()) && from.getBlockX() >> 4 == to.getBlockX() >> 4 && from.getBlockZ() >> 4 == to.getBlockZ() >> 4;
    }

    private void enteredChunk(Player player, Location to) {
        UUID uuid = player.getUniqueId();
        ChunkCacheObject claim = ChunkCache.getInstance().getClaim(to);
        if (claim == null || claim.getTeamID() == null) {
            if (areaOf.remove(uuid) != null) hint(player, WILDERNESS, false);
            return;
        }
        String previous = areaOf.put(uuid, claim.getTeamID());
        boolean fromOutside = !claim.getTeamID().equals(previous);

        PlayerCacheObject playerCacheObject = CacheHandler.getInstance().getPlayerInCache(player);
        String playerTeamID = playerCacheObject.getTeamID();
        if (claim.getTeamID().equals(playerTeamID)) {
            // own area: only when coming from outside it
            if (fromOutside) hint(player, Text.of(playerCacheObject.getTeamColor() + OWN_TEAM_AREA), false);
            return;
        }
        TeamCacheObject area = CacheHandler.getInstance().getTeamCacheObject(claim.getTeamID());
        if (area == null) {
            hint(player, UNKNOWN_TEAM, false);
            return;
        }
        hint(player, Text.of(foreignArea(area, playerTeamID)), true);
        if (fromOutside) TeamAreaEffects.entered(player, area, playerTeamID, to);
    }

    private static String foreignArea(TeamCacheObject area, String playerTeamID) {
        if (Relations.partners(playerTeamID, area.getTeamID())) return teamName(area) + SEPARATOR + "§a✦ Partner";
        if (Relations.atWar(playerTeamID, area.getTeamID())) return teamName(area) + SEPARATOR + "§c⚔ Krieg  " + rule("PvP", true);
        return area(teamName(area), area.isZoneOptionPvP(), area.isZoneOptionMobDamage(), area.isZoneOptionInteract());
    }

}

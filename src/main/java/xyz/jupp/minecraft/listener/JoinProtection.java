package xyz.jupp.minecraft.listener;

import io.papermc.paper.event.player.PlayerClientLoadedWorldEvent;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Mob;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityTargetLivingEntityEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.scheduler.BukkitRunnable;
import org.jetbrains.annotations.NotNull;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.utils.ActionBar;
import xyz.jupp.minecraft.utils.Bots;
import xyz.jupp.minecraft.utils.Text;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Whoever joins the server is protected for SECONDS: no damage from players, mobs and explosions, and no mob picks
 * them as its target. Nobody dies in the loading screen or to someone waiting where they logged out.
 * The time runs in server ticks (a lag spike at the join takes nothing off it) and starts once more when the client
 * reports the world as loaded, so the player has all of it with the world on the screen.
 * What a player gets into alone still hurts: falling, lava, fire, drowning, hunger, the void, their own TNT. Logging
 * out in mid-air or in lava saves nobody.
 * The first hit the protected player lands on a player or a mob ends the protection, and so does touching a bed or a
 * respawn anchor (in the wrong dimension both are bombs, and nobody sets one off without being hurt by it).
 * It is no way out of a fight: leaving the server in combat is a death at once (CombatListener), whoever joins dead
 * gets nothing, and a respawn brings no protection.
 * Bots (PvpBot) get none. Main thread only.
 */
public class JoinProtection implements Listener {

    public static final int SECONDS = 5;
    private static final int TICKS = SECONDS * 20;

    // until which server tick the player is protected; fresh: the client has not reported the world as loaded yet
    private record Shield(int untilTick, boolean fresh) {}

    private static final Map<UUID, Shield> shields = new HashMap<>();

    public static boolean isProtected(@NotNull Player player) {
        Shield shield = shields.get(player.getUniqueId());
        return shield != null && shield.untilTick() > Bukkit.getCurrentTick();
    }

    // MONITOR: after the join handling (JoinQuitListener)
    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        if (Bots.isBot(player) || player.isDead()) return;
        // creative and spectator are never hurt anyway
        GameMode mode = player.getGameMode();
        if (mode != GameMode.SURVIVAL && mode != GameMode.ADVENTURE) return;
        protect(player, true);
    }

    // the join's protection once more from here on; a respawn fires this too, there is no shield then
    @EventHandler
    public void onClientLoaded(PlayerClientLoadedWorldEvent event) {
        Shield shield = shields.get(event.getPlayer().getUniqueId());
        if (shield != null && shield.fresh()) protect(event.getPlayer(), false);
    }

    private static void protect(Player player, boolean fresh) {
        Shield shield = new Shield(Bukkit.getCurrentTick() + TICKS, fresh);
        shields.put(player.getUniqueId(), shield);
        // every second: the remaining time in the action bar, the end once; a newer shield has its own countdown
        new BukkitRunnable() {
            @Override
            public void run() {
                if (shields.get(player.getUniqueId()) != shield) {
                    cancel();
                    return;
                }
                int left = shield.untilTick() - Bukkit.getCurrentTick();
                if (left > 0) {
                    ActionBar.show(player, Text.of("§a✦ Spawnschutz §8» §f" + (left + 19) / 20 + "s"));
                    return;
                }
                shields.remove(player.getUniqueId());
                ActionBar.show(player, Text.of("§7Dein Spawnschutz ist vorbei"));
                cancel();
            }
        }.runTaskTimer(Main.getInstance(), 0L, 20L);
    }

    // LOW: before the rules of a fight look at the hit (team areas, and the combat lock only counts hits that land)
    @EventHandler(ignoreCancelled = true, priority = EventPriority.LOW)
    public void onDamage(EntityDamageEvent event) {
        // nearly always: nobody joined in the last seconds
        if (shields.isEmpty()) return;
        if (!(event.getEntity() instanceof Player victim) || !isProtected(victim)) return;
        if (event instanceof EntityDamageByEntityEvent hit) {
            Player attacker = TeamAreaListener.responsiblePlayer(hit);
            // their own TNT or ender pearl
            if (attacker == victim) return;
            event.setCancelled(true);
            if (attacker != null && attacker.isOnline() && !Bots.isBot(attacker)) {
                ActionBar.show(attacker, Text.of("§a✦ " + victim.getName() + " §7hat noch Spawnschutz"));
            }
        } else if (event.getCause() == EntityDamageEvent.DamageCause.BLOCK_EXPLOSION) {
            // beds and respawn anchors: a player's weapon without an entity behind it
            event.setCancelled(true);
        }
    }

    // MONITOR: only a hit that lands ends the protection, not one a team area, a partnership or an NPC turned away
    @EventHandler(ignoreCancelled = true, priority = EventPriority.MONITOR)
    public void onAttack(EntityDamageByEntityEvent event) {
        if (shields.isEmpty()) return;
        if (!(event.getEntity() instanceof LivingEntity target) || target instanceof ArmorStand) return;
        Player attacker = TeamAreaListener.responsiblePlayer(event);
        if (attacker == null || attacker == target || !isProtected(attacker)) return;
        shields.remove(attacker.getUniqueId());
        attacker.sendMessage(Main.getChatPrefix() + "Dein §aSpawnschutz §fist vorbei, weil du angegriffen hast.");
    }

    // LOWEST: before the block does anything, so the explosion already finds the player unprotected
    @EventHandler(priority = EventPriority.LOWEST)
    public void onBombTouched(PlayerInteractEvent event) {
        if (shields.isEmpty() || event.getAction() != Action.RIGHT_CLICK_BLOCK || event.getClickedBlock() == null) return;
        Material type = event.getClickedBlock().getType();
        if (type != Material.RESPAWN_ANCHOR && !Tag.BEDS.isTagged(type)) return;
        Player player = event.getPlayer();
        if (!isProtected(player)) return;
        shields.remove(player.getUniqueId());
        player.sendMessage(Main.getChatPrefix() + "Dein §aSpawnschutz §fist vorbei, weil du ein Bett oder einen Seelenanker benutzt hast.");
    }

    @EventHandler(ignoreCancelled = true)
    public void onTarget(EntityTargetLivingEntityEvent event) {
        // mobs only: an experience orb "targets" its player too
        if (shields.isEmpty() || !(event.getEntity() instanceof Mob)) return;
        if (event.getTarget() instanceof Player player && isProtected(player)) event.setCancelled(true);
    }

    @EventHandler
    public void onDeath(PlayerDeathEvent event) {
        shields.remove(event.getEntity().getUniqueId());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        shields.remove(event.getPlayer().getUniqueId());
    }
}

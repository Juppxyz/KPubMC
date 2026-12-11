package xyz.jupp.minecraft.jail;

import com.destroystokyo.paper.event.player.PlayerPostRespawnEvent;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.AreaEffectCloud;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockIgniteEvent;
import org.bukkit.event.entity.AreaEffectCloudApplyEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.PotionSplashEvent;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectTypeCategory;
import org.bukkit.potion.PotionType;
import xyz.jupp.minecraft.listener.TeamAreaListener;
import xyz.jupp.minecraft.utils.ActionBar;
import xyz.jupp.minecraft.utils.Text;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * The rules of the judge's office (Judge): no damage dealt, none taken from players, and the office ends with the
 * player's time on the server or their life. Main thread.
 */
public class JudgeListener implements Listener {

    // LOW: before the rules of a fight look at the hit (team areas, the combat lock only counts hits that land)
    @EventHandler(ignoreCancelled = true, priority = EventPriority.LOW)
    public void onDamage(EntityDamageByEntityEvent event) {
        if (Judge.nobodyInOffice() && !Judge.hasGrace()) return;
        Player attacker = TeamAreaListener.responsiblePlayer(event);
        if (attacker != null && attacker != event.getEntity()) {
            // the judge hurts nobody: no player, no animal, no monster
            if (Judge.isActive(attacker)) {
                event.setCancelled(true);
                return;
            }
            if (event.getEntity() instanceof Player && Judge.inGrace(attacker)) {
                event.setCancelled(true);
                ActionBar.show(attacker, Text.of("§7Gerade aus dem Richteramt: noch kein Angriff"));
                return;
            }
        }
        // and no player hurts the judge (the world still does: mobs, falling, lava ...)
        if (event.getEntity() instanceof Player judge && Judge.isActive(judge) && attacker != null && attacker != judge) {
            event.setCancelled(true);
            ActionBar.show(attacker, Text.of("§9R §7" + judge.getName() + " ist als Richter im Amt und steht unter Schutz"));
        }
    }

    // harmful splash potions: none from the judge onto anyone, none from another player onto the judge
    @EventHandler(ignoreCancelled = true, priority = EventPriority.LOW)
    public void onPotionSplash(PotionSplashEvent event) {
        if (Judge.nobodyInOffice() || !harmful(event.getPotion().getEffects())) return;
        if (!(event.getPotion().getShooter() instanceof Player thrower)) return;
        boolean judgeThrew = Judge.isActive(thrower);
        for (LivingEntity target : event.getAffectedEntities()) {
            if (target == thrower) continue;
            if (judgeThrew || (target instanceof Player player && Judge.isActive(player))) event.setIntensity(target, 0);
        }
    }

    // the same for lingering clouds
    @EventHandler(ignoreCancelled = true, priority = EventPriority.LOW)
    public void onCloudApply(AreaEffectCloudApplyEvent event) {
        if (Judge.nobodyInOffice()) return;
        AreaEffectCloud cloud = event.getEntity();
        if (!(cloud.getSource() instanceof Player thrower)) return;
        List<PotionEffect> effects = new ArrayList<>(cloud.getCustomEffects());
        PotionType base = cloud.getBasePotionType();
        if (base != null) effects.addAll(base.getPotionEffects());
        if (!harmful(effects)) return;
        boolean judgeThrew = Judge.isActive(thrower);
        event.getAffectedEntities().removeIf(target -> target != thrower
                && (judgeThrew || (target instanceof Player player && Judge.isActive(player))));
    }

    private static boolean harmful(Collection<PotionEffect> effects) {
        for (PotionEffect effect : effects) {
            if (effect.getType().getCategory() == PotionEffectTypeCategory.HARMFUL) return true;
        }
        return false;
    }

    // what hurts without naming the judge as its cause: lava, fire, a bed or a respawn anchor as a bomb
    @EventHandler(ignoreCancelled = true, priority = EventPriority.LOW)
    public void onBucket(PlayerBucketEmptyEvent event) {
        if (event.getBucket() != Material.LAVA_BUCKET || !Judge.isActive(event.getPlayer())) return;
        event.setCancelled(true);
        refuse(event.getPlayer(), "Im Richteramt gießt du keine Lava aus.");
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.LOW)
    public void onIgnite(BlockIgniteEvent event) {
        if (event.getPlayer() == null || !Judge.isActive(event.getPlayer())) return;
        event.setCancelled(true);
        refuse(event.getPlayer(), "Im Richteramt legst du kein Feuer.");
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onBombTouched(PlayerInteractEvent event) {
        if (Judge.nobodyInOffice() || event.getAction() != Action.RIGHT_CLICK_BLOCK || event.getClickedBlock() == null) return;
        if (!Judge.isActive(event.getPlayer())) return;
        Block block = event.getClickedBlock();
        World.Environment where = block.getWorld().getEnvironment();
        boolean bomb = (block.getType() == Material.RESPAWN_ANCHOR && where != World.Environment.NETHER)
                || (Tag.BEDS.isTagged(block.getType()) && where != World.Environment.NORMAL);
        if (!bomb) return;
        event.setCancelled(true);
        refuse(event.getPlayer(), "Im Richteramt sprengst du nichts in die Luft.");
    }

    private static void refuse(Player player, String text) {
        ActionBar.show(player, Text.of("§9R §7" + text));
    }

    // LOW: before the quit message names the player (the R goes with the office)
    @EventHandler(priority = EventPriority.LOW)
    public void onQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        // a dead player keeps the judge's inventory until the respawn after the next join
        if (Judge.wearsRobe(player) && !player.isDead()) Judge.end(player, Judge.End.LEFT);
        Judge.forget(player.getUniqueId());
    }

    // LOWEST: before anything is delivered into the inventory at the join (Hondo's goods)
    @EventHandler(priority = EventPriority.LOWEST)
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        // still in the judge's inventory: the server stopped without the plugin's goodbye (a crash)
        if (Judge.wearsRobe(player) && !player.isDead()) Judge.end(player, Judge.End.REJOINED);
    }

    @EventHandler
    public void onRespawn(PlayerPostRespawnEvent event) {
        Player player = event.getPlayer();
        if (Judge.wearsRobe(player)) Judge.end(player, Judge.End.DIED);
    }
}

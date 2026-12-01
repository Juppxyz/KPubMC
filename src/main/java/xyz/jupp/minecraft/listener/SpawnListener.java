package xyz.jupp.minecraft.listener;

import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Entity;
import org.bukkit.entity.FallingBlock;
import org.bukkit.entity.Hanging;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.event.block.BlockIgniteEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.block.EntityBlockFormEvent;
import org.bukkit.event.entity.EntityBreakDoorEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.EntityPlaceEvent;
import org.bukkit.event.hanging.HangingBreakByEntityEvent;
import org.bukkit.event.hanging.HangingBreakEvent;
import org.bukkit.event.hanging.HangingPlaceEvent;
import org.bukkit.event.player.PlayerArmorStandManipulateEvent;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.event.player.PlayerBucketFillEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.weather.LightningStrikeEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.PotionMeta;
import org.bukkit.potion.PotionType;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.jupp.minecraft.utils.Locations;
import xyz.jupp.minecraft.utils.PermissionsUtil;

/**
 * The spawn areas belong to the server: only admins change them. A block counts by where it is, not by where the
 * player stands, so nobody builds or digs into the spawn from just outside; explosions, liquids from outside, frames
 * and armor stands are covered too, and mobs that come in from outside change nothing (endermen, doors, trampling,
 * a creeper next to an armor stand). Exception: the build zones (/ort bauzone), where players may place and break blocks
 * (the Bauamt's rails up to the spawn); buckets, fire and explosions stay off there as well. Signs: see
 * {@link OpinionBoardListener} (clicked yes, changed no, except on the opinion board).
 */
public class SpawnListener implements Listener {

    @EventHandler
    public void blockLightnings(@NotNull LightningStrikeEvent event) {
        if (Locations.isLocationASpawn(event.getLightning().getLocation())) {
            event.getLightning().remove();
        }
    }


    @EventHandler
    public void onInteractAtSpawn(@NotNull PlayerInteractEvent event) {
        Player player = event.getPlayer();
        Block block = event.getClickedBlock();
        if (block == null || block.getType() == Material.AIR) return;
        // most interactions happen outside the spawn, so the area checks come first
        boolean playerInSpawn = Locations.isLocationASpawn(player.getLocation());
        if (!playerInSpawn && !Locations.isSpawnBlock(block)) return;
        if (PermissionsUtil.isPlayerAdmin(player)) return;
        // a build zone: its blocks may be broken, used and built on (where a placed block lands is onPlace's job;
        // buckets, fire and explosions stay off)
        if (Locations.isBuildZoneBlock(block)) return;
        // the opinion board: the player's own signs, and putting up new ones
        if (OpinionBoardListener.allowsClick(event, player, block)) return;

        if (event.getAction().equals(Action.PHYSICAL)) {
            if (block.getType() == Material.STONE_PRESSURE_PLATE) return;
        }

        if (event.getAction().isRightClick()) {
            // the spawn's signs may be clicked (click commands), not changed: no dye, ink or wax; the editor is
            // refused in OpinionBoardListener
            if (block.getType() == Material.BIRCH_WALL_SIGN) {
                if (OpinionBoardListener.changesSign(event.getItem())) event.setCancelled(true);
                return;
            }
            if (block.getType() == Material.STONE_BUTTON) return;
            if (block.getType() == Material.ENDER_CHEST) return;
            if (block.getType().name().contains("DOOR") && !block.getType().name().contains("TRAPDOOR")) return;
        }

        // standing outside and only aiming at a spawn block: the block is off limits (no breaking, no using it),
        // the item in hand still works (eating, a shield, a bow)
        if (!playerInSpawn) {
            event.setUseInteractedBlock(Event.Result.DENY);
            return;
        }
        // inside too, for food and drink: a full cancel also refuses the item, so nobody could drink at the saloon's bar
        // or eat with a wall in reach. Everything else an item does to a block stays off.
        if (event.getAction() == Action.RIGHT_CLICK_BLOCK && isFoodOrDrink(event.getItem())) {
            event.setUseInteractedBlock(Event.Result.DENY);
            return;
        }
        event.setCancelled(true);
    }

    // eaten or drunk without changing a block: no water bottle (it turns dirt into mud)
    private static boolean isFoodOrDrink(@Nullable ItemStack item) {
        if (item == null) return false;
        Material type = item.getType();
        if (type == Material.POTION) {
            return item.getItemMeta() instanceof PotionMeta potion && potion.getBasePotionType() != PotionType.WATER;
        }
        return type == Material.MILK_BUCKET || type.isEdible();
    }

    // placed against a block outside the spawn, the new block may still land inside; in a build zone it may, and a
    // sign on the opinion board (OpinionBoardListener counts them)
    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGH)
    public void onPlace(BlockPlaceEvent event) {
        Block placed = event.getBlockPlaced();
        if (!Locations.isSpawnBlock(placed) || Locations.isBuildZoneBlock(placed) || PermissionsUtil.isPlayerAdmin(event.getPlayer())) return;
        if (OpinionBoardListener.isSign(placed) && Locations.isZoneBlock(Locations.Kind.BOARD, placed)) return;
        event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGH)
    public void onBucketEmpty(PlayerBucketEmptyEvent event) {
        if (Locations.isSpawnBlock(event.getBlock()) && !PermissionsUtil.isPlayerAdmin(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGH)
    public void onBucketFill(PlayerBucketFillEvent event) {
        if (Locations.isSpawnBlock(event.getBlock()) && !PermissionsUtil.isPlayerAdmin(event.getPlayer())) event.setCancelled(true);
    }

    // lava or water poured just outside does not flow in
    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGH)
    public void onFlow(BlockFromToEvent event) {
        Block to = event.getToBlock();
        if (Locations.isSpawnBlock(to) && !Locations.isSpawnBlock(event.getBlock())) event.setCancelled(true);
    }

    // fire from fireballs, lava or a lighter (only admins light anything here)
    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGH)
    public void onIgnite(BlockIgniteEvent event) {
        if (!Locations.isSpawnBlock(event.getBlock())) return;
        Player player = event.getPlayer();
        if (player == null || !PermissionsUtil.isPlayerAdmin(player)) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGH)
    public void onEntityExplode(EntityExplodeEvent event) {
        event.blockList().removeIf(Locations::isSpawnBlock);
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGH)
    public void onBlockExplode(BlockExplodeEvent event) {
        event.blockList().removeIf(Locations::isSpawnBlock);
    }


    /* mob griefing: no monster spawns inside, but they walk or teleport in from outside */

    // endermen, ravagers, a wither, silverfish, sheep on the grass, trampled farmland and turtle eggs, arrows that
    // break pots; also in the build zones. Sand and gravel still fall, and an admin's arrow does what it does.
    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGH)
    public void onEntityChangeBlock(EntityChangeBlockEvent event) {
        Entity entity = event.getEntity();
        if (entity instanceof FallingBlock || entity instanceof Player) return;
        if (!Locations.isSpawnBlock(event.getBlock())) return;
        Player behind = playerBehind(entity);
        if (behind != null && PermissionsUtil.isPlayerAdmin(behind)) return;
        event.setCancelled(true);
    }

    // zombies and vindicators on hard
    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGH)
    public void onBreakDoor(EntityBreakDoorEvent event) {
        if (Locations.isSpawnBlock(event.getBlock())) event.setCancelled(true);
    }

    // a snow golem's trail
    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGH)
    public void onEntityForm(EntityBlockFormEvent event) {
        if (!(event.getEntity() instanceof Player) && Locations.isSpawnBlock(event.getBlock())) event.setCancelled(true);
    }


    /* frames, paintings and armor stands of the spawn */

    private static boolean decoration(Entity entity) {
        return entity instanceof Hanging || entity instanceof ArmorStand;
    }

    private static boolean deny(@Nullable Player player, @NotNull Entity entity) {
        return player != null && decoration(entity) && Locations.isLocationASpawn(entity.getLocation()) && !PermissionsUtil.isPlayerAdmin(player);
    }

    private static @Nullable Player playerBehind(@Nullable Entity entity) {
        if (entity instanceof Player player) return player;
        if (entity instanceof Projectile projectile && projectile.getShooter() instanceof Player shooter) return shooter;
        return null;
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGH)
    public void onInteractEntity(PlayerInteractEntityEvent event) {
        if (deny(event.getPlayer(), event.getRightClicked())) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGH)
    public void onArmorStand(PlayerArmorStandManipulateEvent event) {
        if (deny(event.getPlayer(), event.getRightClicked())) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGH)
    public void onDamageDecoration(EntityDamageByEntityEvent event) {
        Entity victim = event.getEntity();
        if (decoration(victim) && deny(TeamAreaListener.responsiblePlayer(event), victim)) event.setCancelled(true);
    }

    // without a player behind it (a creeper, an explosion, a skeleton's arrow, lightning) a decoration of the spawn
    // takes no harm at all; a player's hit is onDamageDecoration's. /kill and the void still remove one
    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGH)
    public void onDecorationHurt(EntityDamageEvent event) {
        Entity victim = event.getEntity();
        if (!decoration(victim)) return;
        EntityDamageEvent.DamageCause cause = event.getCause();
        if (cause == EntityDamageEvent.DamageCause.KILL || cause == EntityDamageEvent.DamageCause.VOID) return;
        if (event instanceof EntityDamageByEntityEvent hit && TeamAreaListener.responsiblePlayer(hit) != null) return;
        if (Locations.isLocationASpawn(victim.getLocation())) event.setCancelled(true);
    }

    // a frame or painting broken by an explosion nobody set off (a bed in the nether, a respawn anchor)
    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGH)
    public void onHangingExplode(HangingBreakEvent event) {
        if (event instanceof HangingBreakByEntityEvent || event.getCause() != HangingBreakEvent.RemoveCause.EXPLOSION) return;
        if (Locations.isLocationASpawn(event.getEntity().getLocation())) event.setCancelled(true);
    }

    // frames, paintings and armor stands placed into the spawn from outside
    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGH)
    public void onHangingPlace(HangingPlaceEvent event) {
        if (deny(event.getPlayer(), event.getEntity())) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGH)
    public void onEntityPlace(EntityPlaceEvent event) {
        if (deny(event.getPlayer(), event.getEntity())) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGH)
    public void onHangingBreak(HangingBreakByEntityEvent event) {
        Entity remover = event.getRemover();
        // explosions and mobs: only the decoration of the spawn
        if (remover == null || playerBehind(remover) == null) {
            if (Locations.isLocationASpawn(event.getEntity().getLocation())) event.setCancelled(true);
            return;
        }
        if (deny(playerBehind(remover), event.getEntity())) event.setCancelled(true);
    }

}

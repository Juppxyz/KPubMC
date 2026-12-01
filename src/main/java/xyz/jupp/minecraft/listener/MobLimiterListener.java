package xyz.jupp.minecraft.listener;

import com.destroystokyo.paper.event.entity.PhantomPreSpawnEvent;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.entity.EnderDragon;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Mob;
import org.bukkit.entity.Player;
import org.bukkit.entity.WitherSkeleton;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.event.entity.EntityBreakDoorEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.hanging.HangingBreakByEntityEvent;
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.EquipmentSlot;
import org.jetbrains.annotations.Nullable;
import xyz.jupp.minecraft.cache.TeamCacheObject;
import xyz.jupp.minecraft.team.Teams;
import xyz.jupp.minecraft.town.TownNpcs;
import xyz.jupp.minecraft.utils.ClaimedAreaHelper;
import xyz.jupp.minecraft.utils.Locations;

import java.util.EnumSet;
import java.util.Set;


public class MobLimiterListener implements Listener {

    private static final Set<EntityType> ALLOWED_ENTITIES = EnumSet.of(EntityType.VILLAGER, EntityType.CHICKEN, EntityType.IRON_GOLEM, EntityType.ARMOR_STAND, EntityType.WANDERING_TRADER, EntityType.VINDICATOR, EntityType.CAMEL, EntityType.HORSE);

    private static final int NEARBY_ENTITY_RADIUS_XZ = 8;
    private static final int NEARBY_ENTITY_RADIUS_Y = 2;
    private static final int NEARBY_ENTITY_LIMIT = 105;

    private static boolean isProtected(@Nullable TeamCacheObject claimingTeam) {
        return claimingTeam != null && claimingTeam.getLevel() >= 2 && !claimingTeam.isZoneOptionMobDamage();
    }

    // block coordinates only, no Location per block (explosions check every block)
    private static boolean isProtected(Block block) {
        return isProtected(ClaimedAreaHelper.getClaimingTeam(block));
    }

    private static boolean isProtected(Location location) {
        return isProtected(ClaimedAreaHelper.getClaimingTeam(location));
    }

    private static boolean isPhantomFree(@Nullable Location location) {
        TeamCacheObject claimingTeam = location == null ? null : ClaimedAreaHelper.getClaimingTeam(location);
        return claimingTeam != null && claimingTeam.getLevel() >= Teams.PHANTOM_LEVEL;
    }

    // from PHANTOM_LEVEL on no phantoms in a team's area: neither above it nor for a sleepless player standing in it
    @EventHandler(ignoreCancelled = true)
    public void onPhantomPreSpawn(PhantomPreSpawnEvent event) {
        Entity sleepless = event.getSpawningEntity();
        if (isPhantomFree(event.getSpawnLocation()) || (sleepless != null && isPhantomFree(sleepless.getLocation()))) {
            event.setCancelled(true);
        }
    }

    // cancelled, not removed: the entity never enters the world (no add and remove, no entity scan for nothing)
    @EventHandler(ignoreCancelled = true)
    public void onSpawnCreature(CreatureSpawnEvent event) {
        Entity entity = event.getEntity();
        // the invisible end of an admin's fence lead (FenceLeashListener), marked before it spawns
        if (FenceLeashListener.isAnchor(entity)) return;
        // a villager of the town, marked before it spawns: a crowd of players at the spawn must not keep them away
        if (TownNpcs.of(entity) != null) return;
        EntityType entityType = event.getEntityType();
        Location location = entity.getLocation();

        if (Locations.isLocationASpawn(location) && !ALLOWED_ENTITIES.contains(entityType)) {
            event.setCancelled(true);
            return;
        }

        int nearbyEntities = entity.getNearbyEntities(NEARBY_ENTITY_RADIUS_XZ, NEARBY_ENTITY_RADIUS_Y, NEARBY_ENTITY_RADIUS_XZ).size();
        if (nearbyEntities > NEARBY_ENTITY_LIMIT) {
            event.setCancelled(true);
        }
    }


    // Until 09/2026 every new wither skeleton was made persistent and removed by a 30 s task (a workaround for a farm).
    // A task lost to a chunk unload or restart left the skeleton in the fortress forever; those go when their chunk loads.
    @EventHandler
    public void onEntitiesLoad(EntitiesLoadEvent event) {
        for (Entity entity : event.getEntities()) {
            if (entity instanceof WitherSkeleton skeleton && !skeleton.getRemoveWhenFarAway() && skeleton.customName() == null
                    && !hasPickedUpGear(skeleton)) {
                skeleton.remove();
            }
        }
    }

    private static final EquipmentSlot[] GEAR_SLOTS = {EquipmentSlot.HAND, EquipmentSlot.OFF_HAND,
            EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET};

    // a picked-up item has a guaranteed drop (2.0) and makes the skeleton persistent; the workaround never touched drop chances
    private static boolean hasPickedUpGear(WitherSkeleton skeleton) {
        EntityEquipment equipment = skeleton.getEquipment();
        for (EquipmentSlot slot : GEAR_SLOTS) {
            if (equipment.getDropChance(slot) > 1f && !equipment.getItem(slot).isEmpty()) return true;
        }
        return false;
    }


    @EventHandler(ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent e) {
        e.blockList().removeIf(block -> isProtected(block));
        if (isProtected(e.getLocation())) {
            e.setYield(0f);
        }
    }


    @EventHandler(ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent e) {
        e.blockList().removeIf(block -> isProtected(block));
        if (isProtected(e.getBlock())) {
            e.setYield(0f);
        }
    }


    @EventHandler(ignoreCancelled = true)
    public void onEntityChangeBlock(EntityChangeBlockEvent e) {
        Entity ent = e.getEntity();
        boolean isMobOrDragon = (ent instanceof Mob) || (ent instanceof EnderDragon);
        if (isMobOrDragon && isProtected(e.getBlock())) {
            e.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onEntityBreakDoor(EntityBreakDoorEvent e) {
        if (isProtected(e.getBlock())) {
            e.setCancelled(true);
        }
    }


    @EventHandler(ignoreCancelled = true)
    public void onHangingBreak(HangingBreakByEntityEvent e) {
        Entity remover = e.getRemover();
        if (!(remover instanceof Player) && isProtected(e.getEntity().getLocation())) {
            e.setCancelled(true);
        }
    }

}

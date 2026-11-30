package xyz.jupp.minecraft.town;

import io.papermc.paper.event.player.PrePlayerAttackEntityEvent;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntityPotionEffectEvent;
import org.bukkit.event.entity.EntityTransformEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.event.world.EntitiesUnloadEvent;
import org.bukkit.inventory.EquipmentSlot;
import xyz.jupp.minecraft.inventory.Loading;
import xyz.jupp.minecraft.utils.JailHandler;

/**
 * The town's villagers in the game: a right click opens the shop (sneaking, or a villager without a shop: a chat),
 * nothing hurts or changes them, and their menus take no items.
 */
public final class TownListener implements Listener {

    // runs for cancelled clicks too: the spawn protection cancels clicks on entities
    @EventHandler
    public void onInteract(PlayerInteractEntityEvent event) {
        Resident resident = TownNpcs.of(event.getRightClicked());
        if (resident == null) return;
        // never the vanilla trade window, for either hand; the main hand's click counts
        event.setCancelled(true);
        if (event.getHand() != EquipmentSlot.HAND) return;
        Player player = event.getPlayer();
        if (JailHandler.isCaughtPrisoner(player) || !Loading.allow(player.getUniqueId())) return;
        // after closing time a keeper only talks
        if (resident.keeper() && !player.isSneaking() && !TownNpcs.offDuty(resident)) {
            TownShopView.open(player, resident);
        } else {
            Talk.speak(player, resident, null);
        }
    }

    // A slap: an invulnerable villager takes no damage, so no damage event tells of it; the attack itself does.
    @EventHandler(ignoreCancelled = true)
    public void onAttack(PrePlayerAttackEntityEvent event) {
        Resident resident = TownNpcs.of(event.getAttacked());
        if (resident == null) return;
        event.setCancelled(true);
        Talk.quip(event.getPlayer(), resident, TownTexts.Kind.HIT);
    }

    // no splash potion makes a shopkeeper invisible, slow or glowing
    @EventHandler(ignoreCancelled = true)
    public void onPotionEffect(EntityPotionEffectEvent event) {
        if (event.getEntityType() != EntityType.VILLAGER || event.getNewEffect() == null) return;
        if (TownNpcs.of(event.getEntity()) != null) event.setCancelled(true);
    }

    // /kill stays possible, that is how an operator removes a villager without the command
    @EventHandler
    public void onDamage(EntityDamageEvent event) {
        if (event.getEntityType() != EntityType.VILLAGER || event.getCause() == EntityDamageEvent.DamageCause.KILL) return;
        Resident resident = TownNpcs.of(event.getEntity());
        if (resident == null) return;
        event.setCancelled(true);
        if (event instanceof EntityDamageByEntityEvent hit && hit.getDamager() instanceof Player player) {
            Talk.quip(player, resident, TownTexts.Kind.HIT);
        }
    }

    // lightning would turn a villager into a witch
    @EventHandler(ignoreCancelled = true)
    public void onDeath(EntityDeathEvent event) {
        if (event.getEntityType() == EntityType.VILLAGER) TownNpcs.died(event.getEntity());
    }

    @EventHandler(ignoreCancelled = true)
    public void onTransform(EntityTransformEvent event) {
        if (TownNpcs.of(event.getEntity()) != null) event.setCancelled(true);
    }

    @EventHandler
    public void onEntitiesLoad(EntitiesLoadEvent event) {
        for (Entity entity : event.getEntities()) TownNpcs.loadedEntity(entity);
    }

    @EventHandler
    public void onEntitiesUnload(EntitiesUnloadEvent event) {
        for (Entity entity : event.getEntities()) TownNpcs.unloadedEntity(entity);
    }

    @EventHandler
    public void onClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        if (event.getInventory().getHolder(false) instanceof TownShopView view) {
            view.handleClick(event, player);
        } else if (event.getInventory().getHolder(false) instanceof TownAdminView view) {
            view.handleClick(event, player);
        }
    }

    @EventHandler
    public void onDrag(InventoryDragEvent event) {
        if (event.getInventory().getHolder(false) instanceof TownShopView || event.getInventory().getHolder(false) instanceof TownAdminView) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        Talk.forget(event.getPlayer().getUniqueId());
        Rumours.forget(event.getPlayer().getUniqueId());
        SpotMarks.forget(event.getPlayer().getUniqueId());
    }

}

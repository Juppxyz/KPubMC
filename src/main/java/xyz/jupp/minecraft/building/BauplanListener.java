package xyz.jupp.minecraft.building;

import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.utils.ActionBar;
import xyz.jupp.minecraft.utils.Bots;
import xyz.jupp.minecraft.utils.Text;

/**
 * The building plan in the main hand: a right click on a block puts the preview there (sneaking: also on a door or a
 * chest), a right click into the air takes it down, sneaking + right click into the air mirrors it; a left click on a
 * block checks the copy there.
 */
public class BauplanListener implements Listener {

    // not ignoreCancelled: a click into the air always arrives cancelled
    @EventHandler(priority = EventPriority.LOW)
    public void onInteract(PlayerInteractEvent event) {
        Player player = event.getPlayer();
        if (event.getHand() != EquipmentSlot.HAND) {
            // the plan does nothing on the client, so the client tries the off hand next: no block placed from it, no
            // pearl thrown, nothing eaten while the right click works the preview
            Action action = event.getAction();
            if ((action == Action.RIGHT_CLICK_BLOCK || action == Action.RIGHT_CLICK_AIR) && Bauplan.usable(player.getInventory().getItemInMainHand())) {
                event.setCancelled(true);
            }
            return;
        }
        ItemStack item = event.getItem();
        if (!Bauplan.usable(item)) return;
        if (Bauplan.isOldMap(item)) {
            // the old map plan becomes the new item first; this click does nothing else
            event.setCancelled(true);
            Bauplan.renew(player);
            return;
        }
        Blueprint template = Bauamt.template(Bauplan.templateId(item));
        Block clicked = event.getClickedBlock();
        switch (event.getAction()) {
            case LEFT_CLICK_BLOCK -> {
                // a hit with the plan never breaks anything (a torch or a rail would go at once)
                event.setCancelled(true);
                if (clicked == null) return;
                if (template == null) {
                    gone(player);
                    return;
                }
                PlanCheck.check(player, clicked, template);
            }
            case RIGHT_CLICK_BLOCK -> {
                boolean echo = PlanPreview.echo(player);
                // doors, chests and levers still work with the plan in hand; sneaking puts the preview there too
                if (!player.isSneaking() && clicked != null && clicked.getType().isInteractable()) {
                    event.setUseItemInHand(Event.Result.DENY);
                    return;
                }
                event.setCancelled(true);
                if (echo || clicked == null) return;
                if (template == null) {
                    gone(player);
                    return;
                }
                // the cell a block would go into: the clicked one itself if it gives way (grass, a thin snow layer)
                PlanPreview.place(player, template, clicked.isReplaceable() ? clicked : clicked.getRelative(event.getBlockFace()));
            }
            case RIGHT_CLICK_AIR -> {
                event.setCancelled(true);
                if (PlanPreview.echo(player)) return;
                if (!PlanPreview.has(player)) {
                    ActionBar.show(player, Text.of("§7Rechtsklick mit dem Bauplan auf einen Block stellt die Vorschau dorthin."));
                } else if (player.isSneaking()) {
                    PlanPreview.mirror(player);
                } else {
                    PlanPreview.off(player);
                }
            }
            default -> {}
        }
    }

    private static void gone(Player player) {
        player.sendMessage(Main.getChatPrefix() + "§fDiese Vorlage gibt es beim Bauamt nicht mehr.");
    }

    // a fixed cell loses its mark
    @EventHandler(ignoreCancelled = true, priority = EventPriority.MONITOR)
    public void onPlace(BlockPlaceEvent event) {
        PlanCheck.changed(event.getPlayer(), event.getBlockPlaced());
        PlanPreview.changed(event.getBlockPlaced());
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.MONITOR)
    public void onBreak(BlockBreakEvent event) {
        PlanCheck.changed(event.getPlayer(), event.getBlock());
        PlanPreview.changed(event.getBlock());
    }

    // old map plans become the new item
    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        if (!Bots.isBot(event.getPlayer())) Bauplan.renew(event.getPlayer());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        PlanCheck.forget(event.getPlayer().getUniqueId());
        PlanPreview.forget(event.getPlayer().getUniqueId());
    }

}

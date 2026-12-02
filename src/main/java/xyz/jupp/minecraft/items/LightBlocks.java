package xyz.jupp.minecraft.items;

import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockDamageEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.ShapedRecipe;
import org.bukkit.inventory.recipe.CraftingBookCategory;
import org.jetbrains.annotations.Nullable;
import xyz.jupp.minecraft.Main;

import java.util.UUID;

/**
 * Light blocks for survival: eight glass panes around a torch give 16 (light level 15, like the creative item).
 * Every player knows the recipe from their first join on, so it shows up in the recipe book.
 * <p>
 * Light blocks cannot be broken in survival. A player holding one sees their outline and can hit them: a left click
 * then breaks the block at once and the light goes back into the inventory. The break runs the server's normal path
 * (left click, then BlockBreakEvent), so the spawn, team areas, the jail and the Bauamt treat it like any other block.
 */
public class LightBlocks implements Listener {

    private static NamespacedKey key;

    // the light block a player's left click is breaking right now: only that break gives the light back (another
    // plugin's BlockBreakEvent for a light block, e.g. a protection check before its own removal, gives nothing)
    private static @Nullable Block picking;
    private static @Nullable UUID picker;
    private static int pickTick;

    public static void register() {
        key = new NamespacedKey(Main.getInstance(), "light_blocks");
        if (Bukkit.getRecipe(key) != null) return;
        ShapedRecipe recipe = new ShapedRecipe(key, new ItemStack(Material.LIGHT, 16));
        recipe.shape("GGG", "GTG", "GGG");
        recipe.setIngredient('G', Material.GLASS_PANE);
        recipe.setIngredient('T', Material.TORCH);
        recipe.setCategory(CraftingBookCategory.MISC);
        Bukkit.addRecipe(recipe);
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        if (key != null) event.getPlayer().discoverRecipe(key);
    }

    // comes after the left click (PlayerInteractEvent): where that is refused (spawn, a locked team area) this never fires
    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGHEST)
    public void onHit(BlockDamageEvent event) {
        if (event.getBlock().getType() != Material.LIGHT) return;
        Player player = event.getPlayer();
        if (player.getGameMode() != GameMode.SURVIVAL || event.getItemInHand().getType() != Material.LIGHT) return;
        event.setInstaBreak(true);
        picking = event.getBlock();
        picker = player.getUniqueId();
        pickTick = Bukkit.getCurrentTick();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onBreak(BlockBreakEvent event) {
        if (picking == null) return;
        boolean ours = pickTick == Bukkit.getCurrentTick() && event.getBlock().equals(picking)
                && event.getPlayer().getUniqueId().equals(picker);
        picking = null;
        picker = null;
        if (!ours || event.isCancelled()) return;
        // always a plain light (level 15): a light of another level only comes from an admin, and a level-15 light
        // is no gain over the recipe
        Block block = event.getBlock();
        event.getPlayer().getInventory().addItem(new ItemStack(Material.LIGHT)).values()
                .forEach(rest -> block.getWorld().dropItemNaturally(block.getLocation().toCenterLocation(), rest));
    }
}

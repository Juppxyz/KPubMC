package xyz.jupp.minecraft.listener;

import io.papermc.paper.event.player.PlayerOpenSignEvent;
import org.bukkit.Chunk;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.Sign;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.block.SignChangeEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.jupp.minecraft.utils.ActionBar;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.utils.Bots;
import xyz.jupp.minecraft.utils.Locations;
import xyz.jupp.minecraft.utils.PermissionsUtil;
import xyz.jupp.minecraft.utils.Polls;
import xyz.jupp.minecraft.utils.Tasks;
import xyz.jupp.minecraft.utils.Text;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Signs at the spawn. Everywhere in a spawn area a sign may only be clicked (click commands, shops), never written on,
 * dyed or waxed, except by admins. The opinion boards (/ort meinungstafel) are the exception: there every player may put
 * up {@link #MAX_SIGNS} signs and write on them; a sign belongs to whoever put it up (stored on the sign), only they
 * (and admins) change or break it. Polls (/umfrage) on any sign: a right click votes yes, a left click no.
 */
public class OpinionBoardListener implements Listener {

    public static final int MAX_SIGNS = 2;
    private static final NamespacedKey OWNER = new NamespacedKey(Main.getInstance(), "opinion_owner");
    // one vote per second and player, a held mouse button does not hammer the database
    private static final long VOTE_PAUSE_MS = 1000;

    private final Map<UUID, Long> lastVote = new HashMap<>();


    /* what counts as what */

    public static boolean isSign(@NotNull Block block) {
        return Tag.ALL_SIGNS.isTagged(block.getType());
    }

    private static boolean isSignItem(@Nullable ItemStack item) {
        return item != null && (Tag.ITEMS_SIGNS.isTagged(item.getType()) || Tag.ITEMS_HANGING_SIGNS.isTagged(item.getType()));
    }

    /** Dye, ink, glow ink and honeycomb change a sign by a right click. */
    public static boolean changesSign(@Nullable ItemStack item) {
        if (item == null) return false;
        Material type = item.getType();
        return type.name().endsWith("_DYE") || type == Material.INK_SAC || type == Material.GLOW_INK_SAC || type == Material.HONEYCOMB;
    }

    private static boolean onBoard(@NotNull Block block) {
        return Locations.isZoneBlock(Locations.Kind.BOARD, block);
    }

    private static boolean isOwner(@NotNull Block block, @NotNull Player player) {
        return block.getState(false) instanceof Sign sign
                && player.getUniqueId().toString().equals(sign.getPersistentDataContainer().get(OWNER, PersistentDataType.STRING));
    }

    /**
     * SpawnListener, for a non-admin inside the spawn: whether the opinion board allows the click. The player's own
     * sign there (break, write, dye); a sign held against a block in front of which the board lies (the sign may go up,
     * onPlace counts; the block clicked stays untouched).
     */
    public static boolean allowsClick(@NotNull PlayerInteractEvent event, @NotNull Player player, @NotNull Block block) {
        if (isSign(block) && onBoard(block)) return Polls.at(block) == null && isOwner(block, player);
        BlockFace face = event.getBlockFace();
        if (event.getAction() == Action.RIGHT_CLICK_BLOCK && isSignItem(event.getItem()) && onBoard(block.getRelative(face))) {
            event.setUseInteractedBlock(Event.Result.DENY);
            return true;
        }
        return false;
    }

    // the signs the player has on all opinion boards (chunks that are not loaded hold nobody's sign who stands there)
    private static int signsOf(@NotNull Player player) {
        String uuid = player.getUniqueId().toString();
        int count = 0;
        for (Locations.Area area : Locations.all()) {
            if (area.kind() != Locations.Kind.BOARD || !area.ready()) continue;
            World world = player.getServer().getWorld(area.world());
            if (world == null) continue;
            int minX = Math.min(area.corner1()[0], area.corner2()[0]) >> 4, maxX = Math.max(area.corner1()[0], area.corner2()[0]) >> 4;
            int minZ = Math.min(area.corner1()[2], area.corner2()[2]) >> 4, maxZ = Math.max(area.corner1()[2], area.corner2()[2]) >> 4;
            for (int cx = minX; cx <= maxX; cx++) {
                for (int cz = minZ; cz <= maxZ; cz++) {
                    if (!world.isChunkLoaded(cx, cz)) continue;
                    Chunk chunk = world.getChunkAt(cx, cz);
                    for (BlockState state : chunk.getTileEntities(false)) {
                        if (state instanceof Sign sign && area.contains(state.getLocation())
                                && uuid.equals(sign.getPersistentDataContainer().get(OWNER, PersistentDataType.STRING))) count++;
                    }
                }
            }
        }
        return count;
    }


    /* putting up a sign on the board */

    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGHEST)
    public void onPlace(BlockPlaceEvent event) {
        Block placed = event.getBlockPlaced();
        if (!isSign(placed) || !onBoard(placed)) return;
        Player player = event.getPlayer();
        if (PermissionsUtil.isPlayerAdmin(player) || signsOf(player) < MAX_SIGNS) return;
        event.setCancelled(true);
        player.sendMessage(Main.getChatPrefix() + "§fDu hast schon §e" + MAX_SIGNS + " Schilder §fan der Meinungstafel. "
                + "§7Bau eins ab, dann kannst du ein neues aufhängen.");
    }

    // the sign belongs to whoever put it up (written straight into the block entity, before anyone writes on it)
    @EventHandler(ignoreCancelled = true, priority = EventPriority.MONITOR)
    public void onPlaced(BlockPlaceEvent event) {
        Block placed = event.getBlockPlaced();
        if (!isSign(placed) || !onBoard(placed)) return;
        if (placed.getState(false) instanceof Sign sign) {
            sign.getPersistentDataContainer().set(OWNER, PersistentDataType.STRING, event.getPlayer().getUniqueId().toString());
        }
    }


    /* writing on signs at the spawn */

    // the sign editor: at the spawn only on the player's own sign of the board (or one just put up there, or in a
    // build zone); everything else at the spawn is the server's text
    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGH)
    public void onOpenSign(PlayerOpenSignEvent event) {
        Block block = event.getSign().getBlock();
        boolean own = event.getCause() == PlayerOpenSignEvent.Cause.PLACE || isOwner(block, event.getPlayer());
        if (!mayWrite(event.getPlayer(), block, own)) event.setCancelled(true);
    }

    // the text itself, in case it comes without the editor
    @EventHandler(ignoreCancelled = true, priority = EventPriority.LOW)
    public void onSignChange(SignChangeEvent event) {
        Block block = event.getBlock();
        if (!mayWrite(event.getPlayer(), block, isOwner(block, event.getPlayer()))) event.setCancelled(true);
    }

    private static boolean mayWrite(Player player, Block block, boolean own) {
        if (!Locations.isSpawnBlock(block) || PermissionsUtil.isPlayerAdmin(player) || Locations.isBuildZoneBlock(block)) return true;
        return onBoard(block) && Polls.at(block) == null && own;
    }


    /* polls */

    // before the spawn protection: a poll sign is clicked to vote, never broken or written on (also not by admins:
    // /umfrage löschen first)
    @EventHandler(priority = EventPriority.LOWEST)
    public void onPollClick(PlayerInteractEvent event) {
        Block block = event.getClickedBlock();
        Action action = event.getAction();
        if (block == null || (action != Action.RIGHT_CLICK_BLOCK && action != Action.LEFT_CLICK_BLOCK) || !isSign(block)) return;
        if (Polls.at(block) == null) return;
        event.setCancelled(true);
        // a right click comes once per hand
        if (event.getHand() != EquipmentSlot.HAND) return;
        Player player = event.getPlayer();
        if (Bots.isBot(player)) return;
        UUID uuid = player.getUniqueId();
        long now = System.currentTimeMillis();
        Long last = lastVote.get(uuid);
        if (last != null && now - last < VOTE_PAUSE_MS) return;
        lastVote.put(uuid, now);
        boolean yes = action == Action.RIGHT_CLICK_BLOCK;
        Polls.Pos pos = Polls.Pos.of(block);
        Tasks.supplyAsync(() -> Polls.vote(pos, uuid, yes), result -> {
            String choice = yes ? "§aJa" : "§cNein";
            switch (result.vote()) {
                case COUNTED, CHANGED -> {
                    Polls.draw(block, Polls.at(block));
                    ActionBar.show(player, Text.of("§fDeine Stimme: " + choice + " §7(Rechtsklick Ja, Linksklick Nein)"));
                }
                case SAME -> ActionBar.show(player, Text.of("§7Du hast schon mit " + choice + " §7gestimmt."));
                case ENDED -> ActionBar.show(player, Text.of("§7Diese Umfrage ist beendet."));
                case GONE -> { }
            }
        });
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        lastVote.remove(event.getPlayer().getUniqueId());
    }

}

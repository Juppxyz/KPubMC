package xyz.jupp.minecraft.economy;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.Rotation;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Entity;
import org.bukkit.entity.ItemFrame;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.hanging.HangingBreakByEntityEvent;
import org.bukkit.event.hanging.HangingBreakEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.event.world.EntitiesUnloadEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.utils.PermissionsUtil;
import xyz.jupp.minecraft.utils.Text;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The item frames at the Händler's stall that show today's offers. An admin marks frames with {@code /shopadmin rahmen}
 * or in the menu of {@code /wirtschaft} (a right click on each: the first one shows the first offer, the second one
 * the second, ...). A marked frame carries
 * its number in its data; players can neither break it nor turn or take what it shows, and it never drops that item.
 * <p>
 * Nothing runs per tick: a frame is only touched when the offers change, when its chunk loads and when an admin marks
 * it. Only frames in loaded chunks are known. Main thread only.
 */
public final class OfferFrames implements Listener {

    private OfferFrames() {}

    private static final NamespacedKey KEY = new NamespacedKey(Main.getInstance(), "offer_frame");
    // marking ends on its own, so a forgotten mode does not turn a later click on some frame into a mark
    private static final long MARKING_MILLIS = 3 * 60_000L;
    private static final Map<UUID, ItemFrame> LOADED = new HashMap<>();
    // the admins who mark right now, and until when
    private static final Map<UUID, Long> MARKING = new HashMap<>();

    /** In onEnable, after the market is loaded: the listener, and the marked frames that are loaded already. */
    public static void start() {
        Bukkit.getPluginManager().registerEvents(new OfferFrames(), Main.getInstance());
        LOADED.clear();
        for (World world : Bukkit.getWorlds()) {
            for (ItemFrame frame : world.getEntitiesByClass(ItemFrame.class)) {
                if (index(frame) != null) track(frame);
            }
        }
    }

    /** Main thread, whenever the offers may have changed: every loaded frame shows what belongs into it now. */
    public static void refresh() {
        for (Iterator<ItemFrame> it = LOADED.values().iterator(); it.hasNext(); ) {
            ItemFrame frame = it.next();
            if (!frame.isValid()) it.remove();
            else show(frame);
        }
    }

    private static @Nullable Integer index(Entity entity) {
        return entity instanceof ItemFrame ? entity.getPersistentDataContainer().get(KEY, PersistentDataType.INTEGER) : null;
    }

    private static void track(ItemFrame frame) {
        LOADED.put(frame.getUniqueId(), frame);
        show(frame);
    }

    // the offers as the shop lists them
    private static List<MarketItem> offers() {
        List<MarketItem> offers = new ArrayList<>();
        for (MarketItem item : Market.dailyOffers()) {
            if (item.material().isItem()) offers.add(item);
        }
        return offers;
    }

    // one piece with the name the shop gives it; the name appears when a player looks at the frame
    private static ItemStack display(MarketItem item) {
        ItemStack stack = new ItemStack(item.material());
        ItemMeta meta = stack.getItemMeta();
        meta.customName(Component.text("★ ", NamedTextColor.GOLD).append(ShopView.name(item)).decoration(TextDecoration.ITALIC, false));
        stack.setItemMeta(meta);
        return stack;
    }

    private static void show(ItemFrame frame) {
        Integer index = index(frame);
        if (index == null) return;
        List<MarketItem> offers = offers();
        // more frames than offers: the last ones stay empty for today
        ItemStack wanted = index >= 0 && index < offers.size() ? display(offers.get(index)) : null;
        ItemStack shown = frame.getItem();
        boolean same = wanted == null ? shown.getType().isAir() : wanted.isSimilar(shown);
        if (!same) frame.setItem(wanted, false);
        // again each time, whatever happened to the frame in between
        guard(frame, true);
    }

    // fixed: no player breaks it, turns the item or takes it, and it does not fall with the block behind it
    private static void guard(ItemFrame frame, boolean on) {
        if (frame.isFixed() != on) frame.setFixed(on);
        if (frame.isInvulnerable() != on) frame.setInvulnerable(on);
        float chance = on ? 0f : 1f;
        if (frame.getItemDropChance() != chance) frame.setItemDropChance(chance);
    }

    private static int nextIndex() {
        Set<Integer> used = new HashSet<>();
        for (ItemFrame frame : LOADED.values()) {
            Integer index = frame.isValid() ? index(frame) : null;
            if (index != null) used.add(index);
        }
        int index = 0;
        while (used.contains(index)) index++;
        return index;
    }

    private static void mark(ItemFrame frame, int index) {
        frame.getPersistentDataContainer().set(KEY, PersistentDataType.INTEGER, index);
        frame.setRotation(Rotation.NONE);
        track(frame);
    }

    private static void unmark(ItemFrame frame) {
        frame.getPersistentDataContainer().remove(KEY);
        LOADED.remove(frame.getUniqueId());
        // what it showed was never anybody's: it goes with the mark
        frame.setItem(null, false);
        guard(frame, false);
    }

    /** Whether this admin is marking frames right now. */
    public static boolean marking(@NotNull Player player) {
        Long until = MARKING.get(player.getUniqueId());
        if (until == null) return false;
        if (until >= System.currentTimeMillis() && PermissionsUtil.isPlayerAdmin(player)) return true;
        MARKING.remove(player.getUniqueId());
        return false;
    }


    /* /shopadmin rahmen (main thread, admins) */

    /** Starts or ends the marking for this admin. True if it is on now. */
    public static boolean toggleMarking(@NotNull Player player) {
        if (marking(player)) {
            MARKING.remove(player.getUniqueId());
            return false;
        }
        MARKING.put(player.getUniqueId(), System.currentTimeMillis() + MARKING_MILLIS);
        return true;
    }

    /** Ends the marking for this admin, if it is on. */
    public static void endMarking(@NotNull Player player) {
        MARKING.remove(player.getUniqueId());
    }

    /** A marked frame in a loaded chunk: its number (from 0), where it hangs, and the offer it shows today (null: none). */
    public record Marked(@NotNull UUID id, int index, @NotNull Location at, @Nullable MarketItem offer) {}

    /** The marked frames in loaded chunks, by number (for the menu). */
    public static List<Marked> marked() {
        LOADED.values().removeIf(frame -> !frame.isValid());
        List<MarketItem> offers = offers();
        List<Marked> marked = new ArrayList<>();
        for (ItemFrame frame : LOADED.values()) {
            Integer index = index(frame);
            if (index != null) marked.add(new Marked(frame.getUniqueId(), index, frame.getLocation(), index >= 0 && index < offers.size() ? offers.get(index) : null));
        }
        marked.sort(Comparator.comparingInt(Marked::index));
        return marked;
    }

    /** Takes the mark from one frame (the menu). False if it is not loaded or not marked any more. */
    public static boolean unmark(@NotNull UUID id) {
        ItemFrame frame = LOADED.get(id);
        if (frame == null || !frame.isValid() || index(frame) == null) return false;
        unmark(frame);
        return true;
    }

    /** How many marked frames stand in loaded chunks. */
    public static int count() {
        LOADED.values().removeIf(frame -> !frame.isValid());
        return LOADED.size();
    }

    /** The marked frames in loaded chunks, by number: where each one hangs and what it shows today. */
    public static List<Component> list() {
        LOADED.values().removeIf(frame -> !frame.isValid());
        List<ItemFrame> frames = new ArrayList<>(LOADED.values());
        frames.sort(Comparator.comparingInt(frame -> {
            Integer index = index(frame);
            return index == null ? Integer.MAX_VALUE : index;
        }));
        List<MarketItem> offers = offers();
        List<Component> lines = new ArrayList<>();
        for (ItemFrame frame : frames) {
            Integer index = index(frame);
            if (index == null) continue;
            Component where = Text.section(" §e" + (index + 1) + " §8» §7" + frame.getWorld().getName() + " " + frame.getLocation().getBlockX() + " "
                    + frame.getLocation().getBlockY() + " " + frame.getLocation().getBlockZ() + " §8· ");
            lines.add(where.append(index < offers.size() ? ShopView.name(offers.get(index))
                    : Text.section("§7heute leer (nur " + offers.size() + " Angebote)")));
        }
        return lines;
    }

    /** Takes the mark from every marked frame in a loaded chunk; they are empty, ordinary frames again. */
    public static int clear() {
        List<ItemFrame> frames = new ArrayList<>(LOADED.values());
        int cleared = 0;
        for (ItemFrame frame : frames) {
            if (!frame.isValid()) continue;
            unmark(frame);
            cleared++;
        }
        LOADED.clear();
        return cleared;
    }

    /** How the marking works, for whoever just switched it on. */
    public static void explain(@NotNull CommandSender sender) {
        sender.sendMessage("§7Rechtsklick auf einen leeren Rahmen markiert ihn: Der erste zeigt das 1. Tagesangebot, der zweite das 2. und so weiter.");
        sender.sendMessage("§7Rechtsklick auf einen markierten Rahmen nimmt ihn wieder heraus. Ohne Klick endet das Markieren nach 3 Minuten von selbst.");
    }


    /* events */

    @EventHandler
    public void onInteract(PlayerInteractEntityEvent event) {
        if (!(event.getRightClicked() instanceof ItemFrame frame)) return;
        Player player = event.getPlayer();
        Integer index = index(frame);
        if (!marking(player)) {
            // a marked frame is only to look at
            if (index != null) event.setCancelled(true);
            return;
        }
        event.setCancelled(true);
        // a click that does nothing to the frame is asked again for the other hand: only the first one counts
        if (event.getHand() != EquipmentSlot.HAND) return;
        MARKING.put(player.getUniqueId(), System.currentTimeMillis() + MARKING_MILLIS);
        if (index != null) {
            unmark(frame);
            player.sendMessage(Main.getChatPrefix() + "§fRahmen §e" + (index + 1) + " §fist nicht mehr markiert und wieder leer.");
            player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_BASS, 1f, 1.2f);
            return;
        }
        if (!frame.getItem().getType().isAir()) {
            player.sendMessage(Main.getChatPrefix() + "§cIn dem Rahmen steckt schon etwas. §7Nimm es heraus, dann lässt er sich markieren.");
            return;
        }
        int next = nextIndex();
        mark(frame, next);
        List<MarketItem> offers = offers();
        String told = "§fRahmen §e" + (next + 1) + " §fzeigt jetzt das " + (next + 1) + ". Tagesangebot";
        if (next < offers.size()) player.sendMessage(ShopView.receipt(told + ": ", offers.get(next), "§f."));
        else player.sendMessage(Main.getChatPrefix() + told + " §7(heute gibt es nur " + offers.size() + ", er bleibt solange leer)§f.");
        player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 1f, 2f);
    }

    // a hit would knock the item out of the frame
    @EventHandler
    public void onDamage(EntityDamageEvent event) {
        if (index(event.getEntity()) == null) return;
        // an admin may take a frame down (in creative mode, a fixed frame gives way to nothing else); it drops nothing
        if (event instanceof EntityDamageByEntityEvent hit && hit.getDamager() instanceof Player player && PermissionsUtil.isPlayerAdmin(player)) return;
        if (event.getCause() == EntityDamageEvent.DamageCause.KILL) return;
        event.setCancelled(true);
    }

    @EventHandler
    public void onBreak(HangingBreakEvent event) {
        if (index(event.getEntity()) == null) return;
        if (event instanceof HangingBreakByEntityEvent broken && broken.getRemover() instanceof Player player && PermissionsUtil.isPlayerAdmin(player)) {
            LOADED.remove(event.getEntity().getUniqueId());
            return;
        }
        event.setCancelled(true);
    }

    @EventHandler
    public void onLoad(EntitiesLoadEvent event) {
        for (Entity entity : event.getEntities()) {
            if (index(entity) != null) track((ItemFrame) entity);
        }
    }

    @EventHandler
    public void onUnload(EntitiesUnloadEvent event) {
        if (LOADED.isEmpty()) return;
        for (Entity entity : event.getEntities()) {
            if (entity instanceof ItemFrame) LOADED.remove(entity.getUniqueId());
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        MARKING.remove(event.getPlayer().getUniqueId());
    }

}

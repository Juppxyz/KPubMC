package xyz.jupp.minecraft.inventory;

import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.BundleContents;
import io.papermc.paper.datacomponent.item.ItemContainerContents;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.scheduler.BukkitTask;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.utils.Text;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * An admin's live look into an online player's inventory ({@code /inventar <Spieler>}): armour, offhand, storage and
 * hotbar, the ender chest, and what lies in a shulker box (its tooltip shows only five lines). Read only: every click
 * and drag is cancelled while this menu is open, nothing moves, so nothing can be duplicated or lost. Repainted twice a
 * second; closed when the player leaves. The head counts diamonds and ancient debris everywhere he carries them, the
 * first thing to look at after an X-ray hint. Main thread.
 */
public final class InvseeView implements InventoryHolder {

    private enum Page { INVENTORY, ENDER, CONTAINER }

    private static final int SIZE = 54;
    private static final long REFRESH_TICKS = 10;
    // clicks right after a new layout are ignored: the second click of a double click would hit the new page's button
    private static final long CLICK_COOLDOWN_MILLIS = 300;

    // top row: helmet, chestplate, leggings, boots (player slots 39..36), offhand (40), what the page shows, the head
    private static final int[] ARMOR_SOURCE = {39, 38, 37, 36};
    private static final String[] ARMOR_NAMES = {"Helm", "Brustpanzer", "Hose", "Stiefel"};
    private static final int SLOT_OFFHAND = 5;
    private static final int SLOT_LABEL = 4;
    private static final int SLOT_INFO = 8;
    // rows 1-3: storage 9-35, the same index as in the player's inventory (ender chest and box: index + 9)
    private static final int STORAGE_FROM = 9;
    private static final int STORAGE_UNTIL = 35;
    // row 4 on the inventory page: the hotbar
    private static final int HOTBAR_FROM = 36;
    private static final int HOTBAR_UNTIL = 44;
    // bottom row
    private static final int SLOT_PAGE = 45;
    private static final int SLOT_CLOSE = 53;

    // what the head counts, per piece in raw ore (a block of diamonds = 9, a netherite ingot = 4 debris)
    private static final Map<Material, Integer> DIAMONDS = Map.of(
            Material.DIAMOND, 1, Material.DIAMOND_BLOCK, 9, Material.DIAMOND_ORE, 1, Material.DEEPSLATE_DIAMOND_ORE, 1);
    private static final Map<Material, Integer> DEBRIS = Map.of(
            Material.ANCIENT_DEBRIS, 1, Material.NETHERITE_SCRAP, 1, Material.NETHERITE_INGOT, 4, Material.NETHERITE_BLOCK, 36);

    private final Player admin;
    private final Player target;
    private final Inventory inventory;
    private Page page = Page.INVENTORY;
    // the page and slot a shown box came from
    private Page boxParent = Page.INVENTORY;
    private int boxIndex = -1;
    private long laidOutAt;
    private @Nullable List<String> shownInfo;
    private @Nullable BukkitTask refresh;

    private InvseeView(@NotNull Player admin, @NotNull Player target) {
        this.admin = admin;
        this.target = target;
        this.inventory = Bukkit.createInventory(this, SIZE, Text.section("§cInventar §8» §7" + target.getName()));
    }

    public static void open(@NotNull Player admin, @NotNull Player target) {
        InvseeView view = new InvseeView(admin, target);
        view.layout();
        admin.openInventory(view.inventory);
        // a plugin may refuse the open (InventoryOpenEvent): then there is nothing to keep fresh
        if (admin.getOpenInventory().getTopInventory().getHolder(false) != view) return;
        view.refresh = Bukkit.getScheduler().runTaskTimer(Main.getInstance(), view::tick, REFRESH_TICKS, REFRESH_TICKS);
        admin.playSound(admin.getLocation(), Sound.BLOCK_CHEST_OPEN, 0.5f, 1.2f);
    }

    @Override
    public @NotNull Inventory getInventory() {
        return inventory;
    }

    private void tick() {
        if (admin.getOpenInventory().getTopInventory().getHolder(false) != this) {
            stop();
            return;
        }
        if (!target.isOnline()) {
            stop();
            admin.closeInventory();
            admin.sendMessage(Main.getChatPrefix() + "§a" + target.getName() + " §fhat den Server verlassen.");
            return;
        }
        if (page == Page.CONTAINER && boxContents(boxSource()) == null) {
            // the box was moved, put away or emptied into the world: back to where it was
            page = boxParent;
            layout();
            return;
        }
        fill();
    }

    private void stop() {
        if (refresh != null) refresh.cancel();
        refresh = null;
    }

    // a new page: the fixed parts once, then the player's items
    private void layout() {
        laidOutAt = System.currentTimeMillis();
        ItemStack filler = Items.pane(Material.BLACK_STAINED_GLASS_PANE);
        for (int slot = 0; slot < SIZE; slot++) inventory.setItem(slot, filler);
        shownInfo = null;
        switch (page) {
            case INVENTORY -> inventory.setItem(SLOT_PAGE, Items.named(Material.ENDER_CHEST, "§5Endertruhe ansehen", List.of()));
            case ENDER -> {
                inventory.setItem(SLOT_LABEL, Items.named(Material.ENDER_CHEST, "§5Endertruhe §7von §f" + target.getName(), List.of()));
                inventory.setItem(SLOT_PAGE, Items.named(Material.CHEST, "§7Zurück zum Inventar", List.of()));
            }
            case CONTAINER -> inventory.setItem(SLOT_PAGE, Items.named(Material.ARROW, "§7Zurück", List.of()));
        }
        inventory.setItem(SLOT_CLOSE, Items.named(Material.BARRIER, "§cSchließen", List.of()));
        fill();
    }

    // the player's items as they are now; only changed slots are written
    private void fill() {
        switch (page) {
            case INVENTORY -> {
                for (int i = 0; i < ARMOR_SOURCE.length; i++) {
                    ItemStack piece = target.getInventory().getItem(ARMOR_SOURCE[i]);
                    put(i, empty(piece) ? Items.named(Material.LIGHT_GRAY_STAINED_GLASS_PANE, "§7" + ARMOR_NAMES[i] + ": leer", List.of()) : piece);
                }
                ItemStack offhand = target.getInventory().getItem(40);
                put(SLOT_OFFHAND, empty(offhand) ? Items.named(Material.LIGHT_GRAY_STAINED_GLASS_PANE, "§7Zweithand: leer", List.of()) : offhand);
                for (int slot = STORAGE_FROM; slot <= STORAGE_UNTIL; slot++) put(slot, target.getInventory().getItem(slot));
                for (int slot = HOTBAR_FROM; slot <= HOTBAR_UNTIL; slot++) put(slot, target.getInventory().getItem(slot - HOTBAR_FROM));
            }
            case ENDER -> {
                for (int slot = STORAGE_FROM; slot <= STORAGE_UNTIL; slot++) put(slot, target.getEnderChest().getItem(slot - STORAGE_FROM));
            }
            case CONTAINER -> {
                ItemStack box = boxSource();
                List<ItemStack> contents = boxContents(box);
                if (contents == null) return;
                put(SLOT_LABEL, box);
                for (int slot = STORAGE_FROM; slot <= STORAGE_UNTIL; slot++) {
                    int index = slot - STORAGE_FROM;
                    put(slot, index < contents.size() ? contents.get(index) : null);
                }
            }
        }
        List<String> info = info();
        if (!info.equals(shownInfo)) {
            shownInfo = info;
            ItemStack head = Items.named(Material.PLAYER_HEAD, "§f" + target.getName(), info);
            if (head.getItemMeta() instanceof SkullMeta meta) {
                meta.setOwningPlayer(target);
                head.setItemMeta(meta);
            }
            inventory.setItem(SLOT_INFO, head);
        }
    }

    private void put(int slot, @Nullable ItemStack item) {
        ItemStack now = inventory.getItem(slot);
        if (empty(now) && empty(item)) return;
        if (!empty(now) && !empty(item) && now.equals(item)) return;
        inventory.setItem(slot, empty(item) ? null : item);
    }

    private List<String> info() {
        Location at = target.getLocation();
        long[] counts = new long[2];
        for (ItemStack item : target.getInventory().getContents()) count(item, counts, 0);
        for (ItemStack item : target.getEnderChest().getContents()) count(item, counts, 0);
        List<String> lore = new ArrayList<>();
        lore.add("§7" + at.getWorld().getName() + " §f" + at.getBlockX() + " " + at.getBlockY() + " " + at.getBlockZ());
        lore.add("");
        lore.add("§7Diamanten: §b" + Items.format(counts[0]));
        lore.add("§7Antiker Schutt: §6" + Items.format(counts[1]));
        lore.add("§7Inventar, Endertruhe, Shulker und Bündel;");
        lore.add("§7Blöcke und Barren in Erz umgerechnet");
        lore.add("");
        lore.add("§e» Klick auf eine Shulker-Kiste: ihr Inhalt");
        return lore;
    }

    // diamonds into counts[0], debris into counts[1]; boxes and bundles inside, a few levels deep
    private static void count(@Nullable ItemStack item, long[] counts, int depth) {
        if (empty(item) || depth > 3) return;
        counts[0] += (long) DIAMONDS.getOrDefault(item.getType(), 0) * item.getAmount();
        counts[1] += (long) DEBRIS.getOrDefault(item.getType(), 0) * item.getAmount();
        ItemContainerContents container = item.getData(DataComponentTypes.CONTAINER);
        if (container != null) for (ItemStack inside : container.contents()) count(inside, counts, depth + 1);
        BundleContents bundle = item.getData(DataComponentTypes.BUNDLE_CONTENTS);
        if (bundle != null) for (ItemStack inside : bundle.contents()) count(inside, counts, depth + 1);
    }

    // the player's item behind a slot of this page, null for the fixed parts
    private @Nullable ItemStack source(int slot) {
        return switch (page) {
            case INVENTORY -> {
                if (slot >= 0 && slot < ARMOR_SOURCE.length) yield target.getInventory().getItem(ARMOR_SOURCE[slot]);
                if (slot == SLOT_OFFHAND) yield target.getInventory().getItem(40);
                if (slot >= STORAGE_FROM && slot <= STORAGE_UNTIL) yield target.getInventory().getItem(slot);
                if (slot >= HOTBAR_FROM && slot <= HOTBAR_UNTIL) yield target.getInventory().getItem(slot - HOTBAR_FROM);
                yield null;
            }
            case ENDER -> slot >= STORAGE_FROM && slot <= STORAGE_UNTIL ? target.getEnderChest().getItem(slot - STORAGE_FROM) : null;
            case CONTAINER -> null;
        };
    }

    private int sourceIndex(int slot) {
        return switch (page) {
            case INVENTORY -> {
                if (slot >= 0 && slot < ARMOR_SOURCE.length) yield ARMOR_SOURCE[slot];
                if (slot == SLOT_OFFHAND) yield 40;
                if (slot >= STORAGE_FROM && slot <= STORAGE_UNTIL) yield slot;
                if (slot >= HOTBAR_FROM && slot <= HOTBAR_UNTIL) yield slot - HOTBAR_FROM;
                yield -1;
            }
            case ENDER -> slot >= STORAGE_FROM && slot <= STORAGE_UNTIL ? slot - STORAGE_FROM : -1;
            case CONTAINER -> -1;
        };
    }

    private @Nullable ItemStack boxSource() {
        if (boxIndex < 0) return null;
        return boxParent == Page.ENDER ? target.getEnderChest().getItem(boxIndex) : target.getInventory().getItem(boxIndex);
    }

    // what a shulker box (or any other item that keeps a container's items) holds, slot by slot; null for anything else
    private static @Nullable List<ItemStack> boxContents(@Nullable ItemStack item) {
        if (empty(item)) return null;
        ItemContainerContents container = item.getData(DataComponentTypes.CONTAINER);
        return container == null ? null : container.contents();
    }

    private void click(@NotNull InventoryClickEvent event) {
        event.setCancelled(true);
        if (event.getClickedInventory() != inventory) return;
        if (System.currentTimeMillis() - laidOutAt < CLICK_COOLDOWN_MILLIS) return;
        int slot = event.getRawSlot();
        if (slot == SLOT_CLOSE) {
            admin.closeInventory();
            return;
        }
        if (slot == SLOT_PAGE) {
            page = switch (page) {
                case INVENTORY -> Page.ENDER;
                case ENDER -> Page.INVENTORY;
                case CONTAINER -> boxParent;
            };
            admin.playSound(admin.getLocation(), Sound.UI_BUTTON_CLICK, 0.4f, 1.2f);
            layout();
            return;
        }
        if (boxContents(source(slot)) != null) {
            boxParent = page;
            boxIndex = sourceIndex(slot);
            page = Page.CONTAINER;
            admin.playSound(admin.getLocation(), Sound.BLOCK_SHULKER_BOX_OPEN, 0.4f, 1.2f);
            layout();
        }
    }

    private static boolean empty(@Nullable ItemStack item) {
        return item == null || item.isEmpty();
    }

    /** Keeps the menu read only and stops its repaint when it is closed. */
    public static final class Guard implements Listener {

        @EventHandler
        public void onClick(InventoryClickEvent event) {
            if (event.getInventory().getHolder(false) instanceof InvseeView view) view.click(event);
        }

        @EventHandler
        public void onDrag(InventoryDragEvent event) {
            if (event.getInventory().getHolder(false) instanceof InvseeView) event.setCancelled(true);
        }

        @EventHandler
        public void onClose(InventoryCloseEvent event) {
            if (event.getInventory().getHolder(false) instanceof InvseeView view) view.stop();
        }

    }

}

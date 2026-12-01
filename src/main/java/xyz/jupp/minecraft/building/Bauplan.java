package xyz.jupp.minecraft.building;

import io.papermc.paper.datacomponent.DataComponentTypes;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.database.Database;
import xyz.jupp.minecraft.utils.Tasks;
import xyz.jupp.minecraft.utils.Text;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.zip.GZIPInputStream;

/**
 * The Bauamt's building plan: an item that knows its template. A right click on a block sets up the preview of the
 * template there ({@link PlanPreview}), a left click on a block checks the copy there ({@link PlanCheck}).
 * <p>
 * The plan used to be a map per layer. Every map takes a number from the world's map counter, and where that counter
 * lags behind the maps on disk (picture maps copied in from another world) a new map gets the number of a picture
 * and draws over it. So the plan is no map any more: it only looks like one. Old map plans in an inventory are swapped
 * for the new item.
 */
public final class Bauplan {

    private Bauplan() {}

    private static final NamespacedKey TEMPLATE = new NamespacedKey(Main.getInstance(), "bauplan");
    // a banner pattern without its pattern: no map number, no recipe takes it, no villager buys it, it does nothing
    // on a click; it only looks like a map
    private static final Material BASE = Material.FLOWER_BANNER_PATTERN;
    private static final NamespacedKey LOOK = NamespacedKey.minecraft("filled_map");


    /* the item */

    /** Main thread: the plan of a template. */
    static @NotNull ItemStack item(@NotNull Blueprint template) {
        ItemStack item = ItemStack.of(BASE);
        ItemMeta meta = item.getItemMeta();
        meta.setItemModel(LOOK);
        meta.customName(Text.of("§6Bauplan §e" + template.name()));
        meta.lore(Text.lore(List.of(
                "§7Größe: §f" + Bauamt.size(template) + " §7Blöcke",
                "§7Gedreht oder gespiegelt nachbauen zählt auch.",
                "",
                "§e» Rechtsklick auf einen Block: Vorschau dort",
                "§7   (Ecke vorne links, der Bau geht nach vorn und rechts)",
                "§e» Rechtsklick in die Luft: Vorschau aus",
                "§e» Schleichen + Rechtsklick in die Luft: spiegeln",
                "§e» Linksklick auf deinen Bau: prüfen")));
        meta.addItemFlags(ItemFlag.HIDE_ADDITIONAL_TOOLTIP);
        meta.getPersistentDataContainer().set(TEMPLATE, PersistentDataType.INTEGER, template.id());
        item.setItemMeta(meta);
        // after the meta, so writing it back cannot bring the pattern back
        item.unsetData(DataComponentTypes.PROVIDES_BANNER_PATTERNS);
        return item;
    }

    /** A building plan, also an old map one. */
    public static boolean isPlan(@Nullable ItemStack item) {
        return item != null && (item.getType() == BASE || item.getType() == Material.FILLED_MAP)
                && item.getPersistentDataContainer().has(TEMPLATE, PersistentDataType.INTEGER);
    }

    /** An old plan that is still a map. */
    static boolean isOldMap(@Nullable ItemStack item) {
        return item != null && item.getType() == Material.FILLED_MAP && isPlan(item);
    }

    /** A plan that does something: not an old map plan of a deleted template (that one is just an empty map now). */
    static boolean usable(@Nullable ItemStack item) {
        return isPlan(item) && (!isOldMap(item) || Bauamt.template(templateId(item)) != null);
    }

    /** The template id of a plan, -1 for any other item. */
    static int templateId(@NotNull ItemStack item) {
        Integer id = item.getPersistentDataContainer().get(TEMPLATE, PersistentDataType.INTEGER);
        return id == null ? -1 : id;
    }

    /** Main thread: hands the player the plan unless they already carry one of the template; false if they do. */
    static boolean give(@NotNull Player player, @NotNull Blueprint template) {
        renew(player);
        for (ItemStack item : player.getInventory().getContents()) {
            if (isPlan(item) && templateId(item) == template.id()) return false;
        }
        for (ItemStack rest : player.getInventory().addItem(item(template)).values()) {
            player.getWorld().dropItemNaturally(player.getLocation(), rest);
        }
        return true;
    }

    /**
     * Main thread, on join and before an old plan is used: every old map plan in the inventory becomes the new item
     * (one of a deleted template stays as it is, an empty map). Returns how many were swapped.
     */
    static int renew(@NotNull Player player) {
        PlayerInventory inventory = player.getInventory();
        ItemStack[] contents = inventory.getContents();
        int swapped = 0;
        for (int slot = 0; slot < contents.length; slot++) {
            if (!isOldMap(contents[slot])) continue;
            Blueprint template = Bauamt.template(templateId(contents[slot]));
            if (template == null) continue;
            inventory.setItem(slot, item(template));
            swapped++;
        }
        if (swapped > 0) {
            player.sendMessage(Main.getChatPrefix() + "§fDein §6Bauplan §fist keine Karte mehr. "
                    + "§7Rechtsklick auf einen Block zeigt den Bau dort als Vorschau, ein Linksklick auf deinen Bau, was noch fehlt.");
        }
        return swapped;
    }


    /* what the map plans left behind */

    /**
     * Blocking, in onEnable: the table of the old map plans goes. Its map numbers are logged first: a picture map
     * with one of them was drawn over by a plan (only a backup of the world's map files brings it back).
     */
    static void dropOldMaps() {
        Boolean exists = Database.queryOne("SELECT to_regclass('bauamt_maps') IS NOT NULL", row -> row.getBoolean(1));
        if (!Boolean.TRUE.equals(exists)) return;
        List<Integer> ids = Database.query("SELECT map_id FROM bauamt_maps ORDER BY map_id", row -> row.getInt(1));
        if (!ids.isEmpty()) {
            Main.getInstance().getSLF4JLogger().warn("Bauamt: the old map building plans used the map numbers {}. A picture map "
                    + "with one of these numbers was drawn over by a plan; world/data/minecraft/maps/<number>.dat from a backup brings it back.", ids);
        }
        Database.update("DROP TABLE bauamt_maps");
    }

    /**
     * In onEnable, on a worker: warns in the log when the world's map counter lags behind its map files. Then every new
     * map, also one a player makes, takes the number of an existing one and draws over it. Reads two small files.
     */
    static void checkMapCounter() {
        File folder = mapFolder();
        if (folder == null) return;
        Tasks.async(() -> {
            int highest = -1;
            File[] files = folder.listFiles((dir, name) -> name.matches("\\d{1,9}\\.dat"));
            if (files != null) {
                for (File file : files) highest = Math.max(highest, Integer.parseInt(file.getName().substring(0, file.getName().length() - 4)));
            }
            if (highest < 0) return;
            File counter = new File(folder, "last_id.dat");
            int last;
            try {
                last = counter.isFile() ? lastId(counter) : -1;
            } catch (IOException e) {
                Main.getInstance().getSLF4JLogger().warn("Could not read the map counter {}", counter, e);
                return;
            }
            if (last >= highest) return;
            Main.getInstance().getSLF4JLogger().warn("The world's map counter stands at {}, but there are maps up to number {} in {}. "
                    + "Every new map (also one a player makes) takes the number of an existing one and draws over it. "
                    + "Fix: stop the server and set data.map in last_id.dat to {} (e.g. with NBTExplorer).", last, highest, folder, highest);
        });
    }

    // 26.3 keeps the maps of all worlds in the main world's folder: <world>/data/minecraft/maps
    private static @Nullable File mapFolder() {
        File folder = Bukkit.getWorlds().getFirst().getWorldFolder();
        for (int up = 0; up < 5 && folder != null; up++, folder = folder.getParentFile()) {
            File maps = new File(folder, "data/minecraft/maps");
            if (maps.isDirectory()) return maps;
        }
        return null;
    }

    // last_id.dat is a tiny gzipped NBT compound {DataVersion, data: {map: <int>}}: the int tag named "map"
    private static int lastId(File file) throws IOException {
        byte[] bytes;
        try (InputStream in = new GZIPInputStream(new FileInputStream(file))) {
            bytes = in.readNBytes(4096);
        }
        byte[] tag = {3, 0, 3, 'm', 'a', 'p'};
        outer:
        for (int i = 0; i + tag.length + 4 <= bytes.length; i++) {
            for (int j = 0; j < tag.length; j++) {
                if (bytes[i + j] != tag[j]) continue outer;
            }
            int at = i + tag.length;
            return (bytes[at] & 0xFF) << 24 | (bytes[at + 1] & 0xFF) << 16 | (bytes[at + 2] & 0xFF) << 8 | (bytes[at + 3] & 0xFF);
        }
        throw new IOException("no map counter in " + file);
    }

}

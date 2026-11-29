package xyz.jupp.minecraft.town;

import org.bukkit.Color;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BookMeta;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.LeatherArmorMeta;
import org.bukkit.inventory.meta.PotionMeta;
import org.bukkit.inventory.meta.SuspiciousStewMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.potion.PotionType;
import org.jetbrains.annotations.Nullable;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.utils.Text;

import java.util.List;

/**
 * Builds the items of the town shops (main thread, once at startup). Everything that is not a plain vanilla stack
 * carries the marker {@code kpubmc:town}: such an item does not stack with plain ones and the shop does not buy it.
 */
final class Goods {

    private Goods() {}

    static final NamespacedKey MARK = new NamespacedKey(Main.getInstance(), "town");

    /** A plain vanilla stack: stacks with every other one, and the shop may buy it back (see {@link Offer#net()}). */
    static ItemStack plain(Material material, int amount) {
        return new ItemStack(material, amount);
    }

    /** A vanilla item under its own name, e.g. a pretzel that is bread. */
    static ItemStack named(Material material, int amount, String name, @Nullable String lore) {
        ItemStack item = new ItemStack(material, amount);
        ItemMeta meta = item.getItemMeta();
        describe(meta, name, lore);
        item.setItemMeta(meta);
        return item;
    }

    /** One effect of a drink or tincture: seconds and level (1 = I). */
    record Effect(PotionEffectType type, int seconds, int level) {
        PotionEffect potion() {
            return new PotionEffect(type, seconds * 20, level - 1);
        }
    }

    static Effect effect(PotionEffectType type, int seconds) {
        return new Effect(type, seconds, 1);
    }

    static Effect effect(PotionEffectType type, int seconds, int level) {
        return new Effect(type, seconds, level);
    }

    /** A drink or tincture: a potion with its own name, colour and effects (the client lists them in the tooltip). */
    static ItemStack brew(String name, int rgb, @Nullable String lore, Effect... effects) {
        ItemStack item = new ItemStack(Material.POTION);
        PotionMeta meta = (PotionMeta) item.getItemMeta();
        meta.setColor(Color.fromRGB(rgb));
        for (Effect effect : effects) meta.addCustomEffect(effect.potion(), true);
        describe(meta, name, lore);
        item.setItemMeta(meta);
        return item;
    }

    /** A vanilla potion (drinkable or splash) as brewed. */
    static ItemStack potion(Material bottle, PotionType type) {
        ItemStack item = new ItemStack(bottle);
        PotionMeta meta = (PotionMeta) item.getItemMeta();
        meta.setBasePotionType(type);
        meta.getPersistentDataContainer().set(MARK, PersistentDataType.BYTE, (byte) 1);
        item.setItemMeta(meta);
        return item;
    }

    /** A stew with an effect, like a suspicious stew that says what is in it. */
    static ItemStack stew(String name, @Nullable String lore, Effect effect) {
        ItemStack item = new ItemStack(Material.SUSPICIOUS_STEW);
        SuspiciousStewMeta meta = (SuspiciousStewMeta) item.getItemMeta();
        meta.addCustomEffect(effect.potion(), true);
        describe(meta, name, lore);
        item.setItemMeta(meta);
        return item;
    }

    /** A printed paper to read: a written book with its own name (not a plain item, nothing is crafted from it). */
    static ItemStack journal(String name, @Nullable String lore, String title, String author, List<String> pages) {
        ItemStack item = new ItemStack(Material.WRITTEN_BOOK);
        BookMeta meta = (BookMeta) item.getItemMeta();
        meta.setTitle(title);
        meta.setAuthor(author);
        List<net.kyori.adventure.text.Component> leaves = new java.util.ArrayList<>();
        for (String page : pages) leaves.add(net.kyori.adventure.text.Component.text(page));
        meta.pages(leaves);
        describe(meta, name, lore);
        item.setItemMeta(meta);
        return item;
    }

    /** One enchantment of a piece. */
    record Enchant(Enchantment enchantment, int level) {}

    static Enchant enchant(Enchantment enchantment, int level) {
        return new Enchant(enchantment, level);
    }

    /** A named, enchanted piece; leather takes the colour (null: the leather's own). */
    static ItemStack crafted(Material material, String name, @Nullable String lore, @Nullable Integer rgb, Enchant... enchants) {
        ItemStack item = new ItemStack(material);
        ItemMeta meta = item.getItemMeta();
        if (rgb != null && meta instanceof LeatherArmorMeta leather) leather.setColor(Color.fromRGB(rgb));
        for (Enchant enchant : enchants) meta.addEnchant(enchant.enchantment(), enchant.level(), true);
        describe(meta, name, lore);
        item.setItemMeta(meta);
        return item;
    }

    private static void describe(ItemMeta meta, String name, @Nullable String lore) {
        meta.customName(Text.of(name));
        if (lore != null) meta.lore(Text.lore(List.of("§7" + lore)));
        meta.getPersistentDataContainer().set(MARK, PersistentDataType.BYTE, (byte) 1);
    }

}

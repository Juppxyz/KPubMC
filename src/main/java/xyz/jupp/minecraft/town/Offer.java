package xyz.jupp.minecraft.town;

import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.jupp.minecraft.economy.Market;
import xyz.jupp.minecraft.economy.MarketItem;
import xyz.jupp.minecraft.economy.TaxClass;
import xyz.jupp.minecraft.economy.Taxes;

/**
 * One thing a town shop can have on a day: the item as handed out (with its amount), its price for that bundle and how
 * many bundles there are per day, for everyone together and for one player.
 * <p>
 * A plain vanilla item is worth money elsewhere: the shop (the "Händler") buys some of them back, and Nomad takes them
 * for team points. So a plain good the shop has in its catalog never costs less here than the shop asks for it right
 * now, and never less than {@link #RESALE_MARGIN} times the most the shop could ever pay for it. Both are computed
 * from the catalog at the moment of the purchase, so a changed catalog cannot open a gap. A town shop is then never a
 * cheaper source than the shop itself, only a small extra one (its daily stock). Named, enchanted or brewed items
 * are taken by neither.
 *
 * @param label     the German name for chat lines ("Leder"), without the amount
 * @param item      the bundle as handed out; never changed after the catalog was built
 * @param material  the item's material
 * @param pricedAs  the catalog good whose prices hold this offer: the material itself, or what one crafting step makes
 *                  of it (coloured wool and a white dye give white wool)
 * @param amount    pieces in the bundle
 * @param plain     a plain vanilla stack: no name, enchantment or marker, so it counts as one anywhere
 * @param price     the configured net price of the bundle
 * @param stock     bundles per day for all players together
 * @param perPlayer bundles per day for one player
 * @param tax       the tax class, null: tax free
 * @param rare      only now and then in the rotation
 * @param always    on offer every day, in front of the rotating ones (the saloon's beer)
 */
public record Offer(@NotNull String key, @NotNull String label, @NotNull ItemStack item, @NotNull Material material,
                    @NotNull Material pricedAs, int amount, boolean plain, int price, int stock, int perPlayer,
                    @Nullable TaxClass tax, boolean rare, boolean always) {

    static final double RESALE_MARGIN = 1.1;

    /** Main thread (it reads the item). */
    static Offer of(String key, String label, ItemStack item, int price, int stock, int perPlayer, @Nullable TaxClass tax, boolean rare) {
        return new Offer(key, label, item, item.getType(), item.getType(), item.getAmount(), !item.hasItemMeta(), price, stock,
                perPlayer, tax, rare, false);
    }

    /** The same offer, held to the prices of the good it can be turned into. */
    Offer pricedAs(@NotNull Material good) {
        return new Offer(key, label, item, material, good, amount, plain, price, stock, perPlayer, tax, rare, always);
    }

    /** The same offer, on the board every day. */
    Offer everyDay() {
        return new Offer(key, label, item, material, pricedAs, amount, plain, price, stock, perPlayer, tax, false, true);
    }

    /** A copy to hand out (main thread). */
    public ItemStack stack() {
        return item.clone();
    }

    /** "8× Leder" */
    public String counted() {
        return amount + "× " + label;
    }

    /** The net price of the bundle right now (any thread: the catalog cache is thread-safe). */
    public int net() {
        int net = price;
        MarketItem market = plain ? Market.get(pricedAs) : null;
        if (market == null) return net;
        if (market.sellable()) {
            long mostPerBundle = Math.round(market.basePrice() * market.sellRatio());
            net = Math.max(net, (int) Math.ceil(amount * (double) mostPerBundle * RESALE_MARGIN / market.amount() - 1e-9));
        }
        if (market.enabled()) {
            net = Math.max(net, (int) Math.ceil(amount * (double) market.buyPrice() / market.amount() - 1e-9));
        }
        return net;
    }

    public int taxOn(int net) {
        return tax == null ? 0 : Taxes.taxOn(net, tax);
    }

    public int gross() {
        int net = net();
        return net + taxOn(net);
    }

}

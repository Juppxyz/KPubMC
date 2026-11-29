package xyz.jupp.minecraft.utils;

import org.bukkit.inventory.ItemStack;
import xyz.jupp.minecraft.items.BedrockBreakerPickaxe;
import xyz.jupp.minecraft.items.CustomItemsInterface;
import xyz.jupp.minecraft.items.Flamethrower;
import xyz.jupp.minecraft.items.ForgedPapers;
import xyz.jupp.minecraft.items.GrapplingHook;
import xyz.jupp.minecraft.items.KeepInventoryItem;
import xyz.jupp.minecraft.items.PoisonBow;
import xyz.jupp.minecraft.items.TrackerCompass;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Morpheus, the black market dealer: every hour he is there with a chance of 1 in 3 and offers one item.
 * While haggling he pretends to need the minimum price + 15-55 % (in full hundreds) and opens with a higher asking
 * price; the secret price he really accepts lies up to 9 % below the pretended one (never below the minimum price).
 * A visit lasts as long as he stays (consecutive hours); a new visit starts when he comes back.
 */
public final class BlackMarketHandler {

    private static final List<CustomItemsInterface> blackMarketItems = List.of(
            new Flamethrower(),
            new PoisonBow(),
            new BedrockBreakerPickaxe(),
            new KeepInventoryItem(),
            new TrackerCompass(),
            new ForgedPapers(),
            new GrapplingHook()
    );

    private static final long HOUR_MILLIS = 3_600_000L;
    // the price he pretends to need: the minimum price plus 15-55 %, then rounded to full hundreds
    private static final double MIN_SURCHARGE_PERCENT = 15.0, MAX_SURCHARGE_PERCENT = 55.0;
    // the secret price lies up to this share below the pretended one: at least about the minimum price + 4 %, on
    // average + 19 %. No clamp to the minimum price: a known lower end is what a player could use for his guess
    private static final double SECRET_BELOW_SHARE = 1 / 11.0;

    private static final AtomicLong lastRollHour    = new AtomicLong(-1);
    private static final AtomicLong lastOpenHour    = new AtomicLong(-2);
    private static final AtomicBoolean isOpen       = new AtomicBoolean(false);
    private static final AtomicInteger currentItem  = new AtomicInteger(-1);
    private static final AtomicInteger secretPrice  = new AtomicInteger(-1);
    private static final AtomicInteger pretendPrice = new AtomicInteger(-1);
    private static final AtomicInteger askingPrice  = new AtomicInteger(-1);
    private static final AtomicInteger visit        = new AtomicInteger();
    private static final AtomicInteger offer        = new AtomicInteger();
    // the offer that was just sold (so two buyers cannot get the same item)
    private static final AtomicInteger soldOffer    = new AtomicInteger(-1);

    private BlackMarketHandler() {}

    private static boolean rollOpen() {
        return ThreadLocalRandom.current().nextInt(3) == 0;
    }

    private static void roll(long hour) {
        boolean open = rollOpen();
        if (open) {
            // he was not there in the previous hour: a new visit
            if (lastOpenHour.get() < hour - 1) visit.incrementAndGet();
            lastOpenHour.set(hour);
        }
        isOpen.set(open);
        rerollCurrentItemIndex();
    }

    private static void rerollCurrentItemIndex() {
        int idx = ThreadLocalRandom.current().nextInt(blackMarketItems.size());
        currentItem.set(idx);
        int minPrice = blackMarketItems.get(idx).getMinCost();
        /*
         * The price he pretends to need is rolled first, in full hundreds (the buy button shows it after two low
         * offers anyway). The secret price lies up to 1/11 below it, so the pretended price is the secret one plus
         * 0-10 %. How far below is one roll for every item and every price: what a player sees tells him nothing more
         * about the secret price, whether he knows the minimum prices or not.
         * Rolled the other way round (secret price first, then up to 10 % on top) most secret prices sat just above
         * their known lower end and a low pretended price left little room above that end: who knew the minimum
         * prices guessed the last offer far better than others. The top of the range needed a cap for the same reason.
         *
         * One pretended price per offer, the same for every player: rolled per talk or per counter offer, several
         * players (or second accounts) asking about the same item could take the lowest of their rolls.
         */
        int pretend = (int) (Math.round(minPrice * (1 + randomSurchargeSkewed()) / 100.0) * 100);
        pretendPrice.set(pretend);
        int secret = Math.toIntExact(Math.round(pretend * (1 - ThreadLocalRandom.current().nextDouble() * SECRET_BELOW_SHARE)));
        secretPrice.set(secret);
        // he opens 20-28 % above the price he pretends to need, in full hundreds: 20-41 % above the secret price (on
        // average 30 %), and never below what a first offer needs (secret price + 20 %)
        double markup = 1.20 + ThreadLocalRandom.current().nextDouble() * 0.08;
        askingPrice.set((int) (Math.ceil(pretend * markup / 100.0) * 100));
        offer.incrementAndGet();
    }

    public static boolean isOpen() {
        long hour = System.currentTimeMillis() / HOUR_MILLIS;
        long previous = lastRollHour.get();
        if (hour != previous && lastRollHour.compareAndSet(previous, hour)) roll(hour);
        return isOpen.get();
    }

    public static void forceReroll() {
        long hour = System.currentTimeMillis() / HOUR_MILLIS;
        // this roll counts for the running hour: the next isOpen() must not roll over it
        lastRollHour.set(hour);
        roll(hour);
    }

    /** Every item Morpheus can offer (for the admin command /customItem morpheus). */
    public static List<CustomItemsInterface> items() {
        return blackMarketItems;
    }

    public static ItemStack getCurrentBlackMarketItem() {
        int idx = currentItem.get();
        if (idx < 0) return null;
        return blackMarketItems.get(idx).getItemStack();
    }

    private static double randomPercentSkewed(double minPercent, double maxPercent, double skewPower) {
        double u = ThreadLocalRandom.current().nextDouble();
        double biased = Math.pow(u, skewPower);
        return minPercent + (maxPercent - minPercent) * biased;
    }

    private static double randomSurchargeSkewed() {
        // 15-55 % surcharge on the minimum price, skewed towards 15 %
        return randomPercentSkewed(MIN_SURCHARGE_PERCENT, MAX_SURCHARGE_PERCENT, 3.0) / 100.0;
    }

    /** The lowest price Morpheus accepts for the current item (never shown). */
    public static int getSecretPrice() {
        return secretPrice.get();
    }

    /**
     * The price Morpheus pretends to be his limit while haggling, in full hundreds: the secret price plus up to 10 %
     * (never shown as such; his counter offers stop there, see economy.Haggle).
     */
    public static int getPretendPrice() {
        return pretendPrice.get();
    }

    /** The price Morpheus opens the haggling with. */
    public static int getAskingPrice() {
        return askingPrice.get();
    }

    public static int currentVisit() {
        return visit.get();
    }

    public static int currentOffer() {
        return offer.get();
    }

    /** Main thread: reserves the current offer for one buyer; false if it was just sold. */
    public static boolean reserve(int offerId) {
        if (offerId != offer.get()) return false;
        int sold = soldOffer.get();
        return sold != offerId && soldOffer.compareAndSet(sold, offerId);
    }

    /** Releases a reservation whose payment failed. */
    public static void release(int offerId) {
        soldOffer.compareAndSet(offerId, -1);
    }

}

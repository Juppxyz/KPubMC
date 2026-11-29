package xyz.jupp.minecraft.town;

import org.bukkit.Material;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.jupp.minecraft.economy.Market;

import java.time.Duration;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/**
 * A town shop: a pool of offers and how many of them it shows per day. What is on offer on a day follows from the day
 * alone (no table, nothing to load): the pool is shuffled once per cycle and walked through, so nothing comes back
 * before the others had their turn; a rare offer replaces the last one now and then. An offer marked as always
 * there ({@link Offer#always()}) is on the board every day and takes one of the places.
 *
 * @param key   stored with the day's sales (town_stock), never change it
 * @param title behind the keeper's name in the menu title ("Bäckerei")
 * @param icon  the info item of the menu
 * @param about the lore of the info item
 */
public record Shop(@NotNull String key, @NotNull String title, @NotNull Material icon, @NotNull List<String> about,
                   int minPicks, int maxPicks, @NotNull List<Offer> offers) {

    /** In how many of a hundred days a rare offer is among the picks. */
    static final int RARE_DAYS_PERCENT = 25;

    public @Nullable Offer offer(@NotNull String offerKey) {
        for (Offer offer : offers) {
            if (offer.key().equals(offerKey)) return offer;
        }
        return null;
    }

    /** Today's offers. */
    public List<Offer> today() {
        return picks(day());
    }

    /** Today: the day changes at midnight (Market.ZONE). */
    public static LocalDate day() {
        return LocalDate.now(Market.ZONE);
    }

    /** Until the next rotation. */
    public static Duration untilRotation() {
        ZonedDateTime now = ZonedDateTime.now(Market.ZONE);
        return Duration.between(now, now.toLocalDate().plusDays(1).atStartOfDay(Market.ZONE));
    }

    /** The offers of the day, in a fixed order. Pure: the same day always gives the same picks. */
    public List<Offer> picks(@NotNull LocalDate day) {
        List<Offer> always = new ArrayList<>();
        List<Offer> common = new ArrayList<>();
        List<Offer> rare = new ArrayList<>();
        for (Offer offer : offers) (offer.always() ? always : offer.rare() ? rare : common).add(offer);
        // the places left for the rotation
        int room = maxPicks - always.size();
        if (common.isEmpty() || room <= 0) return List.copyOf(always.subList(0, Math.min(always.size(), Math.max(0, maxPicks))));

        long epochDay = day.toEpochDay();
        int perDay = Math.max(1, Math.min(room, common.size()));
        int cycleDays = Math.max(1, common.size() / perDay);
        long cycle = Math.floorDiv(epochDay, (long) cycleDays);
        int index = (int) Math.floorMod(epochDay, (long) cycleDays);
        Collections.shuffle(common, new Random(mix(key.hashCode() * 31L + cycle)));

        Random daily = new Random(mix(key.hashCode() * 131L + epochDay + 0x5DEECE66DL));
        int low = Math.max(1, Math.min(minPicks - always.size(), perDay));
        int count = low + daily.nextInt(perDay - low + 1);
        List<Offer> turn = common.subList(index * perDay, Math.min(common.size(), index * perDay + count));
        List<Offer> picks = new ArrayList<>(always);
        picks.addAll(turn);
        // the last one is always one of the rotation (at least one of them is picked), never one that is there every day
        if (!turn.isEmpty() && !rare.isEmpty() && daily.nextInt(100) < RARE_DAYS_PERCENT) {
            picks.set(picks.size() - 1, rare.get(daily.nextInt(rare.size())));
        }
        return List.copyOf(picks);
    }

    // neighbouring seeds give neighbouring first numbers in java.util.Random: spread them first
    private static long mix(long value) {
        value ^= value >>> 33;
        value *= 0xff51afd7ed558ccdL;
        value ^= value >>> 33;
        value *= 0xc4ceb9fe1a85ec53L;
        value ^= value >>> 33;
        return value;
    }

}

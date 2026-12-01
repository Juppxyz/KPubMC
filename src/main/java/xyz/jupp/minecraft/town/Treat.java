package xyz.jupp.minecraft.town;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Sound;
import org.bukkit.entity.Player;
import org.bukkit.entity.Villager;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.jupp.minecraft.Main;
import xyz.jupp.minecraft.database.Database;
import xyz.jupp.minecraft.economy.Cash;
import xyz.jupp.minecraft.economy.Treasury;
import xyz.jupp.minecraft.utils.Tasks;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * A round for a keeper after closing time: the player puts cash on the table, and the keeper tells what will be on
 * their counter tomorrow. The rotation follows from the date alone ({@link Shop#picks}), so what they tell is true;
 * it only saves the look tomorrow. Paid in notes on the main thread ({@link Cash#pay}); the amount is booked into the
 * treasury afterwards, like every fee. No language model: the sentences are the keeper's fixed tip lines.
 */
public final class Treat {

    private Treat() {}

    /** In cash: two notes of ten. */
    public static final int PRICE = 20;
    private static final double RANGE = 8;

    // whom a player treated today already: the same news twice costs nothing
    private static final Map<UUID, Set<String>> TOLD = new ConcurrentHashMap<>();
    private static long toldDay;

    /** The button under the words of a keeper who is off duty (Talk.deliver): it names the keeper, an older line stays theirs. */
    static Component button(Resident keeper) {
        return Component.text(" [einen ausgeben · " + PRICE + " Schilling bar]", NamedTextColor.GOLD)
                .clickEvent(ClickEvent.runCommand("/ausgeben " + keeper.id()))
                .hoverEvent(HoverEvent.showText(Component.text("Eine Runde für " + PRICE + " Schilling in Scheinen. Wer trinkt, plaudert:\n"
                        + "Du erfährst, was es nach dem nächsten Warenwechsel\n(0 Uhr, echte Zeit) an diesem Stand gibt.")));
    }

    /**
     * {@code /ausgeben [Bewohner]} (main thread): a round for the keeper named (the button does), else for the one the
     * player spoke with a moment ago; only if they are off duty and near.
     */
    public static void buy(@NotNull Player player, @Nullable Resident named) {
        Resident keeper = named != null ? named : Talk.lastSpokenTo(player);
        Shop shop = keeper == null ? null : Shops.get(keeper.shop());
        if (shop == null || !TownNpcs.offDuty(keeper)) {
            player.sendMessage(Main.getChatPrefix() + "§fEinen ausgeben kannst du einem Ladenbesitzer, der gerade Feierabend hat. §7Sprich ihn erst an.");
            return;
        }
        Villager villager = TownNpcs.find(keeper);
        if (villager == null || villager.getWorld() != player.getWorld()
                || villager.getLocation().distanceSquared(player.getLocation()) > RANGE * RANGE) {
            player.sendMessage(Main.getChatPrefix() + "§f" + keeper.name() + " hört dich von hier aus nicht.");
            return;
        }
        LocalDate today = Shop.day();
        if (toldDay != today.toEpochDay()) {
            TOLD.clear();
            toldDay = today.toEpochDay();
        }
        List<String> wares = new ArrayList<>();
        for (Offer offer : shop.picks(today.plusDays(1))) wares.add(offer.label());
        if (wares.isEmpty()) {
            player.sendMessage(Talk.line(keeper, "Morgen? Das weiß ich selbst noch nicht. Behalt dein Geld."));
            return;
        }
        String list = wares.size() == 1 ? wares.getFirst()
                : String.join(", ", wares.subList(0, wares.size() - 1)) + " und " + wares.getLast();
        // by shop: two keepers of one shop have the same news
        Set<String> told = TOLD.computeIfAbsent(player.getUniqueId(), key -> ConcurrentHashMap.newKeySet());
        if (told.contains(shop.key())) {
            player.sendMessage(Talk.line(keeper, "Das weißt du doch schon: " + list + ". Spar dir das Geld."));
            return;
        }
        // the change must fit: the notes are all taken and handed back in other notes, nothing may fall to the ground
        if (!Cash.changeFits(player, PRICE)) {
            player.sendMessage(Main.getChatPrefix() + "§fFür das Wechselgeld ist in deinem Inventar kein Platz. §7Mach erst einen Platz frei.");
            return;
        }
        if (!Cash.pay(player, PRICE)) {
            player.sendMessage(Talk.line(keeper, "Erst das Geld auf den Tisch, dann wird getrunken."));
            player.sendMessage(Main.getChatPrefix() + "§7Eine Runde kostet " + PRICE + " Schilling in bar. Scheine gibt es bei Basil.");
            Talk.sound(player, keeper, Sound.ENTITY_VILLAGER_NO);
            return;
        }
        told.add(shop.key());
        book(player.getUniqueId());
        List<String> lines = TownTexts.lines(keeper, TownTexts.Kind.TIP);
        String line = lines.get(ThreadLocalRandom.current().nextInt(lines.size())).replace("{wares}", list);
        player.sendMessage(Talk.line(keeper, line));
        player.sendMessage(Main.getChatPrefix() + "§7Gemeint ist der nächste echte Tag: Die Ware an den Ständen wechselt um 0 Uhr, nicht am Morgen im Spiel.");
        Talk.sound(player, keeper, Sound.ENTITY_GENERIC_DRINK);
    }

    // the notes are gone already: the amount goes into the treasury like every fee (off the main thread)
    private static void book(UUID player) {
        Tasks.asyncOrNow(() -> {
            try {
                Database.inTransaction(connection -> {
                    // paid in notes, not from the account: without the player, or Basil's statement would list it as a debit
                    Treasury.deposit(connection, Treasury.Source.FEES, PRICE, null);
                    return null;
                });
                Treasury.committed(PRICE);
            } catch (RuntimeException e) {
                Main.getInstance().getSLF4JLogger().warn("a round of {} by {} for a keeper was paid but not booked into the treasury: {}", PRICE, player, e.toString());
            }
        });
    }

}

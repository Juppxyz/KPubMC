package xyz.jupp.minecraft.economy;

import org.jetbrains.annotations.NotNull;
import xyz.jupp.minecraft.utils.BlackMarketHandler;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Haggling with Morpheus (main thread only). The item has a secret minimum price; Morpheus opens with a higher asking
 * price. He gives in step by step: the first offer needs the secret price plus 20 %, the second plus 10 %, only the
 * last one may hit the secret price itself. A lower offer gets a counter offer and costs patience. A far too low
 * offer, or running out of patience, ends the talk: Morpheus refuses to sell to this player until his next visit.
 *
 * His counter offers do not show these limits. While talking he pretends to need more than he does
 * ({@link BlackMarketHandler#getPretendPrice()}) and never names less than what he would want next at that price.
 * Bidding low twice therefore leads to the pretended price, not to the secret one: the rest is a guess, and a last
 * offer below the secret price ends the talk. (Before, his counter was his real next limit, so two low offers put
 * the secret price on the buy button without any risk.) Refusals are per player: a group can still spend one member
 * per guess, each miss costs that member the dealer until the next visit.
 */
final class Haggle {

    private Haggle() {}

    /*
     * Offers below this share of the price he pretends to need are an insult. Not of the secret price: where the
     * insult begins would tell how low the secret price is, and a second account could test that for the buyer.
     * Apart from accepting an offer, nothing Morpheus answers depends on the secret price.
     */
    static final double INSULT_SHARE = 0.7;
    static final int PATIENCE = 3;
    // percent he wants above the secret price per patience left beyond the last try (3 left: +20 %, 2: +10 %, 1: +0 %)
    static final int GIVE_IN_PERCENT = 10;

    enum Answer { DEAL, COUNTER, INSULTED, GAVE_UP }

    record Result(Answer answer, int price) {}

    record Talk(int offerId, int asking, int lastOffer, int patience) {}

    private static final Map<UUID, Talk> talks = new HashMap<>();
    private static final Map<UUID, Integer> refusedUntilVisit = new HashMap<>();

    static boolean isRefused(@NotNull UUID player) {
        Integer visit = refusedUntilVisit.get(player);
        return visit != null && visit == BlackMarketHandler.currentVisit();
    }

    /** The running talk about the current item; a new item starts a new talk (reopening the menu does not). */
    static Talk talk(@NotNull UUID player) {
        Talk talk = talks.get(player);
        int offerId = BlackMarketHandler.currentOffer();
        if (talk == null || talk.offerId() != offerId) {
            // talks about earlier items and refusals of earlier visits are over (not on quit: a reconnect must not reset them)
            int visit = BlackMarketHandler.currentVisit();
            talks.values().removeIf(old -> old.offerId() != offerId);
            refusedUntilVisit.values().removeIf(refused -> refused != visit);
            talk = new Talk(offerId, BlackMarketHandler.getAskingPrice(), 0, PATIENCE);
            talks.put(player, talk);
        }
        return talk;
    }

    static Result offer(@NotNull UUID player, int amount) {
        Talk talk = talk(player);
        int secret = BlackMarketHandler.getSecretPrice();
        if (amount >= talk.asking()) return new Result(Answer.DEAL, talk.asking());
        if (amount >= wants(secret, talk.patience())) return new Result(Answer.DEAL, amount);
        if (amount < BlackMarketHandler.getPretendPrice() * INSULT_SHARE) {
            refuse(player);
            return new Result(Answer.INSULTED, 0);
        }
        int patience = talk.patience() - 1;
        if (patience <= 0) {
            refuse(player);
            return new Result(Answer.GAVE_UP, 0);
        }
        // he comes closer, in full hundreds like the menu's steps, but never below the least he admits to for the next round
        int middle = (int) (Math.round((talk.asking() + amount) / 2.0 / 100.0) * 100);
        int asking = Math.min(talk.asking(), Math.max(counterFloor(patience), middle));
        // a safeguard only: while his prices and the offers move in full hundreds his new price is at least 100 above
        // the offer. Should the steps ever change: never "3100? Für 3100 gehört es dir." and a lost round, that is
        // a deal (the offer is then at least what he really wants next, the floor is never below that)
        if (asking <= amount) return new Result(Answer.DEAL, amount);
        talks.put(player, new Talk(talk.offerId(), asking, amount, patience));
        return new Result(Answer.COUNTER, asking);
    }

    /*
     * The lowest offer he accepts with this much patience left, rounded up to a multiple of 10 (the smallest note).
     * Whole numbers only: as a double, secret * 1.1 can land a hair above the true value (11000 * 1.1 =
     * 12100.000000000002) and rounding up then asks for a note more than the promised +10 %.
     */
    private static int wants(int secret, int patience) {
        long percent = 100 + GIVE_IN_PERCENT * (patience - 1);
        return (int) ((secret * percent + 999) / 1000 * 10);
    }

    /*
     * The lowest counter offer he names with this much patience left: what he would want if the price he pretends to
     * need were his limit, rounded up to full hundreds. Never below wants(secret, patience), the pretended price is
     * at least the secret one.
     */
    private static int counterFloor(int patience) {
        return (wants(BlackMarketHandler.getPretendPrice(), patience) + 99) / 100 * 100;
    }

    private static void refuse(UUID player) {
        talks.remove(player);
        refusedUntilVisit.put(player, BlackMarketHandler.currentVisit());
    }

    static void finish(@NotNull UUID player) {
        talks.remove(player);
    }

}

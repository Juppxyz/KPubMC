package xyz.jupp.minecraft.town;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * A language model that speaks for a villager: one request, one short answer. Blocking, called on a worker thread
 * only ({@link TownAi#ask}); an implementation never retries, a villager answers with a fixed line instead.
 */
interface Brain {

    /** At most this many tokens per answer (two short sentences and a note fit several times). */
    int MAX_TOKENS = 300;
    /** A villager who needs longer says a fixed line instead. */
    int TIMEOUT_SECONDS = 7;

    /**
     * @param inputTokens      prompt tokens billed at the full price
     * @param cachedTokens     prompt tokens read from the provider's cache (billed at a tenth)
     * @param cacheWriteTokens prompt tokens written to the cache (billed a quarter higher)
     */
    record Answer(@NotNull String text, long inputTokens, long cachedTokens, long cacheWriteTokens, long outputTokens) {}

    /** Why no answer came. */
    enum Trouble {
        /** the provider declined to answer this request: nothing is wrong with the setup, but the request is billed */
        REFUSED,
        /** the provider rejected this request as malformed: its content, or a setting the model does not take */
        REJECTED,
        /** asking again cannot work: wrong key, unknown model, no credit */
        FATAL,
        /** too many requests or an overloaded provider: later it works again */
        LIMITED,
        /** a timeout, a network or server error */
        FAILED
    }

    final class BrainException extends Exception {

        private final Trouble trouble;
        private final @Nullable Answer billed;

        BrainException(@NotNull Trouble trouble, @NotNull String message) {
            this(trouble, message, null);
        }

        /** @param billed what the provider charges for the request although no answer came (the text is empty) */
        BrainException(@NotNull Trouble trouble, @NotNull String message, @Nullable Answer billed) {
            super(message);
            this.trouble = trouble;
            this.billed = billed;
        }

        Trouble trouble() {
            return trouble;
        }

        @Nullable Answer billed() {
            return billed;
        }
    }

    /**
     * @param shared  what every villager knows and has to follow; the same text for all, so the provider can cache it
     * @param persona who this villager is
     * @param user    this moment: the player, what the villager remembers, what was said
     */
    @NotNull Answer reply(@NotNull String shared, @NotNull String persona, @NotNull String user) throws BrainException;

    void close();

}

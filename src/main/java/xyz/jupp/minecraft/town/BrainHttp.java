package xyz.jupp.minecraft.town;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * What both providers need to send one JSON request with the JDK's own HTTP client (no library in the plugin jar):
 * the client, a request with a deadline for the whole exchange, and lenient reading of the answer.
 */
final class BrainHttp {

    private BrainHttp() {}

    private static final Gson GSON = new Gson();

    static HttpClient client() {
        return HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();
    }

    /** A POST of the JSON body; the caller adds the provider's own headers. */
    static HttpRequest.Builder post(@NotNull URI endpoint, @NotNull JsonObject body) {
        return HttpRequest.newBuilder(endpoint)
                .timeout(Duration.ofSeconds(Brain.TIMEOUT_SECONDS))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(body)));
    }

    /**
     * Blocking: the answer, whatever its status. The request's own timeout only runs until the answer's first line;
     * the wait here bounds the whole exchange, so a connection that dies in the middle of the answer cannot hold a
     * worker forever.
     */
    static HttpResponse<String> send(@NotNull HttpClient http, @NotNull HttpRequest request) throws Brain.BrainException {
        CompletableFuture<HttpResponse<String>> exchange = http.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        try {
            return exchange.get(Brain.TIMEOUT_SECONDS + 1, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            exchange.cancel(true);
            throw new Brain.BrainException(Brain.Trouble.FAILED, "no answer within " + (Brain.TIMEOUT_SECONDS + 1) + " s");
        } catch (ExecutionException e) {
            throw new Brain.BrainException(Brain.Trouble.FAILED, String.valueOf(e.getCause()));
        } catch (InterruptedException e) {
            exchange.cancel(true);
            Thread.currentThread().interrupt();
            throw new Brain.BrainException(Brain.Trouble.FAILED, "interrupted");
        }
    }

    /** "Provider HTTP 429: ..." with the start of the error body (it never contains the key). */
    static String failure(@NotNull String provider, @NotNull HttpResponse<String> response) {
        String body = response.body() == null ? "" : response.body();
        return provider + " HTTP " + response.statusCode() + ": " + body.substring(0, Math.min(200, body.length()));
    }

    static boolean present(@Nullable JsonElement element) {
        return element != null && !element.isJsonNull();
    }

    /** The number under the key, 0 if it is missing or null. */
    static long number(@NotNull JsonObject json, @NotNull String key) {
        JsonElement element = json.get(key);
        return present(element) && element.isJsonPrimitive() ? element.getAsLong() : 0;
    }

    /** The object under the key, an empty one if it is missing. */
    static JsonObject object(@NotNull JsonObject json, @NotNull String key) {
        JsonElement element = json.get(key);
        return present(element) && element.isJsonObject() ? element.getAsJsonObject() : new JsonObject();
    }

    /** The text under the key, "" if it is missing or null. */
    static String text(@NotNull JsonObject json, @NotNull String key) {
        JsonElement element = json.get(key);
        return present(element) && element.isJsonPrimitive() ? element.getAsString() : "";
    }

}

package xyz.jupp.minecraft.town;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

/**
 * OpenAI through its Chat Completions endpoint, the way the daily market review (economy/MarketReview) already talks
 * to it. Built for the small model of the current generation (gpt-6-luna): reasoning off, a short answer.
 * The provider caches long prompt beginnings on its own; the cached share is not counted off here, so the cost this
 * class reports is a little too high rather than too low.
 */
final class OpenAiBrain implements Brain {

    private final HttpClient http = BrainHttp.client();
    private final URI endpoint;
    private final String apiKey;
    private final String model;
    private final String reasoning;

    /** @param reasoning the model's reasoning effort ("none" turns it off), empty: not sent at all */
    OpenAiBrain(@NotNull String apiKey, @NotNull String model, @Nullable String baseUrl, @NotNull String reasoning) {
        String base = baseUrl == null ? "https://api.openai.com/v1" : baseUrl.replaceAll("/+$", "");
        this.endpoint = URI.create(base + "/chat/completions");
        this.apiKey = apiKey;
        this.model = model;
        this.reasoning = reasoning;
    }

    @Override
    public @NotNull Answer reply(@NotNull String shared, @NotNull String persona, @NotNull String user) throws BrainException {
        JsonObject body = new JsonObject();
        body.addProperty("model", model);
        JsonArray messages = new JsonArray();
        messages.add(message("system", shared + "\n\n" + persona));
        messages.add(message("user", user));
        body.add("messages", messages);
        body.addProperty("max_completion_tokens", MAX_TOKENS);
        if (!reasoning.isBlank()) body.addProperty("reasoning_effort", reasoning);

        HttpRequest request = BrainHttp.post(endpoint, body)
                .header("Authorization", "Bearer " + apiKey)
                .build();
        HttpResponse<String> response = BrainHttp.send(http, request);

        int status = response.statusCode();
        if (status != 200) {
            String failure = BrainHttp.failure("OpenAI", response);
            // a 400 can be this one request's content, not only a wrong setting
            if (status == 400) throw new BrainException(Trouble.REJECTED, failure);
            // a used-up quota answers with 429 too, and waiting does not refill it
            if (status == 401 || status == 403 || status == 404 || failure.contains("insufficient_quota")) {
                throw new BrainException(Trouble.FATAL, failure);
            }
            throw new BrainException(status == 429 ? Trouble.LIMITED : Trouble.FAILED, failure);
        }
        try {
            JsonObject json = JsonParser.parseString(response.body()).getAsJsonObject();
            JsonObject message = json.getAsJsonArray("choices").get(0).getAsJsonObject().getAsJsonObject("message");
            JsonObject usage = BrainHttp.object(json, "usage");
            long input = BrainHttp.number(usage, "prompt_tokens");
            long output = BrainHttp.number(usage, "completion_tokens");
            // declined, but billed like any answer
            if (BrainHttp.present(message.get("refusal"))) {
                throw new BrainException(Trouble.REFUSED, "declined by the model", new Answer("", input, 0, 0, output));
            }
            return new Answer(BrainHttp.text(message, "content"), input, 0, 0, output);
        } catch (RuntimeException e) {
            throw new BrainException(Trouble.FAILED, "unexpected answer: " + e);
        }
    }

    private static JsonObject message(String role, String content) {
        JsonObject message = new JsonObject();
        message.addProperty("role", role);
        message.addProperty("content", content);
        return message;
    }

    // not close(): that waits for running requests, and this is called on the main thread when the server stops
    @Override
    public void close() {
        http.shutdownNow();
    }

}

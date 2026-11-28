package xyz.jupp.minecraft.town;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

/**
 * Claude through the Messages API, as a plain HTTP request (the owner chose this over the official SDK, which would
 * add 57 MB to the plugin jar). Built for Claude Haiku 5.5, the fast and cheap model: thinking off and low effort (a
 * two-sentence remark needs no reasoning, and a thinking model would spend the small token limit before it says
 * anything), no sampling parameters (the model rejects them), and the shared part of the prompt marked for the prompt
 * cache. No retries and no fallback model: a villager who gets no answer says a fixed line.
 */
final class AnthropicBrain implements Brain {

    private static final String API_VERSION = "2026-10-21";

    private final HttpClient http = BrainHttp.client();
    private final URI endpoint;
    private final String apiKey;
    private final String model;
    // models from before effort levels (Claude Haiku 4.5 and older) reject the effort setting and think only on request
    private final boolean effortLevels;

    AnthropicBrain(@NotNull String apiKey, @NotNull String model, @Nullable String baseUrl) {
        String base = baseUrl == null ? "https://api.anthropic.com" : baseUrl.replaceAll("/+$", "");
        this.endpoint = URI.create(base + "/v1/messages");
        this.apiKey = apiKey;
        this.model = model;
        this.effortLevels = !model.startsWith("claude-haiku-4") && !model.startsWith("claude-3");
    }

    @Override
    public @NotNull Answer reply(@NotNull String shared, @NotNull String persona, @NotNull String user) throws BrainException {
        JsonObject body = new JsonObject();
        body.addProperty("model", model);
        body.addProperty("max_tokens", MAX_TOKENS);
        if (effortLevels) {
            JsonObject thinking = new JsonObject();
            thinking.addProperty("type", "disabled");
            body.add("thinking", thinking);
            JsonObject output = new JsonObject();
            output.addProperty("effort", "low");
            body.add("output_config", output);
        }
        // the shared block first and marked: everything up to the mark is read from the cache on the next request
        JsonObject cached = text(shared);
        JsonObject ephemeral = new JsonObject();
        ephemeral.addProperty("type", "ephemeral");
        cached.add("cache_control", ephemeral);
        JsonArray system = new JsonArray();
        system.add(cached);
        system.add(text(persona));
        body.add("system", system);
        JsonObject message = new JsonObject();
        message.addProperty("role", "user");
        message.addProperty("content", user);
        JsonArray messages = new JsonArray();
        messages.add(message);
        body.add("messages", messages);

        HttpRequest request = BrainHttp.post(endpoint, body)
                .header("x-api-key", apiKey)
                .header("anthropic-version", API_VERSION)
                .build();
        HttpResponse<String> response = BrainHttp.send(http, request);

        int status = response.statusCode();
        if (status != 200) {
            String failure = BrainHttp.failure("Anthropic", response);
            // a 400 can be this one request's content, not only a wrong setting
            if (status == 400) throw new BrainException(Trouble.REJECTED, failure);
            // wrong key, no access, unknown model, no credit
            if (status == 401 || status == 402 || status == 403 || status == 404) throw new BrainException(Trouble.FATAL, failure);
            // too many requests, or the API is overloaded
            throw new BrainException(status == 429 || status == 529 ? Trouble.LIMITED : Trouble.FAILED, failure);
        }
        try {
            JsonObject json = JsonParser.parseString(response.body()).getAsJsonObject();
            JsonObject usage = BrainHttp.object(json, "usage");
            // input_tokens does not include what was read from or written to the cache
            long input = BrainHttp.number(usage, "input_tokens");
            long cacheRead = BrainHttp.number(usage, "cache_read_input_tokens");
            long cacheWritten = BrainHttp.number(usage, "cache_creation_input_tokens");
            long output = BrainHttp.number(usage, "output_tokens");
            // a declined request is a normal answer with its own stop reason: no text worth showing, but a bill
            if ("refusal".equals(BrainHttp.text(json, "stop_reason"))) {
                throw new BrainException(Trouble.REFUSED, "declined by the model's safeguards",
                        new Answer("", input, cacheRead, cacheWritten, output));
            }
            // the answer is a list of blocks; only the text ones are spoken
            StringBuilder text = new StringBuilder();
            JsonElement content = json.get("content");
            if (BrainHttp.present(content) && content.isJsonArray()) {
                for (JsonElement element : content.getAsJsonArray()) {
                    if (!element.isJsonObject()) continue;
                    JsonObject block = element.getAsJsonObject();
                    if ("text".equals(BrainHttp.text(block, "type"))) text.append(BrainHttp.text(block, "text"));
                }
            }
            return new Answer(text.toString(), input, cacheRead, cacheWritten, output);
        } catch (RuntimeException e) {
            throw new BrainException(Trouble.FAILED, "unexpected answer: " + e);
        }
    }

    private static JsonObject text(String text) {
        JsonObject block = new JsonObject();
        block.addProperty("type", "text");
        block.addProperty("text", text);
        return block;
    }

    // not close(): that waits for running requests, and this is called on the main thread when the server stops
    @Override
    public void close() {
        http.shutdownNow();
    }

}

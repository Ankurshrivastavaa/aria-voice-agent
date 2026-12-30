package com.aura.aria;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Real AI models, via Groq's OpenAI-compatible API (free tier):
 *
 *   Listening  -> Whisper (whisper-large-v3-turbo). Far better than browser
 *                 speech recognition for Indian accents, Hindi and Hinglish.
 *   Brain      -> Llama (8B Instant by default for speed; set GROQ_CHAT_MODEL=llama-3.3-70b-versatile for maximum accuracy) with tool calling. Understands free-form
 *                 phrasing in all three languages.
 *
 * The key lives only in the server environment (GROQ_API_KEY) or a local
 * .env file — never in browser code, never in the repo. Without a key the
 * app still runs on the deterministic Java engine + browser recognition,
 * so the demo never hard-fails; with a key it upgrades itself.
 *
 * Crucially, the model does not get to break policy: it can only act
 * through the same three tools, and OrderStore still refuses invalid
 * cancellations and unverified lookups in code.
 */
class AiClient { // non-final so tests can fake the model

    record ToolCall(String id, String name, String argumentsJson) {
    }

    record ChatResult(String content, List<ToolCall> toolCalls, String rawAssistantJson) {
    }

    private final String apiKey;
    private final String baseUrl;
    private final String chatModel;
    private final String sttModel;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .proxy(HttpClient.Builder.NO_PROXY)
            .build();

    AiClient(String apiKey, String baseUrl, String chatModel, String sttModel) {
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.baseUrl = baseUrl;
        this.chatModel = chatModel;
        this.sttModel = sttModel;
    }

    /** Environment variable or .env value (used for VAPI_PUBLIC_KEY etc.). */
    static String envValue(String name) {
        return loadEnv().getOrDefault(name, "");
    }

    private static Map<String, String> loadEnv() {
        Map<String, String> env = new HashMap<>(System.getenv());
        // A local .env file (gitignored) is the easiest setup on Windows:
        //   GROQ_API_KEY=gsk_...
        try {
            Path dotenv = Path.of(".env");
            if (Files.exists(dotenv)) {
                // PowerShell's Set-Content writes UTF-16 by default; accept
                // UTF-16 (either BOM), UTF-8 BOM, and plain UTF-8.
                byte[] raw = Files.readAllBytes(dotenv);
                java.nio.charset.Charset charset = StandardCharsets.UTF_8;
                int offset = 0;
                if (raw.length >= 2 && (raw[0] & 0xFF) == 0xFF && (raw[1] & 0xFF) == 0xFE) {
                    charset = StandardCharsets.UTF_16LE;
                    offset = 2;
                } else if (raw.length >= 2 && (raw[0] & 0xFF) == 0xFE && (raw[1] & 0xFF) == 0xFF) {
                    charset = StandardCharsets.UTF_16BE;
                    offset = 2;
                } else if (raw.length >= 3 && (raw[0] & 0xFF) == 0xEF
                        && (raw[1] & 0xFF) == 0xBB && (raw[2] & 0xFF) == 0xBF) {
                    offset = 3;
                }
                String content = new String(raw, offset, raw.length - offset, charset);
                for (String line : content.split("\\R")) {
                    String trimmed = line.trim();
                    int eq = trimmed.indexOf('=');
                    if (eq < 0 && trimmed.startsWith("gsk_")) {
                        // Tolerate a bare key with no GROQ_API_KEY= prefix.
                        env.putIfAbsent("GROQ_API_KEY", trimmed);
                    } else if (eq > 0 && !trimmed.startsWith("#")) {
                        env.putIfAbsent(trimmed.substring(0, eq).trim(),
                                trimmed.substring(eq + 1).trim());
                    }
                }
            }
        } catch (IOException ignored) {
            // Environment variables still work.
        }
        return env;
    }

    static AiClient fromEnvironment() {
        Map<String, String> env = loadEnv();
        return new AiClient(
                env.getOrDefault("GROQ_API_KEY", ""),
                env.getOrDefault("GROQ_BASE_URL", "https://api.groq.com/openai/v1"),
                env.getOrDefault("GROQ_CHAT_MODEL", "llama-3.1-8b-instant"),
                env.getOrDefault("GROQ_STT_MODEL", "whisper-large-v3-turbo"));
    }

    boolean enabled() {
        return !apiKey.isBlank();
    }

    String chatModel() {
        return chatModel;
    }

    String sttModel() {
        return sttModel;
    }

    // ------------------------------------------------------------- Whisper

    /** Transcribes one recorded utterance (webm/opus from the browser). */
    String transcribe(byte[] audio, String contentType) throws IOException, InterruptedException {
        String boundary = "----aria" + UUID.randomUUID();
        String extension = contentType != null && contentType.contains("mp4") ? "mp4"
                : contentType != null && contentType.contains("ogg") ? "ogg" : "webm";
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeField(body, boundary, "model", sttModel);
        writeField(body, boundary, "response_format", "json");
        // A domain prompt measurably improves names, order IDs and Hinglish.
        writeField(body, boundary, "prompt",
                "Aura Skincare customer support call in English, Hindi or Hinglish. "
                        + "Order IDs like ORD-101, ORD-103. Words: cancel, refund, return, "
                        + "delivery, phone number, mera order kahan hai.");
        body.write(("--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"speech."
                + extension + "\"\r\n"
                + "Content-Type: " + (contentType == null ? "audio/webm" : contentType)
                + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        body.write(audio);
        body.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/audio/transcriptions"))
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()))
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IOException("Whisper API " + response.statusCode() + ": "
                    + snippet(response.body()));
        }
        return Json.str(Json.parseObject(response.body()), "text", "").trim();
    }

    private void writeField(ByteArrayOutputStream body, String boundary,
                            String name, String value) throws IOException {
        body.write(("--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"" + name + "\"\r\n\r\n"
                + value + "\r\n").getBytes(StandardCharsets.UTF_8));
    }

    // ---------------------------------------------------------------- Llama

    private static final String TOOLS_JSON = """
            [
              {"type":"function","function":{
                "name":"get_order_details",
                "description":"Look up an order. Requires the order ID and the last 4 digits of the customer's phone. Returns nothing if they do not match.",
                "parameters":{"type":"object","properties":{
                  "order_id":{"type":"string","description":"e.g. ORD-103"},
                  "phone_last4":{"type":"string","description":"last 4 phone digits"}},
                  "required":["order_id","phone_last4"]}}},
              {"type":"function","function":{
                "name":"cancel_order",
                "description":"Cancel an order. Only works while the order is Processing; the system refuses otherwise. The customer must confirm first.",
                "parameters":{"type":"object","properties":{
                  "order_id":{"type":"string"},
                  "phone_last4":{"type":"string"}},
                  "required":["order_id","phone_last4"]}}},
              {"type":"function","function":{
                "name":"transfer_to_human",
                "description":"Hand the call to a human colleague with context. Use for damaged/defective items, when the customer asks for a human, or when policy does not cover the question.",
                "parameters":{"type":"object","properties":{
                  "reason":{"type":"string"}},
                  "required":["reason"]}}}
            ]""";

    /**
     * One chat completion with tool calling. {@code messageJsonList} holds
     * raw JSON message objects (system/user/assistant/tool) in order.
     */
    ChatResult chat(List<String> messageJsonList) throws IOException, InterruptedException {
        String body = "{"
                + "\"model\":" + Json.quote(chatModel)
                + ",\"temperature\":0.3"
                + ",\"max_tokens\":200"
                + ",\"messages\":[" + String.join(",", messageJsonList) + "]"
                + ",\"tools\":" + TOOLS_JSON
                + ",\"tool_choice\":\"auto\""
                + "}";
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/chat/completions"))
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IOException("Chat API " + response.statusCode() + ": "
                    + snippet(response.body()));
        }
        Map<String, Object> parsed = Json.parseObject(response.body());
        Object choices = parsed.get("choices");
        if (!(choices instanceof List<?> list) || list.isEmpty()
                || !(list.get(0) instanceof Map<?, ?> choice)
                || !(choice.get("message") instanceof Map<?, ?> message)) {
            throw new IOException("Chat API returned no message");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> messageMap = (Map<String, Object>) message;
        String content = Json.str(messageMap, "content", "");
        List<ToolCall> toolCalls = new ArrayList<>();
        if (messageMap.get("tool_calls") instanceof List<?> calls) {
            for (Object call : calls) {
                if (call instanceof Map<?, ?> callMap
                        && callMap.get("function") instanceof Map<?, ?> fn) {
                    toolCalls.add(new ToolCall(
                            String.valueOf(callMap.get("id")),
                            String.valueOf(fn.get("name")),
                            String.valueOf(fn.get("arguments"))));
                }
            }
        }
        return new ChatResult(content, toolCalls, Json.stringify(messageMap));
    }


    /**
     * Streaming chat: tokens arrive as the model generates them, so Aria
     * can start speaking the first sentence while the rest is still being
     * written — the core trick behind Vapi-style response speed.
     * Tool-call deltas are assembled and returned like {@link #chat}.
     */
    ChatResult chatStream(List<String> messageJsonList, Consumer<String> onToken)
            throws IOException, InterruptedException {
        String body = "{"
                + "\"model\":" + Json.quote(chatModel)
                + ",\"temperature\":0.3"
                + ",\"max_tokens\":200"
                + ",\"stream\":true"
                + ",\"messages\":[" + String.join(",", messageJsonList) + "]"
                + ",\"tools\":" + TOOLS_JSON
                + ",\"tool_choice\":\"auto\""
                + "}";
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/chat/completions"))
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        HttpResponse<java.util.stream.Stream<String>> response =
                http.send(request, HttpResponse.BodyHandlers.ofLines());
        if (response.statusCode() != 200) {
            String error = response.body().reduce("", (a, b) -> a + b);
            throw new IOException("Chat API " + response.statusCode() + ": " + snippet(error));
        }
        StringBuilder content = new StringBuilder();
        Map<Integer, String[]> toolParts = new TreeMap<>(); // index -> [id, name, args]
        try (java.util.stream.Stream<String> lines = response.body()) {
            for (String line : (Iterable<String>) lines::iterator) {
                if (!line.startsWith("data:")) {
                    continue;
                }
                String data = line.substring(5).trim();
                if (data.equals("[DONE]")) {
                    break;
                }
                Map<String, Object> parsed = Json.parseObject(data);
                if (!(parsed.get("choices") instanceof List<?> choices) || choices.isEmpty()
                        || !(choices.get(0) instanceof Map<?, ?> choice)
                        || !(choice.get("delta") instanceof Map<?, ?> delta)) {
                    continue;
                }
                if (delta.get("content") instanceof String token && !token.isEmpty()) {
                    content.append(token);
                    onToken.accept(token);
                }
                if (delta.get("tool_calls") instanceof List<?> calls) {
                    for (Object call : calls) {
                        if (!(call instanceof Map<?, ?> callMap)) {
                            continue;
                        }
                        int index = callMap.get("index") instanceof Number n
                                ? n.intValue() : toolParts.size();
                        String[] parts = toolParts.computeIfAbsent(index,
                                k -> new String[]{"", "", ""});
                        if (callMap.get("id") instanceof String id && !id.isBlank()) {
                            parts[0] = id;
                        }
                        if (callMap.get("function") instanceof Map<?, ?> fn) {
                            if (fn.get("name") instanceof String name && !name.isBlank()) {
                                parts[1] = name;
                            }
                            if (fn.get("arguments") instanceof String args) {
                                parts[2] += args;
                            }
                        }
                    }
                }
            }
        }
        List<ToolCall> toolCalls = new ArrayList<>();
        StringBuilder rawTools = new StringBuilder();
        for (String[] parts : toolParts.values()) {
            toolCalls.add(new ToolCall(parts[0], parts[1], parts[2]));
            if (rawTools.length() > 0) {
                rawTools.append(",");
            }
            rawTools.append("{\"id\":").append(Json.quote(parts[0]))
                    .append(",\"type\":\"function\",\"function\":{\"name\":")
                    .append(Json.quote(parts[1])).append(",\"arguments\":")
                    .append(Json.quote(parts[2])).append("}}");
        }
        String rawAssistant = "{\"role\":\"assistant\",\"content\":"
                + (content.length() == 0 ? "null" : Json.quote(content.toString()))
                + (toolCalls.isEmpty() ? "" : ",\"tool_calls\":[" + rawTools + "]")
                + "}";
        return new ChatResult(content.toString(), toolCalls, rawAssistant);
    }

    private String snippet(String body) {
        if (body == null) {
            return "";
        }
        return body.length() > 240 ? body.substring(0, 240) : body;
    }
}

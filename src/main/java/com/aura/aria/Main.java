package com.aura.aria;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

/**
 * Entry point and HTTP layer.
 *
 * Uses the JDK's built-in HTTP server, so the whole app is one Java program
 * with zero dependencies: {@code java -jar aria.jar} (or ./run.sh) is the
 * entire deployment. The browser does speech-to-text and text-to-speech
 * through the Web Speech API; this server owns policy, tools and records.
 *
 * API:
 *   POST /api/call/start     {settings}                  -> greeting
 *   POST /api/call/message   {call_id, text, settings}   -> Aria's reply
 *   POST /api/call/end       {call_id}                   -> structured record
 *   GET  /api/orders                                     -> demo orders (test helper)
 *   POST /api/orders/reset                               -> restore demo data
 *   GET  /api/calls                                      -> call history
 *   GET  /api/dashboard                                  -> manager aggregates
 *   GET  /api/health                                     -> {"status":"ok"}
 */
public final class Main {

    private final OrderStore orders = new OrderStore();
    private final AiClient ai = AiClient.fromEnvironment();
    private final AriaEngine engine = new AriaEngine(orders, ai);

    public static void main(String[] args) throws IOException {
        int port = port();
        Main app = new Main();
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/api/", app::handleApi);
        server.createContext("/", app::handleStatic);
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();
        System.out.println("Aria is listening on http://localhost:" + port);
        System.out.println(app.ai.enabled()
                ? "AI mode ON: Whisper (" + app.ai.sttModel() + ") + "
                        + app.ai.chatModel() + " via Groq"
                : "AI mode OFF: set GROQ_API_KEY (env or .env file) for Whisper + Llama. "
                        + "Running on built-in engine + browser voice.");
    }

    private static int port() {
        String env = System.getenv("PORT");
        try {
            return env == null ? 8080 : Integer.parseInt(env);
        } catch (NumberFormatException e) {
            return 8080;
        }
    }

    // ------------------------------------------------------------------ API

    private void handleApi(HttpExchange exchange) throws IOException {
        long started = System.nanoTime();
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        try {
            byte[] rawBody = exchange.getRequestBody().readAllBytes();
            String body = new String(rawBody, StandardCharsets.UTF_8);
            Map<String, Object> json = Json.parseObject(body);

            switch (path) {
                case "/api/health" -> sendJson(exchange, 200,
                        "{\"status\":\"ok\",\"ai_enabled\":" + ai.enabled() + "}");
                case "/api/config" -> sendJson(exchange, 200, "{"
                        + "\"ai_enabled\":" + ai.enabled()
                        + ",\"stt_model\":" + Json.quote(ai.enabled() ? ai.sttModel() : "browser")
                        + ",\"chat_model\":" + Json.quote(ai.enabled() ? ai.chatModel() : "built-in")
                        + ",\"vapi_enabled\":" + !AiClient.envValue("VAPI_PUBLIC_KEY").isBlank()
                        + "}");
                case "/api/transcribe" -> {
                    if (!ai.enabled()) {
                        sendJson(exchange, 501, "{\"error\":\"AI transcription is not "
                                + "configured. Set GROQ_API_KEY and restart.\"}");
                    } else if (rawBody.length < 1000) {
                        sendJson(exchange, 200, "{\"text\":\"\"}");
                    } else {
                        String contentType = exchange.getRequestHeaders()
                                .getFirst("Content-Type");
                        String text = ai.transcribe(rawBody, contentType);
                        sendJson(exchange, 200,
                                "{\"text\":" + Json.quote(text) + "}");
                    }
                }
                case "/api/call/start" -> {
                    AriaEngine.Settings settings = AriaEngine.Settings.from(json);
                    AriaEngine.Session session = engine.startCall(settings);
                    String greeting = engine.greeting(session);
                    sendJson(exchange, 200, "{"
                            + "\"call_id\":" + Json.quote(session.id)
                            + ",\"reply\":" + Json.quote(greeting)
                            + ",\"language\":" + Json.quote(session.language.label)
                            + ",\"server_latency_ms\":" + elapsedMs(started)
                            + "}");
                }
                case "/api/call/message" -> {
                    AriaEngine.Settings settings = AriaEngine.Settings.from(json);
                    AriaEngine.Reply reply = engine.handle(
                            Json.str(json, "call_id", ""),
                            Json.str(json, "text", ""),
                            settings);
                    StringBuilder tools = new StringBuilder();
                    for (String tool : reply.toolsThisTurn()) {
                        if (tools.length() > 0) {
                            tools.append(",");
                        }
                        tools.append(Json.quote(tool));
                    }
                    sendJson(exchange, 200, "{"
                            + "\"reply\":" + Json.quote(reply.text())
                            + ",\"language\":" + Json.quote(reply.language().label)
                            + ",\"intent\":" + Json.quote(reply.intent())
                            + ",\"tools_used\":[" + tools + "]"
                            + ",\"handoff\":" + (reply.handoff() == null
                                    ? "null" : reply.handoff().toJson())
                            + ",\"end_call\":" + reply.endCall()
                            + ",\"verified_order\":" + (reply.verifiedOrderJson() == null
                                    ? "null" : reply.verifiedOrderJson())
                            + ",\"server_latency_ms\":" + elapsedMs(started)
                            + "}");
                }

                case "/api/call/message-stream" -> {
                    // Server-sent events: "sentence" events as Aria's reply is
                    // generated (browser starts speaking immediately), then a
                    // "final" event with the complete reply metadata.
                    AriaEngine.Settings settings = AriaEngine.Settings.from(json);
                    exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                    exchange.getResponseHeaders().set("Cache-Control", "no-cache");
                    exchange.sendResponseHeaders(200, 0);
                    try {
                        AriaEngine.Reply reply = engine.handleStream(
                                Json.str(json, "call_id", ""),
                                Json.str(json, "text", ""),
                                settings,
                                sentence -> {
                                    try {
                                        writeEvent(exchange, "sentence",
                                                "{\"text\":" + Json.quote(sentence) + "}");
                                    } catch (IOException ignored) {
                                        // Browser went away; final event will fail too.
                                    }
                                });
                        writeEvent(exchange, "final", replyJson(reply, started));
                    } catch (Exception e) {
                        writeEvent(exchange, "error",
                                "{\"error\":" + Json.quote(String.valueOf(e.getMessage())) + "}");
                    }
                    exchange.close();
                }

                case "/api/vapi/assistant" -> {
                    // Everything the browser needs to start a Vapi web call:
                    // public key (safe in browser), system prompt built from
                    // the manager's current settings, and the greeting.
                    AriaEngine.Settings settings = AriaEngine.Settings.from(json);
                    sendJson(exchange, 200, "{"
                            + "\"public_key\":" + Json.quote(AiClient.envValue("VAPI_PUBLIC_KEY"))
                            + ",\"assistant_id\":" + Json.quote(
                                    AiClient.envValue("VAPI_ASSISTANT_ID").isBlank()
                                            ? "41f633f3-9564-4609-8e7f-512add7932b5"
                                            : AiClient.envValue("VAPI_ASSISTANT_ID"))
                            + ",\"system_prompt\":" + Json.quote(engine.vapiSystemPrompt(settings))
                            + ",\"first_message\":\"Hi, I'm Aria from Aura Skincare. "
                            + "How can I help you today?\""
                            + "}");
                }
                case "/api/vapi/tools" -> {
                    // Vapi server webhook: tool-calls land here so order
                    // verification and cancellation rules stay enforced in
                    // Java even though voice runs on Vapi's pipeline.
                    String callId = queryParam(exchange.getRequestURI().getRawQuery(), "call_id");
                    Map<String, Object> message = Json.obj(json, "message");
                    if (callId == null || callId.isBlank()) {
                        Map<String, Object> call = Json.obj(message, "call");
                        Object id = call.get("id");
                        if (id != null) {
                            callId = String.valueOf(id);
                        }
                    }
                    StringBuilder results = new StringBuilder();
                    if (message.get("toolCallList") instanceof List<?> toolCalls) {
                        for (Object item : toolCalls) {
                            if (!(item instanceof Map<?, ?> toolCall)) {
                                continue;
                            }
                            String toolCallId = String.valueOf(toolCall.get("id"));
                            String name = "";
                            String arguments = "{}";
                            if (toolCall.get("function") instanceof Map<?, ?> fn) {
                                name = String.valueOf(fn.get("name"));
                                Object args = fn.get("arguments");
                                arguments = args instanceof String text
                                        ? text : Json.stringify(args);
                            }
                            String result = engine.vapiTool(callId, name, arguments);
                            if (results.length() > 0) {
                                results.append(",");
                            }
                            results.append("{\"toolCallId\":").append(Json.quote(toolCallId))
                                    .append(",\"result\":").append(Json.quote(result))
                                    .append("}");
                        }
                    }
                    sendJson(exchange, 200, "{\"results\":[" + results + "]}");
                }
                case "/api/vapi/line" -> {
                    engine.recordExternalLine(Json.str(json, "call_id", ""),
                            Json.str(json, "speaker", "Customer"),
                            Json.str(json, "text", ""));
                    sendJson(exchange, 200, "{\"ok\":true}");
                }
                case "/api/call/end" -> sendJson(exchange, 200,
                        engine.endCall(Json.str(json, "call_id", "")));
                case "/api/orders" -> {
                    StringBuilder list = new StringBuilder();
                    for (OrderStore.Order order : orders.all()) {
                        if (list.length() > 0) {
                            list.append(",");
                        }
                        list.append(order.toJson());
                    }
                    sendJson(exchange, 200, "[" + list + "]");
                }
                case "/api/orders/reset" -> {
                    if (!"POST".equals(method)) {
                        sendJson(exchange, 405, "{\"error\":\"POST required\"}");
                    } else {
                        orders.resetDemoData();
                        sendJson(exchange, 200, "{\"reset\":true}");
                    }
                }
                case "/api/calls" -> sendJson(exchange, 200, engine.historyJson());
                case "/api/dashboard" -> sendJson(exchange, 200, engine.dashboardJson());
                default -> sendJson(exchange, 404, "{\"error\":\"not found\"}");
            }
        } catch (Exception e) {
            // Clear errors, never a hang (Feature 6): the UI shows this text.
            sendJson(exchange, 500,
                    "{\"error\":" + Json.quote("Server error: " + e.getMessage()) + "}");
        }
    }


    private String queryParam(String query, String name) {
        if (query == null) {
            return "";
        }
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equals(name)) {
                return java.net.URLDecoder.decode(pair.substring(eq + 1),
                        StandardCharsets.UTF_8);
            }
        }
        return "";
    }

    private void writeEvent(HttpExchange exchange, String event, String data)
            throws IOException {
        byte[] bytes = ("event: " + event + "\ndata: " + data + "\n\n")
                .getBytes(StandardCharsets.UTF_8);
        exchange.getResponseBody().write(bytes);
        exchange.getResponseBody().flush();
    }

    private String replyJson(AriaEngine.Reply reply, long started) {
        StringBuilder tools = new StringBuilder();
        for (String tool : reply.toolsThisTurn()) {
            if (tools.length() > 0) {
                tools.append(",");
            }
            tools.append(Json.quote(tool));
        }
        return "{"
                + "\"reply\":" + Json.quote(reply.text())
                + ",\"language\":" + Json.quote(reply.language().label)
                + ",\"intent\":" + Json.quote(reply.intent())
                + ",\"tools_used\":[" + tools + "]"
                + ",\"handoff\":" + (reply.handoff() == null
                        ? "null" : reply.handoff().toJson())
                + ",\"end_call\":" + reply.endCall()
                + ",\"verified_order\":" + (reply.verifiedOrderJson() == null
                        ? "null" : reply.verifiedOrderJson())
                + ",\"server_latency_ms\":" + elapsedMs(started)
                + "}";
    }

    private long elapsedMs(long startedNanos) {
        return Math.max(1, (System.nanoTime() - startedNanos) / 1_000_000);
    }

    // --------------------------------------------------------------- static

    private void handleStatic(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        if ("/".equals(path)) {
            path = "/index.html";
        }
        String resource = "/static" + path;
        byte[] bytes = readResource(resource);
        if (bytes == null) {
            // SPA-style fallback for unknown paths.
            bytes = readResource("/static/index.html");
            path = "/index.html";
        }
        if (bytes == null) {
            sendJson(exchange, 404, "{\"error\":\"static files missing\"}");
            return;
        }
        String type = path.endsWith(".js") ? "text/javascript"
                : path.endsWith(".css") ? "text/css"
                : "text/html";
        exchange.getResponseHeaders().set("Content-Type", type + "; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-cache");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    /** Classpath first (jar), then the source tree (running from ./run.sh). */
    private byte[] readResource(String resource) throws IOException {
        try (InputStream in = Main.class.getResourceAsStream(resource)) {
            if (in != null) {
                return in.readAllBytes();
            }
        }
        Path dev = Path.of("src/main/resources" + resource);
        return Files.exists(dev) ? Files.readAllBytes(dev) : null;
    }

    private void sendJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}

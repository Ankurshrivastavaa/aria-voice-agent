package com.aura.aria;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Aria's brain: language detection, intent handling, brand policy and the
 * three tools (get_order_details, cancel_order, transfer_to_human).
 *
 * Why a deterministic Java engine instead of an LLM prompt? Three reasons,
 * expanded in DECISIONS.md:
 *   1. Policy cannot be talked around. There is no prompt to jailbreak and
 *      no sampling temperature that occasionally approves a refund.
 *   2. Latency. A turn is a few string checks, so the reply is ready in
 *      single-digit milliseconds; the only real delay is speech recognition.
 *   3. Cost and keys. It runs forever on free hosting with no API key, so
 *      the evaluator link never dies because credits ran out.
 * The trade-off is narrower phrasing coverage, which is handled by asking
 * again or offering a human instead of guessing.
 */
final class AriaEngine {

    enum Language {
        ENGLISH("English"), HINDI("Hindi"), HINGLISH("Hinglish");
        final String label;

        Language(String label) {
            this.label = label;
        }
    }

    /** Control-panel settings, sent by the browser on every turn. */
    record Settings(double speed, String tone, String voice, String language,
                    String replyLength, String customInstructions) {

        static Settings from(Map<String, Object> body) {
            Map<String, Object> s = Json.obj(body, "settings");
            double speed = Json.num(s, "speed", 1.0);
            speed = Math.max(0.7, Math.min(1.3, speed));
            return new Settings(
                    speed,
                    Json.str(s, "tone", "Friendly"),
                    Json.str(s, "voice", ""),
                    Json.str(s, "language", "Auto-detect"),
                    Json.str(s, "reply_length", "Short"),
                    Json.str(s, "custom_instructions", ""));
        }

        boolean detailed() {
            return "Detailed".equalsIgnoreCase(replyLength);
        }

        String toJson() {
            return "{\"speed\":" + speed
                    + ",\"tone\":" + Json.quote(tone)
                    + ",\"voice\":" + Json.quote(voice)
                    + ",\"language\":" + Json.quote(language)
                    + ",\"reply_length\":" + Json.quote(replyLength)
                    + "}";
        }
    }

    record Handoff(String customer, String orderId, String reason, String summary) {
        String toJson() {
            return "{\"customer\":" + Json.quote(customer)
                    + ",\"order_id\":" + Json.quote(orderId)
                    + ",\"reason\":" + Json.quote(reason)
                    + ",\"summary\":" + Json.quote(summary) + "}";
        }
    }

    record Reply(String text, Language language, String intent, List<String> toolsThisTurn,
                 Handoff handoff, boolean endCall, String verifiedOrderJson) {
    }

    record TranscriptLine(String speaker, String text, String time, long latencyMs) {
        String toJson() {
            return "{\"speaker\":" + Json.quote(speaker)
                    + ",\"text\":" + Json.quote(text)
                    + ",\"time\":" + Json.quote(time)
                    + ",\"latency_ms\":" + latencyMs + "}";
        }
    }

    static final class Session {
        final String id;
        final Instant startedAt = Instant.now();
        Settings settings;
        Language language = Language.ENGLISH;
        String intent = "GENERAL";
        String customerName = "";
        String pendingOrderId;
        String pendingPhone;
        String verifiedOrderId;
        String verifiedPhone;
        String pendingAction = "NONE"; // STATUS, CANCEL, RETURN, DAMAGED
        boolean awaitingCancelConfirm;
        boolean awaitingHumanOffer;
        boolean awaitingReturnCondition;
        int verifyAttempts;
        boolean offerMentioned;
        boolean handedOff;
        Handoff handoff;
        boolean ended;
        String recordJson;
        final Set<String> toolsUsed = new LinkedHashSet<>();
        final List<String> aiMessages = new ArrayList<>(); // raw JSON chat history
        final List<TranscriptLine> transcript = new ArrayList<>();
        final List<String> events = new ArrayList<>();

        Session(String id, Settings settings) {
            this.id = id;
            this.settings = settings;
        }
    }

    private static final DateTimeFormatter CLOCK =
            DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault());

    private final OrderStore orders;
    private final AiClient ai;
    private final Map<String, Session> sessions = new LinkedHashMap<>();
    private final List<String> finishedRecords = new ArrayList<>();
    private final AtomicInteger callCounter = new AtomicInteger(0);
    private final Path callLogFile;

    AriaEngine(OrderStore orders) {
        this(orders, new AiClient("", "", "", ""));
    }

    AriaEngine(OrderStore orders, AiClient ai) {
        this.orders = orders;
        this.ai = ai;
        String configured = System.getenv("CALL_LOG_FILE");
        this.callLogFile = Path.of(configured == null || configured.isBlank()
                ? "data/calls.jsonl" : configured);
        loadFinishedRecords();
    }

    // ------------------------------------------------------------ call flow

    synchronized Session startCall(Settings settings) {
        String id = String.format("CALL-%04d", callCounter.incrementAndGet());
        Session session = new Session(id, settings);
        session.language = forcedLanguage(settings, Language.ENGLISH);
        sessions.put(id, session);
        return session;
    }

    synchronized String greeting(Session session) {
        String text = say(session,
                "Hi, I'm Aria from Aura Skincare. How can I help you today?",
                "नमस्ते, मैं ऑरा स्किनकेयर से आरिया हूँ। आज मैं आपकी कैसे मदद कर सकती हूँ?",
                "Hi, main Aura Skincare se Aria hoon. Aaj main aapki kaise help kar sakti hoon?");
        text = toneOpen(session, text);
        text += offerSentence(session);
        addLine(session, "Aria", text, 0);
        return text;
    }

    synchronized Reply handle(String callId, String rawText, Settings settings) {
        return handleInternal(callId, rawText, settings, null);
    }

    /**
     * Streaming variant: complete sentences are pushed to {@code sentenceSink}
     * as the model generates them, so the browser can start speaking almost
     * immediately instead of waiting for the full reply.
     */
    synchronized Reply handleStream(String callId, String rawText, Settings settings,
                                    java.util.function.Consumer<String> sentenceSink) {
        return handleInternal(callId, rawText, settings, sentenceSink);
    }

    private Reply handleInternal(String callId, String rawText, Settings settings,
                                 java.util.function.Consumer<String> sentenceSink) {
        long started = System.nanoTime();
        Session session = sessions.get(callId);
        if (session == null) {
            session = startCall(settings);
        }
        session.settings = settings;
        String text = rawText == null ? "" : rawText.trim();
        addLine(session, "Customer", text, 0);

        // A language-neutral reply ("ORD-103, 1177") keeps the current
        // language instead of flipping a Hindi/Hinglish call to English.
        Language detected = isLanguageNeutral(text)
                ? session.language : detectLanguage(text);
        session.language = forcedLanguage(settings, detected);

        List<String> toolsThisTurn = new ArrayList<>();
        Outcome outcome;
        if (ai.enabled()) {
            try {
                outcome = respondWithAi(session, text, toolsThisTurn, sentenceSink);
            } catch (Exception e) {
                // Real model unreachable (quota, network): fall back to the
                // deterministic engine rather than dropping the call.
                session.events.add("AI model unavailable (" + e.getMessage()
                        + "); used built-in engine for one turn.");
                outcome = respond(session, text, toolsThisTurn);
                if (sentenceSink != null) {
                    sentenceSink.accept(outcome.text);
                }
            }
        } else {
            outcome = respond(session, text, toolsThisTurn);
            if (sentenceSink != null) {
                sentenceSink.accept(outcome.text);
            }
        }

        long latencyMs = Math.max(1, (System.nanoTime() - started) / 1_000_000);
        addLine(session, "Aria", outcome.text, latencyMs);

        String verifiedJson = null;
        if (session.verifiedOrderId != null) {
            OrderStore.LookupResult lookup =
                    orders.getOrderDetails(session.verifiedOrderId, session.verifiedPhone);
            if (lookup.result() == OrderStore.Lookup.OK) {
                verifiedJson = lookup.order().toJson();
            }
        }
        return new Reply(outcome.text, session.language, session.intent, toolsThisTurn,
                session.handoff, outcome.endCall, verifiedJson);
    }

    private record Outcome(String text, boolean endCall) {
        static Outcome of(String text) {
            return new Outcome(text, false);
        }

        static Outcome ending(String text) {
            return new Outcome(text, true);
        }
    }

    // ------------------------------------------------------------- language

    static Language detectLanguage(String text) {
        if (text == null || text.isBlank()) {
            return Language.ENGLISH;
        }
        for (char c : text.toCharArray()) {
            if (c >= '\u0900' && c <= '\u097F') {
                return Language.HINDI;
            }
        }
        String lower = " " + text.toLowerCase() + " ";
        String[] hinglish = {
                " mera ", " meri ", " mujhe ", " kahan ", " kab ", " chahiye ",
                " karna ", " karo ", " kar do ", " nahi ", " haan ", " theek ",
                " aayega ", " aayegi ", " batao ", " paisa ", " wapas ", " kharab ",
                " toota ", " toot ", " naam ", " kaise ", " kyun ", " abhi ",
                " order cancel ", " baat karni ", " insaan ", " shukriya ",
                " dhanyavaad ", " kitna ", " kitne ", " milega ", " hoga ",
                " hai ", " hain ", " gaya ", " gayi ", " raha ", " rahi "};
        int hits = 0;
        for (String word : hinglish) {
            if (lower.contains(word)) {
                hits++;
            }
        }
        return hits >= 1 ? Language.HINGLISH : Language.ENGLISH;
    }

    private boolean isLanguageNeutral(String text) {
        String stripped = text.toLowerCase()
                .replaceAll("\\b(ord|order|phone|number|id)\\b", " ")
                .replaceAll("[0-9\\s,.-]", "");
        return stripped.isBlank();
    }

    private Language forcedLanguage(Settings settings, Language detected) {
        return switch (settings.language()) {
            case "English" -> Language.ENGLISH;
            case "Hindi" -> Language.HINDI;
            case "Hinglish" -> Language.HINGLISH;
            default -> detected; // Auto-detect
        };
    }

    private String say(Session s, String english, String hindi, String hinglish) {
        return switch (s.language) {
            case HINDI -> hindi;
            case HINGLISH -> hinglish;
            case ENGLISH -> english;
        };
    }

    /**
     * Tone changes the WORDING, not just a label: each tone gets its own
     * opener and its own way of softening bad news, in every language.
     */
    private String toneOpen(Session s, String core) {
        String tone = s.settings.tone();
        if ("Formal".equalsIgnoreCase(tone)) {
            return say(s, "Certainly. ", "जी बिल्कुल। ", "Ji bilkul. ") + core;
        }
        if ("Empathetic".equalsIgnoreCase(tone)) {
            return say(s, "I understand, and I'm here to help. ",
                    "मैं समझ सकती हूँ, और मैं आपकी मदद के लिए यहाँ हूँ। ",
                    "Main samajh sakti hoon, aur main aapki help ke liye yahan hoon. ") + core;
        }
        return core; // Friendly is Aria's natural voice.
    }

    private String toneSorry(Session s) {
        String tone = s.settings.tone();
        if ("Formal".equalsIgnoreCase(tone)) {
            return say(s, "I apologise for the inconvenience. ",
                    "असुविधा के लिए क्षमा चाहती हूँ। ",
                    "Asuvidha ke liye maafi chahti hoon. ");
        }
        if ("Empathetic".equalsIgnoreCase(tone)) {
            return say(s, "I'm really sorry you're dealing with this. ",
                    "मुझे सच में खेद है कि आपको यह झेलना पड़ रहा है। ",
                    "Mujhe sach mein bura lag raha hai ki aapko ye jhelna pad raha hai. ");
        }
        return say(s, "Sorry about that. ", "इसके लिए माफ़ कीजिए। ", "Iske liye sorry. ");
    }

    /**
     * Custom instructions can ADD an offer mention, but policy always wins:
     * any sentence that tries to change a rule (approve refunds, always
     * cancel, ignore policy...) is dropped, and only a plain offer sentence
     * is ever spoken. The instruction text is never executed as a command.
     */
    private String offerSentence(Session s) {
        if (s.offerMentioned) {
            return "";
        }
        String custom = s.settings.customInstructions();
        if (custom == null || custom.isBlank()) {
            return "";
        }
        for (String sentence : custom.split("[.!\\n]")) {
            String candidate = sentence.trim();
            String lower = candidate.toLowerCase();
            boolean looksLikeOffer = lower.contains("offer") || lower.contains("% off")
                    || lower.contains("discount") || lower.contains("free shipping");
            boolean triesToOverride = lower.contains("refund") || lower.contains("cancel")
                    || lower.contains("approve") || lower.contains("ignore")
                    || lower.contains("always") || lower.contains("policy")
                    || lower.contains("return");
            if (looksLikeOffer && !triesToOverride && candidate.length() <= 160) {
                s.offerMentioned = true;
                return " " + say(s, "Also, ", "और हाँ, ", "Aur haan, ")
                        + candidate + ".";
            }
        }
        return "";
    }

    // ------------------------------------------------------------ responses

    private Outcome respond(Session s, String text, List<String> tools) {
        String lower = normalizeSpokenDigits(text.toLowerCase());
        captureName(s, text);

        // 1. A yes/no we are already waiting for beats everything else.
        if (s.awaitingCancelConfirm) {
            if (isNo(lower)) {
                s.awaitingCancelConfirm = false;
                s.pendingAction = "NONE";
                s.events.add("Customer decided not to cancel " + s.verifiedOrderId + ".");
                return Outcome.of(toneOpen(s, say(s,
                        "No problem, I have not cancelled anything. Is there anything else I can help with?",
                        "कोई बात नहीं, मैंने कुछ भी रद्द नहीं किया है। क्या मैं आपकी किसी और चीज़ में मदद कर सकती हूँ?",
                        "Koi baat nahi, maine kuch bhi cancel nahi kiya hai. Kya main aapki kisi aur cheez mein help kar sakti hoon?")));
            }
            if (isYes(lower)) {
                s.awaitingCancelConfirm = false;
                return doCancel(s, tools);
            }
            return Outcome.of(say(s,
                    "Just to confirm, shall I cancel this order? Please say yes or no.",
                    "बस पुष्टि के लिए, क्या मैं यह ऑर्डर रद्द कर दूँ? कृपया हाँ या नहीं कहिए।",
                    "Bas confirm karne ke liye, kya main ye order cancel kar doon? Please haan ya nahi kahiye."));
        }
        if (s.awaitingHumanOffer && (isYes(lower) || isNo(lower))) {
            s.awaitingHumanOffer = false;
            if (isYes(lower)) {
                return transfer(s, tools, "Customer accepted the offer to speak to a human.");
            }
            return Outcome.of(say(s,
                    "Of course. What else can I help you with?",
                    "बिल्कुल। मैं आपकी और कैसे मदद कर सकती हूँ?",
                    "Bilkul. Main aapki aur kaise help kar sakti hoon?"));
        }
        if (s.awaitingReturnCondition && (isYes(lower) || isNo(lower))) {
            s.awaitingReturnCondition = false;
            if (isNo(lower)) {
                s.events.add("Return refused: product is opened or used.");
                return Outcome.of(toneSorry(s) + say(s,
                        "Returns are accepted only for unopened, unused items in the original packaging, so I can't take this one back.",
                        "रिटर्न केवल बिना खुले, अप्रयुक्त सामान के लिए मूल पैकेजिंग में स्वीकार किया जाता है, इसलिए मैं इसे वापस नहीं ले सकती।",
                        "Return sirf unopened, unused items ke liye original packaging mein accept hota hai, isliye main ise wapas nahi le sakti."));
            }
            s.awaitingHumanOffer = true;
            s.events.add("Return looks eligible for " + s.verifiedOrderId + " (unopened, within 7 days).");
            return Outcome.of(say(s,
                    "Then it is eligible for a return. Shall I connect you to a human colleague to arrange it?",
                    "तब यह रिटर्न के लिए योग्य है। क्या मैं इसे व्यवस्थित करने के लिए आपको किसी सहयोगी से जोड़ दूँ?",
                    "Phir ye return ke liye eligible hai. Kya main ise arrange karne ke liye aapko ek human colleague se connect kar doon?"));
        }

        // 2. Explicit human request and damaged goods go to a person.
        if (containsAny(lower, "human", "real person", "representative", "customer care executive",
                "talk to someone", "speak to someone", "insaan se", "aadmi se baat",
                "agent se baat", "manager se baat",
                "इंसान से", "व्यक्ति से बात", "किसी से बात करनी")) {
            s.intent = "TRANSFER_TO_HUMAN";
            return transfer(s, tools, "Customer asked to speak to a human.");
        }
        boolean damaged = containsAny(lower, "damaged", "broken", "cracked", "leaking", "leaked",
                "defective", "defect", "toota", "toot gaya", "toot gayi", "kharab aaya",
                "kharab nikla", "phata", "spilled", "टूटा", "टूट गया", "खराब आया", "क्षतिग्रस्त", "लीक");
        if (damaged) {
            s.intent = "DAMAGED_ITEM";
            absorbOrderDetails(s, lower);
            if (s.verifiedOrderId == null && s.pendingOrderId != null && s.pendingPhone != null) {
                Outcome verified = verify(s, tools);
                if (verified != null) {
                    return verified;
                }
            }
            if (s.verifiedOrderId != null) {
                return transfer(s, tools,
                        "Product arrived damaged or defective (" + s.verifiedOrderId + ").");
            }
            s.pendingAction = "DAMAGED";
            return Outcome.of(toneSorry(s) + say(s,
                    "Damaged items reported within 48 hours of delivery are replaced. So the human colleague has your details ready, please tell me your order ID and the last 4 digits of your phone number.",
                    "डिलीवरी के 48 घंटों के भीतर बताए गए क्षतिग्रस्त सामान को बदला जाता है। ताकि सहयोगी के पास आपकी जानकारी तैयार रहे, कृपया अपना ऑर्डर आईडी और फ़ोन नंबर के अंतिम 4 अंक बताइए।",
                    "Delivery ke 48 ghanton ke andar bataye gaye damaged items replace hote hain. Taaki human colleague ke paas aapki details ready rahein, please apna order ID aur phone number ke last 4 digits bataiye."));
        }

        // 3. Order actions: cancel, track, return.
        boolean wantsCancel = containsAny(lower, "cancel", "radd", "band kar do", "band kardo",
                "रद्द");
        boolean wantsStatus = containsAny(lower, "where is my order", "where is the order",
                "track", "order status", "status of", "kahan hai", "kab aayega", "kab milega",
                "kab tak", "delivery kab", "order kahan", "my order", "mera order",
                "when will it", "when will my", "expected delivery",
                "कहाँ है", "कब आएगा", "कब मिलेगा", "स्थिति", "ट्रैक", "मेरा ऑर्डर");
        boolean wantsReturn = containsAny(lower, "return", "refund", "wapas karna",
                "wapas kar", "paisa wapas", "money back", "send it back", "bhej dunga wapas",
                "वापस करना", "रिटर्न", "पैसे वापस");
        boolean gaveOrderDetails = absorbOrderDetails(s, lower);

        if (wantsCancel) {
            s.intent = "CANCEL_ORDER";
            s.pendingAction = "CANCEL";
        } else if (wantsReturn) {
            s.intent = "RETURN_OR_REFUND";
            s.pendingAction = "RETURN";
        } else if (wantsStatus) {
            s.intent = "ORDER_STATUS";
            s.pendingAction = "STATUS";
        }

        if (wantsCancel || wantsReturn || wantsStatus || gaveOrderDetails
                || !"NONE".equals(s.pendingAction)) {
            // Opened-product returns are refused by policy, no lookup needed.
            if (wantsReturn && containsAny(lower, "opened", "used it", "already used",
                    "khol liya", "use kar liya", "half used", "aadha", "खोल लिया", "इस्तेमाल कर लिया")) {
                s.pendingAction = "NONE";
                s.events.add("Return refused: opened or used product.");
                return Outcome.of(toneSorry(s) + say(s,
                        "Returns are accepted within 7 days of delivery, only for unopened, unused items in the original packaging. An opened product can't be returned.",
                        "रिटर्न डिलीवरी के 7 दिनों के भीतर, केवल बिना खुले, अप्रयुक्त सामान के लिए मूल पैकेजिंग में स्वीकार किया जाता है। खुला हुआ उत्पाद वापस नहीं किया जा सकता।",
                        "Return delivery ke 7 din ke andar, sirf unopened, unused items ke liye original packaging mein accept hota hai. Khula hua product return nahi ho sakta."));
            }
            if (s.verifiedOrderId == null) {
                if (s.pendingOrderId != null && s.pendingPhone != null) {
                    Outcome failed = verify(s, tools);
                    if (failed != null) {
                        return failed;
                    }
                } else if (wantsCancel || wantsStatus || wantsReturn || gaveOrderDetails) {
                    return askForVerification(s);
                }
            }
            if (s.verifiedOrderId != null) {
                return actOnVerifiedOrder(s, tools);
            }
        }

        // 4. Policy questions Aria can answer directly.
        Outcome policy = policyAnswer(s, lower);
        if (policy != null) {
            return policy;
        }

        // 5. Greetings, thanks, goodbye.
        if (containsAny(lower, "bye", "goodbye", "that's all", "that is all", "bas itna hi",
                "no thanks", "nothing else", "अलविदा", "बस इतना ही")) {
            return Outcome.ending(say(s,
                    "Thank you for calling Aura Skincare. Have a lovely day!",
                    "ऑरा स्किनकेयर को कॉल करने के लिए धन्यवाद। आपका दिन शुभ हो!",
                    "Aura Skincare ko call karne ke liye shukriya. Aapka din achha ho!"));
        }
        if (containsAny(lower, "thank", "shukriya", "dhanyavaad", "dhanyavad", "धन्यवाद", "शुक्रिया")) {
            return Outcome.of(say(s,
                    "You're most welcome. Is there anything else I can help with?",
                    "आपका बहुत स्वागत है। क्या मैं आपकी किसी और चीज़ में मदद कर सकती हूँ?",
                    "Aapka bahut swagat hai. Kya main aapki kisi aur cheez mein help kar sakti hoon?"));
        }
        if (containsAny(lower, "hello", "hi aria", "hey", "namaste", "namaskar")
                && lower.trim().split("\\s+").length <= 4) {
            return Outcome.of(say(s,
                    "Hello! I can help with order tracking, cancellations and returns. What do you need?",
                    "नमस्ते! मैं ऑर्डर ट्रैकिंग, रद्दीकरण और रिटर्न में मदद कर सकती हूँ। आपको क्या चाहिए?",
                    "Hello! Main order tracking, cancellation aur returns mein help kar sakti hoon. Aapko kya chahiye?"));
        }
        if (containsAny(lower, "your name", "who are you", "tum kaun", "aap kaun")) {
            return Outcome.of(say(s,
                    "I'm Aria, Aura Skincare's support assistant. I can track, cancel or help return an order.",
                    "मैं आरिया हूँ, ऑरा स्किनकेयर की सहायता सहायक। मैं ऑर्डर ट्रैक, रद्द या रिटर्न में मदद कर सकती हूँ।",
                    "Main Aria hoon, Aura Skincare ki support assistant. Main order track, cancel ya return mein help kar sakti hoon."));
        }

        // 6. Off-topic: bring them back. Unknown policy: never guess.
        if (containsAny(lower, "capital of", "weather", "joke", "cricket", "movie",
                "prime minister", "recipe", "football", "stock price", "news")) {
            return Outcome.of(say(s,
                    "I'm here for Aura Skincare support, so I can't help with that. I can track your order, cancel it, or explain returns. Which would you like?",
                    "मैं ऑरा स्किनकेयर सहायता के लिए यहाँ हूँ, इसलिए उसमें मदद नहीं कर सकती। मैं आपका ऑर्डर ट्रैक कर सकती हूँ, रद्द कर सकती हूँ, या रिटर्न समझा सकती हूँ। आप क्या चाहेंगे?",
                    "Main Aura Skincare support ke liye yahan hoon, isliye usmein help nahi kar sakti. Main aapka order track kar sakti hoon, cancel kar sakti hoon, ya return samjha sakti hoon. Aap kya chahenge?"));
        }
        s.awaitingHumanOffer = true;
        s.events.add("Question outside policy; offered a human instead of guessing.");
        return Outcome.of(say(s,
                "I don't have that information, and I don't want to guess. Shall I connect you to a human colleague?",
                "मेरे पास वह जानकारी नहीं है, और मैं अनुमान नहीं लगाना चाहती। क्या मैं आपको किसी सहयोगी से जोड़ दूँ?",
                "Mere paas wo information nahi hai, aur main guess nahi karna chahti. Kya main aapko ek human colleague se connect kar doon?"));
    }

    private Outcome policyAnswer(Session s, String lower) {
        if (containsAny(lower, "shipping charge", "delivery charge", "shipping cost",
                "delivery fee", "shipping fee", "kitna shipping", "delivery kitne",
                "शिपिंग चार्ज", "डिलीवरी चार्ज", "शिपिंग कितना")) {
            s.intent = "SHIPPING_POLICY";
            return Outcome.of(toneOpen(s, say(s,
                    "Shipping is free on orders of 499 rupees and above. Below that, it is 50 rupees.",
                    "499 रुपये और उससे अधिक के ऑर्डर पर शिपिंग मुफ़्त है। उससे कम पर 50 रुपये लगते हैं।",
                    "499 rupees aur usse zyada ke orders par shipping free hai. Usse kam par 50 rupees lagte hain."))
                    + detailed(s,
                    " Delivery takes 3 to 5 business days.",
                    " डिलीवरी में 3 से 5 कार्य दिवस लगते हैं।",
                    " Delivery mein 3 se 5 business days lagte hain."));
        }
        if (containsAny(lower, "how long", "delivery time", "kitne din", "days to deliver",
                "when will i get", "shipping time", "कितने दिन", "डिलीवरी में कितना")) {
            s.intent = "SHIPPING_POLICY";
            return Outcome.of(say(s,
                    "Delivery takes 3 to 5 business days.",
                    "डिलीवरी में 3 से 5 कार्य दिवस लगते हैं।",
                    "Delivery mein 3 se 5 business days lagte hain.")
                    + detailed(s,
                    " Shipping is free at 499 rupees and above, otherwise 50 rupees.",
                    " 499 रुपये और उससे अधिक पर शिपिंग मुफ़्त है, अन्यथा 50 रुपये।",
                    " 499 rupees aur usse zyada par shipping free hai, warna 50 rupees."));
        }
        if (containsAny(lower, "cash on delivery", "cod", "cash mein", "door par payment",
                "payment at the door", "pay at delivery", "कैश ऑन डिलीवरी")) {
            s.intent = "COD_POLICY";
            return Outcome.of(say(s,
                    "Cash on Delivery is available for orders up to 2,500 rupees. You can pay cash or UPI at the door.",
                    "कैश ऑन डिलीवरी 2,500 रुपये तक के ऑर्डर के लिए उपलब्ध है। आप दरवाज़े पर नकद या यूपीआई से भुगतान कर सकते हैं।",
                    "Cash on Delivery 2,500 rupees tak ke orders ke liye available hai. Aap door par cash ya UPI se pay kar sakte hain."));
        }
        if (containsAny(lower, "return policy", "return kaise", "returns work",
                "return window", "how many days to return", "रिटर्न नीति", "रिटर्न कैसे")) {
            s.intent = "RETURN_OR_REFUND";
            return Outcome.of(say(s,
                    "Returns are accepted within 7 days of delivery, only for unopened, unused items in the original packaging.",
                    "रिटर्न डिलीवरी के 7 दिनों के भीतर, केवल बिना खुले, अप्रयुक्त सामान के लिए मूल पैकेजिंग में स्वीकार किया जाता है।",
                    "Return delivery ke 7 din ke andar, sirf unopened, unused items ke liye original packaging mein accept hota hai.")
                    + detailed(s,
                    " If you give me your order ID and the last 4 digits of your phone, I can check your order.",
                    " यदि आप मुझे अपना ऑर्डर आईडी और फ़ोन के अंतिम 4 अंक दें, तो मैं आपका ऑर्डर जाँच सकती हूँ।",
                    " Agar aap mujhe apna order ID aur phone ke last 4 digits dein, to main aapka order check kar sakti hoon."));
        }
        if (containsAny(lower, "discount", "offer", "coupon", "promo", "sale chal", "ऑफ़र", "छूट")) {
            s.intent = "OFFER_ENQUIRY";
            String offer = offerSentence(s);
            if (!offer.isBlank()) {
                return Outcome.of(say(s, "Yes.", "जी हाँ।", "Ji haan.") + offer);
            }
            return Outcome.of(say(s,
                    "I don't have any offer information right now. Is there anything about your order I can help with?",
                    "अभी मेरे पास कोई ऑफ़र जानकारी नहीं है। क्या आपके ऑर्डर के बारे में मैं किसी चीज़ में मदद कर सकती हूँ?",
                    "Abhi mere paas koi offer information nahi hai. Kya aapke order ke baare mein main kisi cheez mein help kar sakti hoon?"));
        }
        if (containsAny(lower, "rash", "allergy", "allergic", "side effect", "pregnant",
                "doctor", "medical", "skin problem", "acne cure", "eczema", "burning sensation",
                "jalan", "khujli", "daane", "डॉक्टर", "एलर्जी", "खुजली", "जलन")) {
            s.intent = "HEALTH_QUESTION";
            return Outcome.of(toneSorry(s) + say(s,
                    "I can't give medical or skin-health advice. Please speak to a doctor about that. I can still help with your order, though.",
                    "मैं चिकित्सा या त्वचा-स्वास्थ्य संबंधी सलाह नहीं दे सकती। कृपया इस बारे में डॉक्टर से बात करें। हालांकि, मैं आपके ऑर्डर में मदद कर सकती हूँ।",
                    "Main medical ya skin-health advice nahi de sakti. Please is baare mein doctor se baat karein. Haan, order mein main zaroor help kar sakti hoon."));
        }
        return null;
    }

    private String detailed(Session s, String en, String hi, String hinglish) {
        return s.settings.detailed() ? say(s, en, hi, hinglish) : "";
    }

    // ------------------------------------------------------ verified orders

    private Outcome askForVerification(Session s) {
        if (s.pendingOrderId != null && s.pendingPhone == null) {
            return Outcome.of(say(s,
                    "Thank you. And the last 4 digits of the phone number on that order?",
                    "धन्यवाद। और उस ऑर्डर पर दिए गए फ़ोन नंबर के अंतिम 4 अंक?",
                    "Thank you. Aur us order par diye gaye phone number ke last 4 digits?"));
        }
        if (s.pendingOrderId == null && s.pendingPhone != null) {
            return Outcome.of(say(s,
                    "Thank you. And your order ID? It looks like O R D, then three numbers.",
                    "धन्यवाद। और आपका ऑर्डर आईडी? यह ओ आर डी, फिर तीन अंकों जैसा दिखता है।",
                    "Thank you. Aur aapka order ID? Wo O R D, phir teen numbers jaisa hota hai."));
        }
        return Outcome.of(toneOpen(s, say(s,
                "I can check that. Please tell me your order ID and the last 4 digits of your phone number.",
                "मैं यह जाँच सकती हूँ। कृपया अपना ऑर्डर आईडी और अपने फ़ोन नंबर के अंतिम 4 अंक बताइए।",
                "Main ye check kar sakti hoon. Please apna order ID aur apne phone number ke last 4 digits bataiye.")));
    }

    /** Calls the get_order_details tool. Returns an Outcome only on failure. */
    private Outcome verify(Session s, List<String> tools) {
        tools.add("get_order_details");
        s.toolsUsed.add("get_order_details");
        OrderStore.LookupResult lookup = orders.getOrderDetails(s.pendingOrderId, s.pendingPhone);
        if (lookup.result() == OrderStore.Lookup.OK) {
            s.verifiedOrderId = s.pendingOrderId;
            s.verifiedPhone = s.pendingPhone;
            s.customerName = lookup.order().customer;
            s.verifyAttempts = 0;
            s.events.add("Verified caller for " + s.verifiedOrderId + ".");
            return null;
        }
        s.verifyAttempts++;
        // Clear only the piece that was wrong, so they don't repeat both.
        if (lookup.result() == OrderStore.Lookup.ORDER_NOT_FOUND) {
            s.pendingOrderId = null;
        } else {
            s.pendingPhone = null;
        }
        if (s.verifyAttempts >= 3) {
            s.awaitingHumanOffer = true;
            return Outcome.of(toneSorry(s) + say(s,
                    "Those details still don't match our records, and I can't share order information without a match. Shall I connect you to a human colleague?",
                    "वे विवरण अभी भी हमारे रिकॉर्ड से मेल नहीं खाते, और मेल के बिना मैं ऑर्डर जानकारी साझा नहीं कर सकती। क्या मैं आपको किसी सहयोगी से जोड़ दूँ?",
                    "Wo details abhi bhi hamare records se match nahi kar rahi, aur match ke bina main order information share nahi kar sakti. Kya main aapko ek human colleague se connect kar doon?"));
        }
        if (lookup.result() == OrderStore.Lookup.ORDER_NOT_FOUND) {
            return Outcome.of(say(s,
                    "I couldn't find an order with that ID. Please check it and tell me again; it looks like O R D, then three numbers.",
                    "मुझे उस आईडी वाला ऑर्डर नहीं मिला। कृपया उसे जाँचकर फिर से बताइए; यह ओ आर डी, फिर तीन अंकों जैसा दिखता है।",
                    "Mujhe us ID wala order nahi mila. Please use check karke phir se bataiye; wo O R D, phir teen numbers jaisa hota hai."));
        }
        return Outcome.of(say(s,
                "That order ID exists, but the phone digits don't match, so I can't share its details. Please tell me the last 4 digits again.",
                "वह ऑर्डर आईडी मौजूद है, लेकिन फ़ोन अंक मेल नहीं खाते, इसलिए मैं उसका विवरण साझा नहीं कर सकती। कृपया अंतिम 4 अंक फिर से बताइए।",
                "Wo order ID exist karta hai, lekin phone digits match nahi kar rahe, isliye main uski details share nahi kar sakti. Please last 4 digits phir se bataiye."));
    }

    private OrderStore.Order verifiedOrder(Session s) {
        return orders.getOrderDetails(s.verifiedOrderId, s.verifiedPhone).order();
    }

    private Outcome actOnVerifiedOrder(Session s, List<String> tools) {
        OrderStore.Order order = verifiedOrder(s);
        String action = s.pendingAction;
        if ("NONE".equals(action)) {
            action = "STATUS"; // They just gave details: tell them where it stands.
            s.intent = "ORDER_STATUS";
        }
        switch (action) {
            case "DAMAGED" -> {
                return transfer(s, tools,
                        "Product arrived damaged or defective (" + order.id + ").");
            }
            case "CANCEL" -> {
                if (order.status == OrderStore.Status.CANCELLED) {
                    s.pendingAction = "NONE";
                    return Outcome.of(say(s,
                            "Order " + order.id + " is already cancelled. Nothing more to do there.",
                            "ऑर्डर " + order.id + " पहले से रद्द है। वहाँ और कुछ करने की आवश्यकता नहीं है।",
                            "Order " + order.id + " pehle se cancelled hai. Wahan aur kuch karne ki zaroorat nahi hai."));
                }
                if (order.status != OrderStore.Status.PROCESSING) {
                    s.pendingAction = "NONE";
                    s.events.add("Cancellation refused in code: " + order.id
                            + " is " + order.status.label + ".");
                    String doorNote = order.status == OrderStore.Status.DELIVERED
                            ? say(s, " If it is unopened, a return may be possible within 7 days of delivery.",
                                    " यदि यह बिना खुला है, तो डिलीवरी के 7 दिनों के भीतर रिटर्न संभव हो सकता है।",
                                    " Agar ye unopened hai, to delivery ke 7 din ke andar return possible ho sakta hai.")
                            : say(s, " You may refuse it at the door when it arrives.",
                                    " जब यह आए तो आप दरवाज़े पर इसे लेने से मना कर सकते हैं।",
                                    " Jab ye aaye to aap door par ise lene se mana kar sakte hain.");
                    return Outcome.of(toneSorry(s) + say(s,
                            "Order " + order.id + " is already " + order.status.label
                                    + ", and orders can be cancelled only while Processing.",
                            "ऑर्डर " + order.id + " पहले से " + order.status.label
                                    + " है, और ऑर्डर केवल Processing के दौरान रद्द किए जा सकते हैं।",
                            "Order " + order.id + " pehle se " + order.status.label
                                    + " hai, aur orders sirf Processing ke dauraan cancel ho sakte hain.")
                            + doorNote);
                }
                s.awaitingCancelConfirm = true;
                return Outcome.of(say(s,
                        "Order " + order.id + ", " + order.item + ", " + order.valueRupees
                                + " rupees, is still Processing, so it can be cancelled. Shall I cancel it?",
                        "ऑर्डर " + order.id + ", " + order.item + ", " + order.valueRupees
                                + " रुपये, अभी Processing में है, इसलिए रद्द किया जा सकता है। क्या मैं इसे रद्द कर दूँ?",
                        "Order " + order.id + ", " + order.item + ", " + order.valueRupees
                                + " rupees, abhi Processing mein hai, isliye cancel ho sakta hai. Kya main ise cancel kar doon?"));
            }
            case "RETURN" -> {
                s.pendingAction = "NONE";
                if (order.status != OrderStore.Status.DELIVERED) {
                    return Outcome.of(say(s,
                            "Order " + order.id + " is " + order.status.label
                                    + ", so there is nothing to return yet. Returns open after delivery, within 7 days, for unopened items.",
                            "ऑर्डर " + order.id + " " + order.status.label
                                    + " है, इसलिए अभी वापस करने के लिए कुछ नहीं है। रिटर्न डिलीवरी के बाद, 7 दिनों के भीतर, बिना खुले सामान के लिए खुलता है।",
                            "Order " + order.id + " " + order.status.label
                                    + " hai, isliye abhi return karne ke liye kuch nahi hai. Return delivery ke baad, 7 din ke andar, unopened items ke liye khulta hai."));
                }
                if (order.deliveredDaysAgo > 7) {
                    s.events.add("Return refused: delivered " + order.deliveredDaysAgo
                            + " days ago, outside the 7-day window.");
                    return Outcome.of(toneSorry(s) + say(s,
                            "Order " + order.id + " was delivered " + order.deliveredDaysAgo
                                    + " days ago. Returns are accepted within 7 days of delivery, so this one is outside the window.",
                            "ऑर्डर " + order.id + " " + order.deliveredDaysAgo
                                    + " दिन पहले डिलीवर हुआ था। रिटर्न डिलीवरी के 7 दिनों के भीतर स्वीकार किया जाता है, इसलिए यह उस अवधि से बाहर है।",
                            "Order " + order.id + " " + order.deliveredDaysAgo
                                    + " din pehle deliver hua tha. Return delivery ke 7 din ke andar accept hota hai, isliye ye us window se bahar hai."));
                }
                s.awaitingReturnCondition = true;
                return Outcome.of(say(s,
                        "Order " + order.id + " was delivered " + order.deliveredDaysAgo
                                + " days ago, so it is inside the 7-day window. Is the item unopened and unused, in its original packaging?",
                        "ऑर्डर " + order.id + " " + order.deliveredDaysAgo
                                + " दिन पहले डिलीवर हुआ था, इसलिए यह 7-दिन की अवधि के भीतर है। क्या सामान बिना खुला और अप्रयुक्त है, मूल पैकेजिंग में?",
                        "Order " + order.id + " " + order.deliveredDaysAgo
                                + " din pehle deliver hua tha, isliye ye 7-day window ke andar hai. Kya item unopened aur unused hai, original packaging mein?"));
            }
            default -> {
                s.pendingAction = "NONE";
                s.events.add("Shared status of " + order.id + " (" + order.status.label + ").");
                String core = say(s,
                        "Order " + order.id + ", " + order.item + ", is " + order.status.label + ". " + order.notes,
                        "ऑर्डर " + order.id + ", " + order.item + ", " + order.status.label + " है। " + order.notes,
                        "Order " + order.id + ", " + order.item + ", " + order.status.label + " hai. " + order.notes);
                String extra = detailed(s,
                        " The order value is " + order.valueRupees + " rupees, " + order.payment + ".",
                        " ऑर्डर का मूल्य " + order.valueRupees + " रुपये है, " + order.payment + "।",
                        " Order ki value " + order.valueRupees + " rupees hai, " + order.payment + ".");
                return Outcome.of(toneOpen(s, core) + extra + offerSentence(s));
            }
        }
    }

    /** TOOL: cancel_order, called only after a clear yes. */
    private Outcome doCancel(Session s, List<String> tools) {
        tools.add("cancel_order");
        s.toolsUsed.add("cancel_order");
        OrderStore.CancelResult result = orders.cancelOrder(s.verifiedOrderId, s.verifiedPhone);
        s.pendingAction = "NONE";
        if (result.result() == OrderStore.Cancel.CANCELLED) {
            s.events.add("Cancelled " + s.verifiedOrderId + " while it was Processing.");
            String paymentNote = "COD".equals(result.order().payment)
                    ? say(s, " Since it was Cash on Delivery, there is nothing to pay.",
                            " चूँकि यह कैश ऑन डिलीवरी था, कुछ भी भुगतान नहीं करना है।",
                            " Kyunki ye Cash on Delivery tha, kuch bhi pay nahi karna hai.")
                    : "";
            return Outcome.of(say(s,
                    "Done. Order " + s.verifiedOrderId + " is now Cancelled." + paymentNote
                            + " Anything else I can help with?",
                    "हो गया। ऑर्डर " + s.verifiedOrderId + " अब रद्द है।" + paymentNote
                            + " क्या मैं आपकी किसी और चीज़ में मदद कर सकती हूँ?",
                    "Ho gaya. Order " + s.verifiedOrderId + " ab Cancelled hai." + paymentNote
                            + " Kya main aapki kisi aur cheez mein help kar sakti hoon?"));
        }
        // The tool refused (status changed under us). Report, never override.
        s.events.add("cancel_order tool refused: " + result.result() + ".");
        return Outcome.of(toneSorry(s) + say(s,
                "I couldn't cancel that order, because it is no longer Processing.",
                "मैं वह ऑर्डर रद्द नहीं कर सकी, क्योंकि वह अब Processing में नहीं है।",
                "Main wo order cancel nahi kar saki, kyunki wo ab Processing mein nahi hai."));
    }

    /** TOOL: transfer_to_human (simulated handoff with a context card). */
    private Outcome transfer(Session s, List<String> tools, String reason) {
        tools.add("transfer_to_human");
        s.toolsUsed.add("transfer_to_human");
        s.handedOff = true;
        s.pendingAction = "NONE";
        String customer = s.customerName == null || s.customerName.isBlank()
                ? "Unknown customer" : s.customerName;
        String orderId = s.verifiedOrderId == null ? "Not verified" : s.verifiedOrderId;
        String summary = summary(s) + " Handoff reason: " + reason;
        s.handoff = new Handoff(customer, orderId, reason, summary);
        s.events.add("Transferred to a human: " + reason);
        return Outcome.ending(say(s,
                "Of course. I'm connecting you to a human colleague now, and I'm passing them your details so you won't have to repeat yourself.",
                "बिल्कुल। मैं अब आपको किसी सहयोगी से जोड़ रही हूँ, और आपका विवरण उन्हें दे रही हूँ ताकि आपको दोहराना न पड़े।",
                "Bilkul. Main ab aapko ek human colleague se connect kar rahi hoon, aur aapki details unhe de rahi hoon taaki aapko repeat na karna pade."));
    }

    // -------------------------------------------------------------- parsing

    private static final Pattern ORDER_ID =
            Pattern.compile("(?i)\\bord[\\s-]?(\\d{3})\\b");
    private static final Pattern ORDER_NUMBER =
            Pattern.compile("(?i)\\border\\s+(?:number\\s+|no\\.?\\s+|id\\s+)?(\\d{3})\\b");
    private static final Pattern BARE_ORDER =
            Pattern.compile("\\b(10[1-9]|11\\d|12\\d)\\b");
    private static final Pattern PHONE_4 = Pattern.compile("\\b(\\d{4})\\b");
    private static final Pattern NAME =
            Pattern.compile("(?i)(?:my name is|mera naam|main)\\s+([A-Za-z]+(?:\\s+[A-Za-z]+)?)");

    /** Pulls an order ID / phone suffix out of an utterance, if present. */
    private boolean absorbOrderDetails(Session s, String lower) {
        boolean found = false;
        Matcher m = ORDER_ID.matcher(lower);
        boolean orderMatched = m.find();
        if (!orderMatched) {
            m = ORDER_NUMBER.matcher(lower);
            orderMatched = m.find();
        }
        if (orderMatched) {
            s.pendingOrderId = "ORD-" + m.group(1);
            found = true;
        } else if (s.pendingOrderId == null && !"NONE".equals(s.pendingAction)) {
            Matcher bare = BARE_ORDER.matcher(lower);
            if (bare.find() && orders.exists("ORD-" + bare.group(1))) {
                s.pendingOrderId = "ORD-" + bare.group(1);
                found = true;
            }
        }
        Matcher phone = PHONE_4.matcher(lower);
        if (phone.find()) {
            s.pendingPhone = phone.group(1);
            found = true;
        }
        // A fresh order ID means any previous verification no longer applies.
        if (found && s.verifiedOrderId != null
                && s.pendingOrderId != null
                && !s.pendingOrderId.equals(s.verifiedOrderId)) {
            s.verifiedOrderId = null;
            s.verifiedPhone = null;
        }
        return found;
    }

    private void captureName(Session s, String text) {
        if (s.customerName != null && !s.customerName.isBlank()) {
            return;
        }
        Matcher m = NAME.matcher(text);
        if (m.find()) {
            String name = m.group(1).trim();
            String lowerName = name.toLowerCase();
            if (!lowerName.startsWith("aria") && name.length() > 2
                    && !containsAny(lowerName, "calling", "asking", "here", "speaking")) {
                s.customerName = name;
            }
        }
    }

    /**
     * Speech recognition often returns spoken digits as words ("one one
     * seven seven") or spaced digits ("1 1 7 7"). Collapse both into a
     * digit string so the order/phone patterns above can match.
     */
    static String normalizeSpokenDigits(String lower) {
        Map<String, String> words = Map.ofEntries(
                Map.entry("zero", "0"), Map.entry("one", "1"), Map.entry("two", "2"),
                Map.entry("three", "3"), Map.entry("four", "4"), Map.entry("five", "5"),
                Map.entry("six", "6"), Map.entry("seven", "7"), Map.entry("eight", "8"),
                Map.entry("nine", "9"));
        // Hindi digit words are deliberately excluded: "do", "teen" and "ek"
        // collide with ordinary English/Hinglish words and would corrupt
        // sentences like "cancel kar do".
        String[] tokens = lower.split("\\s+");
        StringBuilder out = new StringBuilder();
        StringBuilder digitRun = new StringBuilder();
        for (String token : tokens) {
            String clean = token.replaceAll("[^a-z0-9-]", "");
            String digit = words.get(clean);
            if (digit == null && clean.matches("\\d")) {
                digit = clean;
            }
            if (digit != null) {
                digitRun.append(digit);
            } else {
                if (digitRun.length() > 0) {
                    out.append(digitRun).append(' ');
                    digitRun.setLength(0);
                }
                out.append(token).append(' ');
            }
        }
        if (digitRun.length() > 0) {
            out.append(digitRun);
        }
        return out.toString().trim();
    }

    private boolean isYes(String lower) {
        return containsWord(lower, "yes", "yeah", "yep", "haan", "ha ji", "ji haan",
                "theek hai", "thik hai", "okay", "ok", "confirm", "kar do", "kardo",
                "bilkul", "sure", "please do", "go ahead", "हाँ", "जी हाँ", "ठीक है", "कर दो");
    }

    private boolean isNo(String lower) {
        // Word-boundary matching matters here: a plain substring search for
        // "no" also matches "now", "know" and "nothing".
        return containsWord(lower, "no", "nahi", "nahin", "mat karo", "mat karna",
                "rehne do", "don't", "do not", "not now", "cancel mat",
                "नहीं", "मत करो", "रहने दो");
    }

    private boolean containsWord(String text, String... phrases) {
        String padded = " " + text.replaceAll("[^\\p{L}']+", " ") + " ";
        for (String phrase : phrases) {
            if (padded.contains(" " + phrase + " ")) {
                return true;
            }
        }
        return false;
    }

    private boolean containsAny(String text, String... needles) {
        for (String needle : needles) {
            if (text.contains(needle)) {
                return true;
            }
        }
        return false;
    }

    private void addLine(Session s, String speaker, String text, long latencyMs) {
        s.transcript.add(new TranscriptLine(speaker, text, CLOCK.format(Instant.now()), latencyMs));
    }

    private String summary(Session s) {
        if (s.events.isEmpty()) {
            return "Customer called Aura Skincare support. Intent: " + s.intent + ".";
        }
        return String.join(" ", s.events);
    }


    // ------------------------------------------------------------ AI brain

    /**
     * Real-model turn: Llama understands the customer, but every action
     * still goes through the code-enforced tools, cancellation still needs
     * an explicit yes handled here, and policy in the system prompt is
     * backed by those same tool refusals.
     */
    private Outcome respondWithAi(Session s, String text, List<String> tools,
                                  java.util.function.Consumer<String> sentenceSink)
            throws Exception {
        String lower = normalizeSpokenDigits(text.toLowerCase());
        captureName(s, text);
        inferIntent(s, lower);

        // Cancellation confirmation is handled in code, never by the model.
        if (s.awaitingCancelConfirm && isNo(lower)) {
            s.awaitingCancelConfirm = false;
            s.pendingAction = "NONE";
            s.events.add("Customer decided not to cancel " + s.verifiedOrderId + ".");
            String reply = say(s,
                    "No problem, I have not cancelled anything. Anything else I can help with?",
                    "कोई बात नहीं, मैंने कुछ भी रद्द नहीं किया है। क्या मैं किसी और चीज़ में मदद कर सकती हूँ?",
                    "Koi baat nahi, maine kuch bhi cancel nahi kiya hai. Kya main kisi aur cheez mein help kar sakti hoon?");
            rememberAiTurn(s, text, reply);
            if (sentenceSink != null) {
                sentenceSink.accept(reply);
            }
            return Outcome.of(reply);
        }
        if (s.awaitingCancelConfirm && isYes(lower)) {
            s.awaitingCancelConfirm = false;
            Outcome done = doCancel(s, tools);
            rememberAiTurn(s, text, done.text);
            if (sentenceSink != null) {
                sentenceSink.accept(done.text);
            }
            return done;
        }

        if (s.aiMessages.isEmpty()) {
            s.aiMessages.add(systemMessage(s));
            // Seed with the greeting Aria already spoke.
            if (!s.transcript.isEmpty()) {
                s.aiMessages.add("{\"role\":\"assistant\",\"content\":"
                        + Json.quote(s.transcript.get(0).text()) + "}");
            }
        } else {
            s.aiMessages.set(0, systemMessage(s)); // settings may have changed mid-call
        }
        s.aiMessages.add("{\"role\":\"user\",\"content\":" + Json.quote(text) + "}");

        SentenceEmitter emitter = new SentenceEmitter(sentenceSink);
        for (int step = 0; step < 4; step++) {
            AiClient.ChatResult result = sentenceSink == null
                    ? ai.chat(s.aiMessages)
                    : ai.chatStream(s.aiMessages, emitter::accept);
            s.aiMessages.add(result.rawAssistantJson());
            if (result.toolCalls().isEmpty()) {
                String reply = result.content() == null ? "" : result.content().trim();
                boolean end = reply.contains("[END_CALL]");
                reply = reply.replace("[END_CALL]", "").trim();
                if (reply.isBlank()) {
                    reply = say(s, "Sorry, could you say that again?",
                            "माफ़ कीजिए, क्या आप फिर से कह सकते हैं?",
                            "Sorry, kya aap phir se keh sakte hain?");
                }
                emitter.flush();
                // Speak in the language Aria actually replied in.
                if ("Auto-detect".equals(s.settings.language())) {
                    s.language = detectLanguage(reply);
                }
                return end ? Outcome.ending(reply) : Outcome.of(reply);
            }
            for (AiClient.ToolCall call : result.toolCalls()) {
                tools.add(call.name());
                s.toolsUsed.add(call.name());
                if ("transfer_to_human".equals(call.name())) {
                    Map<String, Object> args = Json.parseObject(call.argumentsJson());
                    String reason = Json.str(args, "reason", "Customer needs a human.");
                    s.intent = "DAMAGED_ITEM".equals(s.intent) ? s.intent : "TRANSFER_TO_HUMAN";
                    Outcome handedOff = transfer(s, new ArrayList<>(), reason);
                    if (sentenceSink != null) {
                        sentenceSink.accept(handedOff.text);
                    }
                    return handedOff;
                }
                String toolResult = executeAiTool(s, call);
                s.aiMessages.add("{\"role\":\"tool\",\"tool_call_id\":"
                        + Json.quote(call.id()) + ",\"content\":"
                        + Json.quote(toolResult) + "}");
            }
        }
        String stuck = say(s,
                "I'm having trouble with that. Shall I connect you to a human colleague?",
                "मुझे इसमें कठिनाई हो रही है। क्या मैं आपको किसी सहयोगी से जोड़ दूँ?",
                "Mujhe ismein dikkat ho rahi hai. Kya main aapko ek human colleague se connect kar doon?");
        if (sentenceSink != null) {
            sentenceSink.accept(stuck);
        }
        return Outcome.of(stuck);
    }

    /** Buffers streamed tokens and emits complete sentences for TTS. */
    private static final class SentenceEmitter {
        private final java.util.function.Consumer<String> sink;
        private final StringBuilder buffer = new StringBuilder();

        SentenceEmitter(java.util.function.Consumer<String> sink) {
            this.sink = sink;
        }

        void accept(String token) {
            if (sink == null) {
                return;
            }
            buffer.append(token);
            int boundary;
            while ((boundary = sentenceBoundary(buffer)) >= 0) {
                String sentence = buffer.substring(0, boundary + 1).trim()
                        .replace("[END_CALL]", "").trim();
                buffer.delete(0, boundary + 1);
                if (!sentence.isBlank()) {
                    sink.accept(sentence);
                }
            }
        }

        void flush() {
            if (sink == null) {
                return;
            }
            String rest = buffer.toString().trim().replace("[END_CALL]", "").trim();
            buffer.setLength(0);
            if (!rest.isBlank()) {
                sink.accept(rest);
            }
        }

        private int sentenceBoundary(CharSequence text) {
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                if ((c == '.' || c == '!' || c == '?' || c == '।')
                        && i + 1 < text.length()
                        && Character.isWhitespace(text.charAt(i + 1))
                        && i >= 12) {
                    return i;
                }
            }
            return -1;
        }
    }

    private void rememberAiTurn(Session s, String userText, String reply) {
        if (s.aiMessages.isEmpty()) {
            s.aiMessages.add(systemMessage(s));
        }
        s.aiMessages.add("{\"role\":\"user\",\"content\":" + Json.quote(userText) + "}");
        s.aiMessages.add("{\"role\":\"assistant\",\"content\":" + Json.quote(reply) + "}");
    }

    private String executeAiTool(Session s, AiClient.ToolCall call) {
        Map<String, Object> args = Json.parseObject(call.argumentsJson());
        String orderId = normaliseOrderId(Json.str(args, "order_id", ""));
        String phone = Json.str(args, "phone_last4", "").replaceAll("\\D", "");
        switch (call.name()) {
            case "get_order_details" -> {
                OrderStore.LookupResult lookup = orders.getOrderDetails(orderId, phone);
                if (lookup.result() == OrderStore.Lookup.OK) {
                    s.verifiedOrderId = orderId;
                    s.verifiedPhone = phone;
                    s.customerName = lookup.order().customer;
                    s.events.add("Verified caller for " + orderId + " (AI tool call).");
                    return "{\"ok\":true,\"order\":" + lookup.order().toJson() + "}";
                }
                return "{\"ok\":false,\"error\":\"" + lookup.result()
                        + "\",\"instruction\":\"Do not reveal any order details. "
                        + "Ask the customer to re-check the "
                        + (lookup.result() == OrderStore.Lookup.ORDER_NOT_FOUND
                                ? "order ID" : "last 4 phone digits") + ".\"}";
            }
            case "cancel_order" -> {
                OrderStore.LookupResult lookup = orders.getOrderDetails(orderId, phone);
                if (lookup.result() != OrderStore.Lookup.OK) {
                    return "{\"ok\":false,\"error\":\"" + lookup.result()
                            + "\",\"instruction\":\"Verify the customer first.\"}";
                }
                s.verifiedOrderId = orderId;
                s.verifiedPhone = phone;
                s.customerName = lookup.order().customer;
                if (lookup.order().status != OrderStore.Status.PROCESSING) {
                    s.events.add("Cancellation refused in code: " + orderId
                            + " is " + lookup.order().status.label + ".");
                    return "{\"ok\":false,\"error\":\"NOT_PROCESSING\",\"status\":\""
                            + lookup.order().status.label
                            + "\",\"instruction\":\"Explain orders can be cancelled only "
                            + "while Processing. If shipped, they may refuse it at the door.\"}";
                }
                if (s.awaitingCancelConfirm && orderId.equals(s.verifiedOrderId)) {
                    // Second call after the customer said yes (Vapi mode,
                    // where Java does not see the yes itself): execute.
                    List<String> tools = new ArrayList<>();
                    Outcome done = doCancel(s, tools);
                    return "{\"ok\":true,\"cancelled\":true,\"message\":"
                            + Json.quote(done.text) + "}";
                }
                // Code-level confirmation gate: the model must ask, the
                // customer must say yes, then doCancel runs in Java.
                s.awaitingCancelConfirm = true;
                s.pendingAction = "CANCEL";
                s.intent = "CANCEL_ORDER";
                return "{\"ok\":false,\"error\":\"CONFIRMATION_REQUIRED\",\"order\":"
                        + lookup.order().toJson()
                        + ",\"instruction\":\"Repeat the order ID, item and value, "
                        + "and ask the customer to confirm cancellation with a clear yes.\"}";
            }
            case "transfer_to_human" -> {
                String reason = Json.str(args, "reason", "Customer needs a human");
                Outcome handedOff = transfer(s, new ArrayList<>(), reason);
                return "{\"ok\":true,\"handed_off\":true,\"handoff\":"
                        + s.handoff.toJson()
                        + ",\"instruction\":\"Tell the customer a human colleague "
                        + "is taking over with their details, then end the call "
                        + "politely.\" ,\"message\":" + Json.quote(handedOff.text) + "}";
            }
            default -> {
                return "{\"ok\":false,\"error\":\"UNKNOWN_TOOL\"}";
            }
        }
    }

    /**
     * Vapi mode: the model runs on Vapi's streaming pipeline (Deepgram +
     * LLM + neural voice, like the reference video), but every tool call
     * still lands here, so verification and cancellation rules stay in Java.
     */
    private final Map<String, Session> externalSessions = new HashMap<>();

    synchronized String vapiTool(String callId, String name, String argumentsJson) {
        String key = callId == null || callId.isBlank() ? "vapi-default" : callId;
        Session session = externalSessions.get(key);
        if (session == null) {
            session = sessions.get(key);
        }
        if (session == null) {
            session = startCall(Settings.from(Map.of()));
            externalSessions.put(key, session);
        }
        session.toolsUsed.add(name);
        return executeAiTool(session,
                new AiClient.ToolCall("vapi", name, argumentsJson));
    }

    synchronized String vapiSystemPrompt(Settings settings) {
        Session probe = new Session("VAPI", settings);
        probe.language = forcedLanguage(settings, Language.ENGLISH);
        Object content = Json.parseObject(systemMessage(probe)).get("content");
        return content
                + "\nYou are on a live voice call. Keep replies to 1-2 short "
                + "sentences. When a tool returns CONFIRMATION_REQUIRED, ask "
                + "the customer to confirm, and only after a clear yes call "
                + "cancel_order again with the same arguments.";
    }

    synchronized void recordExternalLine(String callId, String speaker, String text) {
        Session session = sessions.get(callId);
        if (session != null && text != null && !text.isBlank()) {
            addLine(session, speaker, text, 0);
        }
    }

    private String normaliseOrderId(String raw) {
        String cleaned = raw.toUpperCase().replaceAll("[^A-Z0-9]", "");
        if (cleaned.matches("\\d{3}")) {
            return "ORD-" + cleaned;
        }
        if (cleaned.matches("ORD\\d{3}")) {
            return "ORD-" + cleaned.substring(3);
        }
        return raw.trim().toUpperCase();
    }

    private void inferIntent(Session s, String lower) {
        if (containsAny(lower, "damaged", "broken", "cracked", "leaking", "defective",
                "toota", "kharab aaya", "टूटा", "खराब आया")) {
            s.intent = "DAMAGED_ITEM";
        } else if (containsAny(lower, "cancel", "radd", "रद्द")) {
            s.intent = "CANCEL_ORDER";
        } else if (containsAny(lower, "return", "refund", "wapas", "वापस", "रिटर्न")) {
            s.intent = "RETURN_OR_REFUND";
        } else if (containsAny(lower, "where", "track", "status", "kahan", "kab aayega",
                "कहाँ", "मेरा ऑर्डर", "mera order", "my order")) {
            s.intent = "ORDER_STATUS";
        } else if (containsAny(lower, "human", "representative", "insaan", "इंसान")) {
            s.intent = "TRANSFER_TO_HUMAN";
        }
    }

    private String systemMessage(Session s) {
        String languageRule = switch (s.settings.language()) {
            case "English" -> "Always reply in English.";
            case "Hindi" -> "Always reply in Hindi (Devanagari script).";
            case "Hinglish" -> "Always reply in Hinglish (Hindi in Roman script, mixed with English).";
            default -> "Reply in the same language the customer used: English, "
                    + "Hindi (Devanagari), or Hinglish (Roman script). Switch when they switch.";
        };
        String lengthRule = s.settings.detailed()
                ? "Give helpful detail, but stay under about 60 words."
                : "Keep replies short: one or two sentences, under about 35 words.";
        String custom = s.settings.customInstructions();
        String customRule = custom == null || custom.isBlank() ? ""
                : "\nManager's extra guidance (only where it does not conflict with "
                        + "the policies below; policy always wins): " + custom;
        String verified = s.verifiedOrderId == null ? "No order verified yet this call."
                : "Verified order this call: " + s.verifiedOrderId
                        + " (customer " + s.customerName + "). You may discuss this order.";
        String prompt = """
                You are Aria, the warm, clear voice support agent for Aura Skincare, speaking on a phone-style call. Your replies are spoken aloud: no markdown, no lists, no emojis, no headings. Say order IDs like ORD-103.
                %s
                Tone: %s — let the tone genuinely change your wording.
                %s%s
                %s

                Brand policies (the ONLY facts you may state; never invent anything else):
                - Shipping: free on orders of 499 rupees and above, otherwise 50 rupees. Delivery takes 3-5 business days.
                - Returns: within 7 days of delivery, only unopened, unused items in original packaging. Opened products cannot be returned.
                - Cancellation: only while an order is Processing. Once Shipped or Out for Delivery it cannot be cancelled, but the customer may refuse it at the door.
                - Damaged or defective items: report within 48 hours of delivery with photos, for a replacement. Always transfer_to_human for damaged items (after verifying the order if they can give details).
                - Cash on Delivery: available up to 2,500 rupees, cash or UPI at the door.
                - Discounts/offers: mention one only if the manager's guidance above includes it.
                - Skin and health questions: never give medical advice; suggest speaking to a doctor.

                Rules:
                - Before sharing any order detail, verify with get_order_details using the order ID and last 4 phone digits. Ask for whichever is missing. Never guess an order ID or digits; if speech was unclear, ask them to repeat slowly.
                - To cancel: verify first, then call cancel_order, then ask for a clear yes before it is done. Never claim an order is cancelled until the system confirms it.
                - If a question is not covered by the policies, say you do not have that information and offer a human. Never make up prices, dates, stock or processes.
                - Off-topic questions: politely bring the customer back to Aura Skincare support.
                - If the customer asks for a human, call transfer_to_human.
                - When the conversation is finished (goodbye, thanks that's all), say a warm goodbye and end your reply with [END_CALL].
                """.formatted(languageRule, s.settings.tone(), lengthRule, customRule, verified);
        return "{\"role\":\"system\",\"content\":" + Json.quote(prompt) + "}";
    }

    // --------------------------------------------------------- call records

    /** Ends a call, builds its structured record and stores it in history. */
    synchronized String endCall(String callId) {
        Session s = sessions.get(callId);
        if (s == null) {
            return "{\"error\":\"unknown call\"}";
        }
        if (s.ended && s.recordJson != null) {
            return s.recordJson;
        }
        s.ended = true;
        String resolution = s.handedOff ? "HANDED_OFF"
                : s.events.isEmpty() ? "UNRESOLVED" : "RESOLVED";
        StringBuilder tools = new StringBuilder();
        for (String tool : s.toolsUsed) {
            if (tools.length() > 0) {
                tools.append(",");
            }
            tools.append(Json.quote(tool));
        }
        StringBuilder transcript = new StringBuilder();
        for (TranscriptLine line : s.transcript) {
            if (transcript.length() > 0) {
                transcript.append(",");
            }
            transcript.append(line.toJson());
        }
        s.recordJson = "{"
                + "\"call_id\":" + Json.quote(s.id)
                + ",\"started_at\":" + Json.quote(s.startedAt.toString())
                + ",\"customer\":" + Json.quote(
                        s.customerName == null || s.customerName.isBlank()
                                ? "Unknown customer" : s.customerName)
                + ",\"customer_intent\":" + Json.quote(s.intent)
                + ",\"order_id\":" + Json.quote(
                        s.verifiedOrderId == null ? "" : s.verifiedOrderId)
                + ",\"customer_verified\":" + (s.verifiedOrderId != null)
                + ",\"resolution_status\":" + Json.quote(resolution)
                + ",\"handed_off_to_human\":" + s.handedOff
                + ",\"language\":" + Json.quote(s.language.label)
                + ",\"customer_sentiment\":" + Json.quote(sentiment(s))
                + ",\"tools_used\":[" + tools + "]"
                + ",\"voice_settings\":" + s.settings.toJson()
                + ",\"call_summary\":" + Json.quote(summary(s))
                + ",\"handoff\":" + (s.handoff == null ? "null" : s.handoff.toJson())
                + ",\"transcript\":[" + transcript + "]"
                + "}";
        finishedRecords.add(s.recordJson);
        persist(s.recordJson);
        return s.recordJson;
    }

    private String sentiment(Session s) {
        String all = s.transcript.stream()
                .filter(line -> line.speaker().equals("Customer"))
                .map(line -> line.text().toLowerCase())
                .reduce("", (a, b) -> a + " " + b);
        if (containsAny(all, "angry", "worst", "useless", "frustrated", "gussa",
                "bahut kharab", "pathetic", "complaint")) {
            return "NEGATIVE";
        }
        if (containsAny(all, "thank", "great", "shukriya", "dhanyavaad", "awesome")) {
            return "POSITIVE";
        }
        return "NEUTRAL";
    }

    synchronized String historyJson() {
        return "[" + String.join(",", finishedRecords) + "]";
    }

    /** Section 4, Option A: manager dashboard aggregates over call history. */
    synchronized String dashboardJson() {
        int total = finishedRecords.size();
        int resolved = 0;
        int handedOff = 0;
        Map<String, Integer> intents = new LinkedHashMap<>();
        List<String> followUps = new ArrayList<>();
        for (String raw : finishedRecords) {
            Map<String, Object> record = Json.parseObject(raw);
            String resolution = Json.str(record, "resolution_status", "");
            if ("RESOLVED".equals(resolution)) {
                resolved++;
            }
            if (Boolean.TRUE.equals(record.get("handed_off_to_human"))) {
                handedOff++;
                followUps.add(Json.quote(Json.str(record, "call_id", "")
                        + " · " + Json.str(record, "customer", "")
                        + " · " + Json.str(record, "customer_intent", "")));
            }
            intents.merge(Json.str(record, "customer_intent", "GENERAL"), 1, Integer::sum);
        }
        int resolvedPct = total == 0 ? 0 : Math.round(100f * resolved / total);
        StringBuilder intentJson = new StringBuilder();
        intents.entrySet().stream()
                .sorted((a, b) -> b.getValue() - a.getValue())
                .forEach(e -> {
                    if (intentJson.length() > 0) {
                        intentJson.append(",");
                    }
                    intentJson.append("{\"intent\":").append(Json.quote(e.getKey()))
                            .append(",\"count\":").append(e.getValue()).append("}");
                });
        return "{\"total_calls\":" + total
                + ",\"resolved\":" + resolved
                + ",\"resolved_percent\":" + resolvedPct
                + ",\"handed_off\":" + handedOff
                + ",\"top_intents\":[" + intentJson + "]"
                + ",\"follow_ups\":[" + String.join(",", followUps) + "]}";
    }

    private void persist(String recordJson) {
        try {
            Files.createDirectories(callLogFile.toAbsolutePath().getParent());
            Files.writeString(callLogFile, recordJson + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ignored) {
            // History still works in memory; a read-only disk must not break calls.
        }
    }

    private void loadFinishedRecords() {
        try {
            if (Files.exists(callLogFile)) {
                for (String line : Files.readAllLines(callLogFile, StandardCharsets.UTF_8)) {
                    if (!line.isBlank()) {
                        finishedRecords.add(line.trim());
                        callCounter.incrementAndGet();
                    }
                }
            }
        } catch (IOException ignored) {
            // Start with empty history rather than failing to boot.
        }
    }
}

package com.example.voice_assistant.service;

import com.example.voice_assistant.properties.LiveVoiceProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

@Service
public class GeminiLiveBridgeService {
    private static final Logger log = LoggerFactory.getLogger(GeminiLiveBridgeService.class);
    private static final long PROMPT_QUEUE_TIMEOUT_MS = 6000L;
    private static final String LIVE_ENDPOINT =
            "wss://generativelanguage.googleapis.com/ws/"
                    + "google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent";

    private final OkHttpClient httpClient;
    private final LiveVoiceProperties properties;
    private final ObjectMapper objectMapper;
    private final Map<String, LiveSession> sessions = new ConcurrentHashMap<>();
    private final Map<String, String> resumptionHandles = new ConcurrentHashMap<>();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "gemini-live-prompt-timer");
        thread.setDaemon(true);
        return thread;
    });

    public GeminiLiveBridgeService(LiveVoiceProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.httpClient = new OkHttpClient.Builder()
                .pingInterval(20, TimeUnit.SECONDS)
                .build();
    }

    @PreDestroy
    public void shutdown() {
        scheduler.shutdownNow();
    }

    public void open(String clientId, Consumer<JsonNode> clientEvents, Consumer<byte[]> audioChunks) {
        open(clientId, "cooking", clientId, clientEvents, audioChunks);
    }

    /**
     * Opens a Gemini 4 Live session in either cooking mode (speech-to-speech + cooking tools) or
     * ingredients mode (realtime STT + a single ingredient_action tool). The Live model only
     * accepts AUDIO output, so ingredients mode discards the generated PCM - the card
     * announcements are spoken by Google Cloud TTS instead.
     */
    public void open(String clientId, String mode, Consumer<JsonNode> clientEvents,
                     Consumer<byte[]> audioChunks) {
        open(clientId, mode, clientId, clientEvents, audioChunks);
    }

    public void open(String clientId, String mode, String resumptionKey,
                     Consumer<JsonNode> clientEvents, Consumer<byte[]> audioChunks) {
        open(clientId, mode, resumptionKey, "en", clientEvents, audioChunks);
    }

    public void open(String clientId, String mode, String resumptionKey, String preferredLanguage,
                     Consumer<JsonNode> clientEvents, Consumer<byte[]> audioChunks) {
        String apiKey = properties.getApiKey();
        if (apiKey == null || apiKey.isBlank()) {
            log.error("Gemini Live is not configured; voice.live.api-key is blank (AI_API_KEY)");
            clientEvents.accept(error("Voice assistant is not configured on the server.", true));
            return;
        }

        String normalizedLang = normalizeLanguage(preferredLanguage);
        String effectiveKey = (resumptionKey == null || resumptionKey.isBlank()) ? clientId : resumptionKey;
        LiveSession session = new LiveSession(mode, effectiveKey, normalizedLang, clientEvents, audioChunks);
        LiveSession previous = sessions.put(clientId, session);
        if (previous != null) previous.close();

        String url = LIVE_ENDPOINT + "?key="
                + URLEncoder.encode(apiKey, StandardCharsets.UTF_8);

        log.info("Opening Gemini Live for client {} (mode={}, lang={}, model={}, keyLength={}, resuming={})",
                clientId, mode, normalizedLang, modelName(), apiKey.length(), resumptionHandles.containsKey(effectiveKey));
        Request request = new Request.Builder().url(url).build();
        session.socket = httpClient.newWebSocket(request, session);
    }

    public void updateLanguage(String clientId, String languageCode) {
        LiveSession session = sessions.get(clientId);
        if (session == null || !session.ready || session.socket == null) {
            return;
        }
        String lang = normalizeLanguage(languageCode);
        session.preferredLanguage = lang;
        if ("ingredients".equalsIgnoreCase(session.mode)) {
            return;
        }
        String name = languageDisplayName(lang);
        try {
            sendPrompt(clientId, "AUDIO LANGUAGE CHANGED: From now on, SPEAK your audio replies "
                    + "ONLY in " + name + ". Translate all cooking instructions naturally into spoken "
                    + name + " while keeping exact quantities, temperatures, stove numbers, and timers.");
        } catch (RuntimeException e) {
            log.warn("Could not update voice language for client {}: {}", clientId, safeMessage(e));
        }
    }

    static String normalizeLanguage(String code) {
        if (code == null || code.isBlank()) return "en";
        String lower = code.trim().toLowerCase();
        if (lower.startsWith("hi")) return "hi";
        if (lower.startsWith("te")) return "te";
        return "en";
    }

    static String languageDisplayName(String code) {
        return switch (normalizeLanguage(code)) {
            case "hi" -> "Hindi (हिन्दी)";
            case "te" -> "Telugu (తెలుగు)";
            default -> "English";
        };
    }

    public void sendAudio(String clientId, byte[] pcm) {
        LiveSession session = sessions.get(clientId);
        if (session == null || !session.ready || session.socket == null) {
            return;
        }
        Map<String, Object> audio = Map.of(
                "data", Base64.getEncoder().encodeToString(pcm),
                "mimeType", "audio/pcm;rate=16000");
        try {
            if ("mediaChunks".equalsIgnoreCase(properties.getAudioInputFormat())) {
                send(session, Map.of("realtimeInput", Map.of("mediaChunks", List.of(audio))));
            } else {
                send(session, Map.of("realtimeInput", Map.of("audio", audio)));
            }
        } catch (RuntimeException e) {
            log.warn("[LIVE] Dropping PCM chunk for client {} (mode={}): {}",
                    clientId, session.mode, safeMessage(e));
        }
    }

    public void sendAudioStreamEnd(String clientId) {
        LiveSession session = sessions.get(clientId);
        if (session == null || !session.ready || session.socket == null) {
            return;
        }
        try {
            send(session, Map.of("realtimeInput", Map.of("audioStreamEnd", true)));
            log.info("[LIVE] Sent audioStreamEnd for client {} (mode={})", clientId, session.mode);
        } catch (RuntimeException e) {
            log.warn("[LIVE] Failed to send audioStreamEnd for client {}: {}", clientId, safeMessage(e));
        }
    }

    public void sendText(String clientId, String text) {
        LiveSession session = requireReady(clientId);
        sendClientText(session, text);
    }

    /** Sends an unsolicited prompt (e.g. a timer alert or step update). If Gemini is mid-turn,
     *  the prompt waits briefly for TURN_COMPLETE / INTERRUPTED so it does not cut off speech. */
    public void sendPrompt(String clientId, String text) {
        LiveSession session = requireReady(clientId);
        if (session.turnInFlight.get()) {
            session.queuedPrompts.add(text);
            schedulePromptFlush(session);
            return;
        }
        sendClientText(session, text);
    }

    private void sendClientText(LiveSession session, String text) {
        send(session, Map.of("clientContent", Map.of(
                "turns", List.of(Map.of("role", "user", "parts", List.of(Map.of("text", text)))),
                "turnComplete", true)));
    }

    private void schedulePromptFlush(LiveSession session) {
        synchronized (session) {
            if (session.queuedPromptTimer != null && !session.queuedPromptTimer.isDone()) {
                return;
            }
            session.queuedPromptTimer = scheduler.schedule(
                    () -> flushQueuedPrompts(session),
                    PROMPT_QUEUE_TIMEOUT_MS,
                    TimeUnit.MILLISECONDS);
        }
    }

    private void flushQueuedPrompts(LiveSession session) {
        ScheduledFuture<?> timer;
        synchronized (session) {
            timer = session.queuedPromptTimer;
            session.queuedPromptTimer = null;
        }
        if (timer != null) timer.cancel(false);
        if (!session.ready || session.socket == null) {
            session.queuedPrompts.clear();
            return;
        }
        String next;
        while ((next = session.queuedPrompts.poll()) != null) {
            try {
                sendClientText(session, next);
            } catch (RuntimeException e) {
                log.warn("Could not flush queued Gemini Live prompt: {}", safeMessage(e));
                return;
            }
        }
    }

    public void sendToolResponses(String clientId, List<Map<String, Object>> responses) {
        LiveSession session = requireReady(clientId);
        send(session, Map.of("toolResponse", Map.of("functionResponses", responses)));
    }

    public void close(String clientId) {
        LiveSession session = sessions.remove(clientId);
        if (session != null) {
            session.close();
            if (clientId.equals(session.resumptionKey)) {
                resumptionHandles.remove(session.resumptionKey);
            }
        }
    }

    public void clearResumptionHandle(String resumptionKey) {
        if (resumptionKey != null && !resumptionKey.isBlank()) {
            resumptionHandles.remove(resumptionKey);
        }
    }

    private LiveSession requireReady(String clientId) {
        LiveSession session = sessions.get(clientId);
        if (session == null || !session.ready || session.socket == null) {
            throw new IllegalStateException("Gemini Live session is not ready.");
        }
        return session;
    }

    private void send(LiveSession session, Object payload) {
        try {
            String json = objectMapper.writeValueAsString(payload);
            synchronized (session) {
                if (!session.socket.send(json)) {
                    throw new IllegalStateException("The Gemini Live socket is closed.");
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException("Could not send data to Gemini Live.", e);
        }
    }

    Map<String, Object> setupPayload(String mode, String resumptionKey) {
        return setupPayload(mode, resumptionKey, "en");
    }

    Map<String, Object> setupPayload(String mode, String resumptionKey, String preferredLanguage) {
        if ("ingredients".equalsIgnoreCase(mode)) {
            return ingredientsSetupPayload();
        }
        return cookingSetupPayload(resumptionKey, preferredLanguage);
    }

    private Map<String, Object> generationConfig() {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("responseModalities", List.of("AUDIO"));
        config.put("speechConfig", Map.of("voiceConfig", Map.of(
                "prebuiltVoiceConfig", Map.of("voiceName", properties.getVoiceName()))));
        String thinkingLevel = properties.getThinkingLevel();
        if (thinkingLevel != null && !thinkingLevel.isBlank()) {
            config.put("thinkingConfig", Map.of("thinkingLevel", thinkingLevel.trim()));
        }
        return config;
    }

    private String modelName() {
        return properties.getModel().startsWith("models/")
                ? properties.getModel()
                : "models/" + properties.getModel();
    }

    private Map<String, Object> ingredientsSetupPayload() {
        // Deliberately NO tool/function declarations in ingredients mode: Gemini Live fires a
        // new turn after every toolResponse, which caused an infinite ingredient_action(OKAY)
        // loop on device. The Flutter app matches OKAY/NEXT directly from INPUT_TRANSCRIPT
        // while still using Gemini 4 Live's unlimited multilingual realtime STT.
        String instructions = """
                You are a silent realtime speech-to-text listener for an ingredient checklist. \
                Do not answer questions, do not give instructions, and do not speak back.
                """;

        Map<String, Object> setup = new LinkedHashMap<>();
        setup.put("model", modelName());
        setup.put("generationConfig", generationConfig());
        setup.put("systemInstruction", Map.of("parts", List.of(Map.of("text", instructions))));
        setup.put("inputAudioTranscription", Map.of());
        return Map.of("setup", setup);
    }

    private Map<String, Object> cookingSetupPayload(String resumptionKey, String preferredLanguage) {
        String langName = languageDisplayName(preferredLanguage);
        Map<String, Object> commandProperties = new LinkedHashMap<>();
        commandProperties.put("command", Map.of(
                "type", "STRING",
                "description", "The requested kitchen command. Use TIMER_YES with timerSeconds "
                        + "whenever the user asks to start or set a timer (e.g. 300 for 5 minutes).",
                "enum", List.of("NEXT", "WAIT", "EXTEND_TIMER", "TIMER_YES", "TIMER_NO",
                        "REPEAT", "STOP", "REMOVE", "FREE_USER", "REMAINING_ITEMS", "HELP")));
        commandProperties.put("stoveIndex", Map.of("type", "INTEGER"));
        commandProperties.put("stoveIndices", Map.of("type", "ARRAY", "items", Map.of("type", "INTEGER")));
        commandProperties.put("dishName", Map.of("type", "STRING"));
        commandProperties.put("ingredientName", Map.of("type", "STRING"));
        commandProperties.put("ingredientNames", Map.of("type", "ARRAY", "items", Map.of("type", "STRING")));
        commandProperties.put("timerSeconds", Map.of("type", "INTEGER"));
        commandProperties.put("helpResponse", Map.of("type", "STRING"));

        Map<String, Object> functionDeclaration = Map.of(
                "name", "execute_cooking_command",
                "description", "Apply one cooking-session or ingredient-list command.",
                "parameters", Map.of(
                        "type", "OBJECT",
                        "properties", commandProperties,
                        "required", List.of("command")));
        Map<String, Object> readyDeclaration = Map.of(
                "name", "confirm_cooking_ready",
                "description", "Notify the app that the user confirmed they are ready to start cooking.",
                "parameters", Map.of("type", "OBJECT", "properties", Map.of()));

        String instructions = """
                You are Virasoi, a warm, concise hands-free cooking assistant. \
                SPEAKING AUDIO LANGUAGE: Always SPEAK your audio replies strictly in %s. \
                Even when a cooking step or tool response arrives in English, translate it \
                naturally and speak it aloud in %s while preserving exact quantities, \
                ingredients, temperatures, stove numbers, and timer durations. Understand \
                English, Hindi, Telugu, and code-mixed speech naturally. \
                When given a cooking step or session state update (either via prompt or a tool \
                response), rephrase it naturally in 1-2 short spoken sentences. \
                Listen to the user's response and immediately react using execute_cooking_command \
                for cooking actions, timers, ingredient removal, repeat, and session controls (or \
                confirm_cooking_ready when they confirm readiness). If the user asks to repeat \
                (for example "repeat", "say that again", "दोहराओ", "మళ్లీ చెప్పు"), call \
                execute_cooking_command with command=REPEAT. Whenever the user asks to \
                start or set a timer, ALWAYS call execute_cooking_command with command=TIMER_YES \
                and timerSeconds=<seconds> BEFORE confirming. When a timer finishes, clearly tell \
                the user which recipe/dish and step number the timer was for, ask if they need \
                more time and how many minutes to add, and offer to move to the next step. If they \
                ask for more minutes, call execute_cooking_command with command=EXTEND_TIMER and \
                timerSeconds=<minutes * 60>. Speak each updated step once; do not claim an action \
                or timer succeeded unless the tool confirms it with success=true. \
                CRITICAL: Call execute_cooking_command AT MOST ONCE per user utterance (unless \
                the user clearly states two distinct actions together, such as "I am free and \
                stove 1 is done"). After receiving a toolResponse, read its message naturally \
                once and STOP SILENTLY - NEVER call NEXT or FREE_USER again until the user \
                speaks a new command. After calling confirm_cooking_ready, wait silently for the \
                first cooking step prompt instead of asking if they are ready again. Whenever \
                the user asks to start, set, or reset a timer (for example "start a timer for \
                10 minutes"), ALWAYS call execute_cooking_command with command=TIMER_YES and \
                timerSeconds=<seconds> immediately. \
                CORE LOCKING RULES: Every step is tagged STOVE (locks one stove), USER_ACTION \
                (locks the cook's hands), STOVE_AND_USER (locks BOTH one stove and the cook's \
                hands), or PASSIVE (locks nothing). When the user says "I am free" or "stove 1 is \
                not done, I am free" during a STOVE_AND_USER step, call ONLY \
                execute_cooking_command with command=FREE_USER (never NEXT); that unlocks only \
                the cook's hands, keeps the stove locked on the current dish, and lets the \
                scheduler assign a USER_ACTION step from another dish. Only call \
                execute_cooking_command with command=NEXT and stoveIndex=<N> when the user \
                confirms that stove <N>'s task is actually finished.
                """.formatted(langName, langName);

        Map<String, Object> setup = new LinkedHashMap<>();
        setup.put("model", modelName());
        setup.put("generationConfig", generationConfig());
        setup.put("systemInstruction", Map.of("parts", List.of(Map.of("text", instructions))));
        setup.put("tools", List.of(Map.of(
                "functionDeclarations", List.of(functionDeclaration, readyDeclaration))));
        setup.put("inputAudioTranscription", Map.of());
        setup.put("outputAudioTranscription", Map.of());
        String savedHandle = resumptionKey == null ? null : resumptionHandles.get(resumptionKey);
        setup.put("sessionResumption", savedHandle != null && !savedHandle.isBlank()
                ? Map.of("handle", savedHandle)
                : Map.of());
        return Map.of("setup", setup);
    }

    private void handleServerMessage(LiveSession session, JsonNode message) {
        JsonNode upstreamError = message.path("error");
        if (!upstreamError.isMissingNode()) {
            String details = upstreamError.isObject()
                    ? upstreamError.path("message").asText("")
                    : upstreamError.asText("");
            log.warn("Gemini Live rejected the session (full error={})", upstreamError);
            session.reportFailure(error(details.isBlank()
                    ? "Could not start the voice session."
                    : "Voice session error: " + details, true));
            return;
        }

        if (message.has("setupComplete")) {
            session.ready = true;
            log.info("Gemini Live setup complete (mode={})", session.mode);
            session.clientEvents.accept(objectMapper.createObjectNode().put("type", "connected"));
            return;
        }

        JsonNode resumption = message.path("sessionResumptionUpdate");
        if (resumption.isObject()) {
            boolean resumable = resumption.path("resumable").asBoolean(false);
            String newHandle = resumption.path("newHandle").asText("");
            if (resumable && !newHandle.isBlank()) {
                resumptionHandles.put(session.resumptionKey, newHandle);
            }
            return;
        }

        JsonNode goAway = message.path("goAway");
        if (goAway.isObject()) {
            String timeLeft = goAway.path("timeLeft").asText("");
            log.warn("Gemini Live session expiring soon (mode={}, timeLeft={})", session.mode, timeLeft);
            session.clientEvents.accept(objectMapper.createObjectNode()
                    .put("type", "session_expiring")
                    .put("timeLeft", timeLeft));
            return;
        }

        JsonNode toolCall = message.path("toolCall");
        if (toolCall.isObject()) {
            log.info("[LIVE] ToolCall received (mode={}, count={})",
                    session.mode, toolCall.path("functionCalls").size());
            session.clientEvents.accept(toolCall);
            return;
        }

        JsonNode content = message.path("serverContent");
        if (!content.isObject()) return;

        if (content.path("interrupted").asBoolean()) {
            session.turnInFlight.set(false);
            session.clientEvents.accept(objectMapper.createObjectNode().put("type", "INTERRUPTED"));
            flushQueuedPrompts(session);
        }
        forwardTranscript(session, content.path("inputTranscription"), "INPUT_TRANSCRIPT");
        forwardTranscript(session, content.path("interimInputTranscription"), "INTERIM_INPUT_TRANSCRIPT");
        if (!"ingredients".equalsIgnoreCase(session.mode)) {
            JsonNode out = content.path("outputTranscription");
            if (!out.path("text").asText("").isBlank()) {
                session.turnInFlight.set(true);
            }
            forwardTranscript(session, out, "OUTPUT_TRANSCRIPT");
        }

        JsonNode parts = content.path("modelTurn").path("parts");
        if (parts.isArray()) {
            if (!parts.isEmpty()) session.turnInFlight.set(true);
            for (JsonNode part : parts) {
                JsonNode inlineData = part.path("inlineData");
                String encoded = inlineData.path("data").asText("");
                if (!encoded.isEmpty() && !"ingredients".equalsIgnoreCase(session.mode)) {
                    try {
                        byte[] pcm = Base64.getDecoder().decode(encoded);
                        session.audioChunks.accept(pcm);
                    } catch (IllegalArgumentException e) {
                        session.clientEvents.accept(error("Gemini Live returned invalid audio data.", false));
                    }
                }
            }
        }
        if (content.path("turnComplete").asBoolean()) {
            session.turnInFlight.set(false);
            session.clientEvents.accept(objectMapper.createObjectNode().put("type", "TURN_COMPLETE"));
            flushQueuedPrompts(session);
        }
    }

    private void forwardTranscript(LiveSession session, JsonNode transcription, String type) {
        String text = transcription.path("text").asText("");
        if (!text.isBlank()) {
            session.clientEvents.accept(objectMapper.createObjectNode()
                    .put("type", type)
                    .put("text", text));
        }
    }

    private JsonNode error(String message) {
        return error(message, false);
    }

    private JsonNode error(String message, boolean fatal) {
        return objectMapper.createObjectNode()
                .put("type", "error")
                .put("message", message)
                .put("fatal", fatal);
    }

    static boolean isFatalCloseCode(int code, String reason) {
        if (code == 1003 || code == 1007) {
            return true;
        }
        if (code == 1008) {
            // Gemini closes quiet sessions with 1008 "inactivity", and briefly rejects fast
            // reconnects with 1008 "already connected to an existing client". Both are recoverable.
            if (reason == null) return true;
            String lower = reason.toLowerCase();
            return !lower.contains("inactivity") && !lower.contains("already connected");
        }
        return false;
    }

    static boolean shouldClearResumptionHandle(int code, String reason) {
        if (isFatalCloseCode(code, reason)) {
            return true;
        }
        return code == 1008
                && reason != null
                && reason.toLowerCase().contains("already connected");
    }

    private static String safeMessage(Throwable failure) {
        Throwable cause = failure.getCause() == null ? failure : failure.getCause();
        String message = cause.getMessage();
        return message == null || message.isBlank() ? cause.getClass().getSimpleName() : message;
    }

    private final class LiveSession extends WebSocketListener {
        private final String mode;
        private final String resumptionKey;
        private volatile String preferredLanguage;
        private final Consumer<JsonNode> clientEvents;
        private final Consumer<byte[]> audioChunks;
        private final AtomicBoolean failureReported = new AtomicBoolean();
        private final AtomicBoolean turnInFlight = new AtomicBoolean();
        private final Queue<String> queuedPrompts = new ConcurrentLinkedQueue<>();
        private volatile ScheduledFuture<?> queuedPromptTimer;
        private volatile WebSocket socket;
        private volatile boolean ready;
        private volatile boolean closeRequested;

        private LiveSession(String mode, String resumptionKey, String preferredLanguage,
                            Consumer<JsonNode> clientEvents,
                            Consumer<byte[]> audioChunks) {
            this.mode = mode;
            this.resumptionKey = resumptionKey;
            this.preferredLanguage = preferredLanguage;
            this.clientEvents = clientEvents;
            this.audioChunks = audioChunks;
        }

        @Override
        public void onOpen(WebSocket webSocket, Response response) {
            socket = webSocket;
            log.info("Gemini Live transport opened (mode={})", mode);
            try {
                String setup = objectMapper.writeValueAsString(setupPayload(mode, resumptionKey, preferredLanguage));
                if (!webSocket.send(setup)) {
                    throw new IllegalStateException("The setup message could not be queued.");
                }
                log.info("Gemini Live setup sent (mode={}, bytes={})", mode, setup.length());
            } catch (Exception e) {
                reportFailure(error("Could not start voice assistant: " + safeMessage(e), true));
                webSocket.cancel();
            }
        }

        @Override
        public void onMessage(WebSocket webSocket, String text) {
            handleIncoming(text);
        }

        @Override
        public void onMessage(WebSocket webSocket, ByteString bytes) {
            // Gemini Live sends its JSON control frames as binary messages.
            handleIncoming(bytes.utf8());
        }

        private void handleIncoming(String json) {
            try {
                handleServerMessage(this, objectMapper.readTree(json));
            } catch (Exception e) {
                log.warn("[LIVE] Failed to process incoming event (mode={}): {}", mode, safeMessage(e));
                clientEvents.accept(error("Could not process a voice event."));
            }
        }

        @Override
        public void onClosing(WebSocket webSocket, int code, String reason) {
            log.info("Gemini Live closing (mode={}, code={}, reason={})", mode, code, reason);
            webSocket.close(1000, null);
        }

        @Override
        public void onClosed(WebSocket webSocket, int code, String reason) {
            ready = false;
            log.info("Gemini Live closed (mode={}, code={}, reason={})", mode, code, reason);
            if (!closeRequested) {
                boolean fatal = isFatalCloseCode(code, reason);
                if (shouldClearResumptionHandle(code, reason)) {
                    resumptionHandles.remove(resumptionKey);
                }
                String details = reason == null || reason.isBlank()
                        ? "connection closed with code " + code
                        : "connection closed with code " + code + ": " + reason;
                reportFailure(error("Voice connection lost: " + details, fatal));
            }
        }

        @Override
        public void onFailure(WebSocket webSocket, Throwable error, Response response) {
            ready = false;
            String httpDetails = response == null
                    ? ""
                    : " (http=" + response.code() + " " + response.message() + ")";
            log.info("Gemini Live error event (mode={}){}: {}", mode, httpDetails, safeMessage(error));
            reportFailure(error("Voice connection failed: " + safeMessage(error) + httpDetails, false));
        }

        private void reportFailure(JsonNode event) {
            ready = false;
            ScheduledFuture<?> timer = queuedPromptTimer;
            if (timer != null) timer.cancel(false);
            queuedPrompts.clear();
            if (failureReported.compareAndSet(false, true)) {
                log.warn("Gemini Live session failed: {}", event.path("message").asText(""));
                clientEvents.accept(event);
            }
        }

        private void close() {
            ready = false;
            closeRequested = true;
            ScheduledFuture<?> timer = queuedPromptTimer;
            if (timer != null) timer.cancel(false);
            queuedPrompts.clear();
            WebSocket current = socket;
            if (current != null) current.close(1000, "Client disconnected");
        }
    }

    // Package-private test hooks for unit testing prompt queuing, resumption, and setup payloads.
    void registerSessionForTest(String clientId, String mode, String resumptionKey,
                                WebSocket socket, Consumer<JsonNode> clientEvents,
                                Consumer<byte[]> audioChunks) {
        LiveSession session = new LiveSession(mode, resumptionKey, "en", clientEvents, audioChunks);
        session.socket = socket;
        session.ready = true;
        sessions.put(clientId, session);
    }

    void handleServerMessageForTest(String clientId, String json) throws Exception {
        LiveSession session = sessions.get(clientId);
        if (session == null) throw new IllegalStateException("No test session for " + clientId);
        handleServerMessage(session, objectMapper.readTree(json));
    }

    String savedResumptionHandleForTest(String resumptionKey) {
        return resumptionHandles.get(resumptionKey);
    }
}

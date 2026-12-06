package com.example.voice_assistant.service;

import com.example.voice_assistant.properties.LiveVoiceProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

@Service
public class GeminiLiveBridgeService {
    private static final String LIVE_ENDPOINT =
            "wss://generativelanguage.googleapis.com/ws/"
                    + "google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent";

    private final HttpClient httpClient = HttpClient.newHttpClient();
    private final LiveVoiceProperties properties;
    private final ObjectMapper objectMapper;
    private final Map<String, LiveSession> sessions = new ConcurrentHashMap<>();

    public GeminiLiveBridgeService(LiveVoiceProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    public void open(String clientId, Consumer<JsonNode> clientEvents, Consumer<byte[]> audioChunks) {
        open(clientId, "cooking", clientEvents, audioChunks);
    }

    /**
     * Opens a Gemini 4 Live session in either cooking mode (speech-to-speech + cooking tools) or
     * ingredients mode (realtime STT + a single ingredient_action tool). Ingredients mode uses
     * TEXT responses because the card announcements are spoken by Google Cloud TTS instead.
     */
    public void open(String clientId, String mode, Consumer<JsonNode> clientEvents,
                     Consumer<byte[]> audioChunks) {
        String apiKey = properties.getApiKey();
        if (apiKey == null || apiKey.isBlank()) {
            clientEvents.accept(error("Gemini Live is not configured. Set AI_API_KEY."));
            return;
        }

        LiveSession session = new LiveSession(mode, clientEvents, audioChunks);
        LiveSession previous = sessions.put(clientId, session);
        if (previous != null) previous.close();

        URI uri = URI.create(LIVE_ENDPOINT + "?key="
                + URLEncoder.encode(apiKey, StandardCharsets.UTF_8));

        httpClient.newWebSocketBuilder()
                .buildAsync(uri, session)
                .whenComplete((socket, failure) -> {
                    if (failure != null) {
                        sessions.remove(clientId, session);
                        session.reportFailure(
                                error("Could not connect to Gemini Live: " + safeMessage(failure)));
                    } else {
                        session.socket = socket;
                    }
                });
    }

    public void sendAudio(String clientId, byte[] pcm) {
        LiveSession session = requireReady(clientId);
        Map<String, Object> audio = Map.of(
                "data", Base64.getEncoder().encodeToString(pcm),
                "mimeType", "audio/pcm;rate=16000");
        send(session, Map.of("realtimeInput", Map.of("audio", audio)));
    }

    public void sendText(String clientId, String text) {
        LiveSession session = requireReady(clientId);
        send(session, Map.of("clientContent", Map.of(
                "turns", List.of(Map.of("role", "user", "parts", List.of(Map.of("text", text)))),
                "turnComplete", true)));
    }

    public void sendToolResponses(String clientId, List<Map<String, Object>> responses) {
        LiveSession session = requireReady(clientId);
        send(session, Map.of("toolResponse", Map.of("functionResponses", responses)));
    }

    public void close(String clientId) {
        LiveSession session = sessions.remove(clientId);
        if (session != null) session.close();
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
            synchronized (session) {
                session.socket.sendText(objectMapper.writeValueAsString(payload), true);
            }
        } catch (Exception e) {
            throw new IllegalStateException("Could not send data to Gemini Live.", e);
        }
    }

    private Map<String, Object> setupPayload(String mode) {
        if ("ingredients".equalsIgnoreCase(mode)) {
            return ingredientsSetupPayload();
        }
        return cookingSetupPayload();
    }

    private String modelName() {
        return properties.getModel().startsWith("models/")
                ? properties.getModel()
                : "models/" + properties.getModel();
    }

    private Map<String, Object> ingredientsSetupPayload() {
        Map<String, Object> actionProperties = new LinkedHashMap<>();
        actionProperties.put("action", Map.of(
                "type", "STRING",
                "description", "OKAY when the user has the current ingredient; NEXT when they "
                        + "want to skip it and see it again later.",
                "enum", List.of("OKAY", "NEXT")));

        Map<String, Object> functionDeclaration = Map.of(
                "name", "ingredient_action",
                "description", "Record the user's decision about the current ingredient card.",
                "parameters", Map.of(
                        "type", "OBJECT",
                        "properties", actionProperties,
                        "required", List.of("action")));

        String instructions = """
                You are Virasoi, the ingredient checklist assistant. The app shows exactly one \
                ingredient card at a time. When the user says they have it ("okay", "yes", \
                "got it", "I have it", "done"), call ingredient_action with action OKAY. When \
                the user says skip, next, later, or not now, call ingredient_action with action \
                NEXT. If the user says anything else, do not guess: briefly ask "Do you have \
                it? Say okay or next." Do not answer cooking questions on this screen. Always \
                call the tool for OKAY/NEXT and never claim the action succeeded without it.
                """;

        Map<String, Object> setup = new LinkedHashMap<>();
        setup.put("model", modelName());
        setup.put("generationConfig", Map.of(
                "responseModalities", List.of("TEXT"),
                "thinkingConfig", Map.of("thinkingLevel", properties.getThinkingLevel())));
        setup.put("systemInstruction", Map.of("parts", List.of(Map.of("text", instructions))));
        setup.put("tools", List.of(Map.of(
                "functionDeclarations", List.of(functionDeclaration))));
        setup.put("inputAudioTranscription", Map.of());
        setup.put("outputAudioTranscription", Map.of());
        return Map.of("setup", setup);
    }

    private Map<String, Object> cookingSetupPayload() {
        Map<String, Object> commandProperties = new LinkedHashMap<>();
        commandProperties.put("command", Map.of(
                "type", "STRING",
                "description", "The requested kitchen command.",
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
                You are Virasoi, a warm, concise hands-free cooking assistant. Speak naturally and \
                clearly in the language the user uses. Automatically detect and respond in the \
                user's language, including English, Hindi, Bengali, Telugu, Marathi, Tamil, Urdu, \
                Gujarati, Kannada, Malayalam, Punjabi, Odia, Assamese, and other Indian languages, \
                as well as code-mixed speech and 70+ other languages. Never require a locale tag. \
                Use execute_cooking_command for cooking actions, timers, ingredient removal, and \
                session controls. Do not claim an action succeeded unless the tool confirms it. \
                Keep spoken cooking instructions brief and easy to follow.
                """;

        Map<String, Object> setup = new LinkedHashMap<>();
        setup.put("model", modelName());
        setup.put("generationConfig", Map.of(
                "responseModalities", List.of("AUDIO"),
                "speechConfig", Map.of("voiceConfig", Map.of(
                        "prebuiltVoiceConfig", Map.of("voiceName", properties.getVoiceName()))),
                "thinkingConfig", Map.of("thinkingLevel", properties.getThinkingLevel())));
        setup.put("systemInstruction", Map.of("parts", List.of(Map.of("text", instructions))));
        setup.put("tools", List.of(Map.of(
                "functionDeclarations", List.of(functionDeclaration, readyDeclaration))));
        setup.put("inputAudioTranscription", Map.of());
        setup.put("outputAudioTranscription", Map.of());
        return Map.of("setup", setup);
    }

    private void handleServerMessage(LiveSession session, JsonNode message) {
        JsonNode upstreamError = message.path("error");
        if (!upstreamError.isMissingNode()) {
            String details = upstreamError.isObject()
                    ? upstreamError.path("message").asText("")
                    : upstreamError.asText("");
            session.reportFailure(error(details.isBlank()
                    ? "Gemini Live rejected the session setup."
                    : "Gemini Live rejected the request: " + details));
            return;
        }

        if (message.has("setupComplete")) {
            session.ready = true;
            session.clientEvents.accept(objectMapper.createObjectNode().put("type", "connected"));
            return;
        }

        JsonNode toolCall = message.path("toolCall");
        if (toolCall.isObject()) {
            session.clientEvents.accept(toolCall);
            return;
        }

        JsonNode content = message.path("serverContent");
        if (!content.isObject()) return;

        if (content.path("interrupted").asBoolean()) {
            session.clientEvents.accept(objectMapper.createObjectNode().put("type", "INTERRUPTED"));
        }
        forwardTranscript(session, content.path("inputTranscription"), "INPUT_TRANSCRIPT");
        forwardTranscript(session, content.path("interimInputTranscription"), "INTERIM_INPUT_TRANSCRIPT");
        forwardTranscript(session, content.path("outputTranscription"), "OUTPUT_TRANSCRIPT");

        JsonNode parts = content.path("modelTurn").path("parts");
        if (parts.isArray()) {
            for (JsonNode part : parts) {
                JsonNode inlineData = part.path("inlineData");
                String encoded = inlineData.path("data").asText("");
                if (!encoded.isEmpty()) {
                    try {
                        byte[] pcm = Base64.getDecoder().decode(encoded);
                        session.audioChunks.accept(pcm);
                    } catch (IllegalArgumentException e) {
                        session.clientEvents.accept(error("Gemini Live returned invalid audio data."));
                    }
                }
            }
        }
        if (content.path("turnComplete").asBoolean()) {
            session.clientEvents.accept(objectMapper.createObjectNode().put("type", "TURN_COMPLETE"));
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
        return objectMapper.createObjectNode().put("type", "error").put("message", message);
    }

    private static String safeMessage(Throwable failure) {
        Throwable cause = failure.getCause() == null ? failure : failure.getCause();
        String message = cause.getMessage();
        return message == null || message.isBlank() ? cause.getClass().getSimpleName() : message;
    }

    private final class LiveSession implements WebSocket.Listener {
        private final String mode;
        private final Consumer<JsonNode> clientEvents;
        private final Consumer<byte[]> audioChunks;
        private final StringBuilder fragmentedText = new StringBuilder();
        private final AtomicBoolean failureReported = new AtomicBoolean();
        private volatile WebSocket socket;
        private volatile boolean ready;
        private volatile boolean closeRequested;

        private LiveSession(String mode, Consumer<JsonNode> clientEvents,
                            Consumer<byte[]> audioChunks) {
            this.mode = mode;
            this.clientEvents = clientEvents;
            this.audioChunks = audioChunks;
        }

        @Override
        public void onOpen(WebSocket webSocket) {
            socket = webSocket;
            try {
                webSocket.sendText(objectMapper.writeValueAsString(setupPayload(mode)), true);
            } catch (Exception e) {
                reportFailure(error("Could not configure Gemini Live: " + safeMessage(e)));
                webSocket.abort();
            }
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            fragmentedText.append(data);
            if (last) {
                try {
                    handleServerMessage(this, objectMapper.readTree(fragmentedText.toString()));
                } catch (Exception e) {
                    clientEvents.accept(error("Could not process a Gemini Live event."));
                } finally {
                    fragmentedText.setLength(0);
                }
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            ready = false;
            if (!closeRequested) {
                String details = reason == null || reason.isBlank()
                        ? "connection closed with code " + statusCode
                        : "connection closed with code " + statusCode + ": " + reason;
                reportFailure(error("Gemini Live disconnected: " + details));
            }
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            ready = false;
            reportFailure(error("Gemini Live connection failed: " + safeMessage(error)));
        }

        private void reportFailure(JsonNode event) {
            ready = false;
            if (failureReported.compareAndSet(false, true)) clientEvents.accept(event);
        }

        private void close() {
            ready = false;
            closeRequested = true;
            WebSocket current = socket;
            if (current != null) current.sendClose(WebSocket.NORMAL_CLOSURE, "Client disconnected");
        }
    }
}

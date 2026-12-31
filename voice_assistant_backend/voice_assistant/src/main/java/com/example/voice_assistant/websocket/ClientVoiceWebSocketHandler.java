package com.example.voice_assistant.websocket;
import com.example.voice_assistant.dto.ai.VoiceCommandResultDto;
import com.example.voice_assistant.dto.response.SessionSnapshotDto;
import com.example.voice_assistant.service.VoiceCommandService;
import com.example.voice_assistant.dto.response.UserTaskDto;
import com.example.voice_assistant.repository.SessionDishStepRepository;
import com.example.voice_assistant.service.GeminiLiveBridgeService;
import com.example.voice_assistant.service.LiveToolDispatcher;
import com.example.voice_assistant.service.NotificationService;
import com.example.voice_assistant.service.SchedulerService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.socket.*;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Authenticated client socket for realtime PCM audio, captions, scheduler events, and tools.
 */
public class ClientVoiceWebSocketHandler extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(ClientVoiceWebSocketHandler.class);
    private static final Pattern DIGITS = Pattern.compile("(\\d+)");
    private static final String INGREDIENT_EVENTS_CHANNEL = "channel=ingredient_events";
    private static final long INGREDIENT_ACTION_COOLDOWN_MS = 1200L;
    private static final long COOKING_DUPLICATE_ACTION_COOLDOWN_MS = 3000L;

    private final SchedulerService schedulerService;
    private final WebSocketSessionRegistry registry;
    private final ObjectMapper objectMapper;
    private final VoiceCommandService voiceCommandService; // ADD
    private final SessionDishStepRepository sessionDishStepRepository;
    private final GeminiLiveBridgeService liveBridge;
    private final LiveToolDispatcher liveToolDispatcher;

    private final Map<String, String> lastSpokenMessage = new ConcurrentHashMap<>(); // ADD - for REPEAT
    private final Map<String, String> sessionModes = new ConcurrentHashMap<>();
    private final Map<String, Long> lastIngredientActionAt = new ConcurrentHashMap<>();
    private final Map<String, Long> lastCookingActionAt = new ConcurrentHashMap<>();

    public ClientVoiceWebSocketHandler(SchedulerService schedulerService, WebSocketSessionRegistry registry,
                                       ObjectMapper objectMapper, VoiceCommandService voiceCommandService,
                                       SessionDishStepRepository sessionDishStepRepository,
                                       GeminiLiveBridgeService liveBridge,
                                       LiveToolDispatcher liveToolDispatcher) {
        this.schedulerService = schedulerService;
        this.registry = registry;
        this.objectMapper = objectMapper;
        this.voiceCommandService = voiceCommandService; // ADD
        this.sessionDishStepRepository = sessionDishStepRepository;
        this.liveBridge = liveBridge;
        this.liveToolDispatcher = liveToolDispatcher;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        UUID cookingSessionId = extractSessionId(session);
        if (cookingSessionId != null) {
            registry.register(cookingSessionId, session);
        }
        if (isIngredientEventsChannel(session)) return;

        String mode = extractMode(session);
        String lang = extractLanguage(session);
        sessionModes.put(session.getId(), mode);
        String resumptionKey = cookingSessionId != null && !"ingredients".equalsIgnoreCase(mode)
                ? cookingSessionId.toString()
                : session.getId();
        log.info("Client voice socket {} opened (sessionId={}, mode={}, lang={})",
                session.getId(), cookingSessionId, mode, lang);
        liveBridge.open(session.getId(), mode, resumptionKey, lang,
                event -> handleLiveEvent(session, event),
                pcm -> sendAudio(session, pcm));
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        log.info("[WS] Client socket {} closed (code={}, reason={})",
                session.getId(), status.getCode(), status.getReason());
        liveBridge.close(session.getId());
        lastSpokenMessage.remove(session.getId()); // ADD
        sessionModes.remove(session.getId());
        lastIngredientActionAt.remove(session.getId());
        lastCookingActionAt.entrySet().removeIf(entry -> entry.getKey().startsWith(session.getId() + ":"));
        UUID cookingSessionId = extractSessionId(session);
        if (cookingSessionId != null) {
            registry.unregister(cookingSessionId, session);
        }
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) throws Exception {
        if (isIngredientEventsChannel(session)) {
            send(session, "error", Map.of("message", "Ingredient event sockets are read-only."));
            return;
        }

        JsonNode node = objectMapper.readTree(message.getPayload());
        String action = node.path("action").asText("");
        String type = node.path("type").asText("");

        if ("text_input".equals(type)) {
            try {
                liveBridge.sendText(session.getId(), node.path("text").asText(""));
            } catch (IllegalStateException e) {
                log.warn("Dropped text_input for socket {}: {}", session.getId(), e.getMessage());
                send(session, "error", Map.of("message", "Voice assistant is reconnecting. Please try again in a moment."));
            }
            return;
        }

        if ("audio_end".equals(type)) {
            liveBridge.sendAudioStreamEnd(session.getId());
            return;
        }

        if ("prompt".equals(type)) {
            try {
                liveBridge.sendPrompt(session.getId(),
                        "Say this naturally to the user: " + node.path("text").asText(""));
            } catch (IllegalStateException e) {
                log.warn("Dropped prompt for socket {}: {}", session.getId(), e.getMessage());
                send(session, "error", Map.of("message", "Voice assistant is reconnecting. Please try again in a moment."));
            }
            return;
        }

        if ("user_text".equals(type)) {
            String text = node.path("text").asText(node.path("transcript").asText(""));
            try {
                handleUserText(session, text, readIngredientCandidates(node.path("availableIngredientNames")));
            } catch (Exception e) {
                sendFriendlyError(session, e);
            }
            return;
        }

        // Flutter classifies through POST /api/ai/command and forwards the typed result here,
        // avoiding a duplicate Gemini request before applying a scheduler action.
        if ("command_result".equals(type)) {
            if (!node.path("result").isObject()) {
                send(session, "error", Map.of("message", "The command result must be a JSON object."));
                return;
            }
            VoiceCommandResultDto parsed;
            try {
                parsed = objectMapper.treeToValue(node.path("result"), VoiceCommandResultDto.class);
            } catch (JsonProcessingException e) {
                send(session, "error", Map.of("message", "The command result contains invalid parameters."));
                return;
            }
            try {
                handleClassifiedUserText(session, node.path("text").asText(""), parsed);
            } catch (Exception e) {
                sendFriendlyError(session, e);
            }
            return;
        }

        if ("heartbeat".equals(type)) {
            UUID sessionId = extractSessionId(session);
            if (sessionId != null) schedulerService.heartbeat(sessionId);
            send(session, "heartbeat_ack", Map.of());
            return;
        }

        // A client (re)connecting to an in-progress session asks for the current state so it can
        // speak the active instruction instead of sitting on a stale orb. Marked as a replay so
        // repeating the instruction the user just heard doesn't get spoken twice.
        if ("set_language".equals(type)) {
            String lang = node.path("language").asText("en");
            liveBridge.updateLanguage(session.getId(), lang);
            return;
        }

        if ("repeat".equals(type)) {
            UUID sessionId = extractSessionId(session);
            String last = lastSpokenMessage.get(session.getId());
            if ((last == null || last.isBlank()) && sessionId != null) {
                last = schedulerService.status(sessionId).message;
            }
            String text = (last == null || last.isBlank()) ? "Nothing to repeat yet." : last;
            try {
                liveBridge.sendPrompt(session.getId(), "Repeat this step clearly for the user: " + text);
            } catch (IllegalStateException e) {
                sendPrompt(session, "step_command", text);
            }
            return;
        }

        if ("status".equals(type)) {
            UUID sessionId = extractSessionId(session);
            if (sessionId != null) {
                SessionSnapshotDto snapshot = schedulerService.status(sessionId);
                if (snapshot.message != null && !snapshot.message.isBlank()) {
                    lastSpokenMessage.put(session.getId(), snapshot.message);
                }
                send(session, "session_snapshot", snapshot, true);
            }
            return;
        }

        if ("ping".equals(action)) {
            UUID sessionId = extractSessionId(session);
            if (sessionId != null) schedulerService.heartbeat(sessionId);
            send(session, "pong", Map.of());
        }
    }

    @Override
    protected void handleBinaryMessage(WebSocketSession session, BinaryMessage message) {
        if (isIngredientEventsChannel(session)) {
            try {
                send(session, "error", Map.of("message", "Ingredient event sockets are read-only."));
            } catch (Exception e) {
                throw new IllegalStateException("Could not reject binary data on the ingredient event socket.", e);
            }
            return;
        }

        ByteBuffer payload = message.getPayload().asReadOnlyBuffer();
        byte[] pcm = new byte[payload.remaining()];
        payload.get(pcm);
        try {
            liveBridge.sendAudio(session.getId(), pcm);
        } catch (RuntimeException e) {
            log.warn("[WS] Failed to forward PCM audio for socket {}: {}", session.getId(), e.getMessage());
        }
    }

     private void handleLiveEvent(WebSocketSession session, JsonNode event) {
         if (event.has("functionCalls")) {
             CompletableFuture.runAsync(() -> handleToolCalls(session, event));
             return;
         }
         try {
             if (session.isOpen()) {
                 synchronized (session) {
                     session.sendMessage(new TextMessage(event.toString()));
                     if ("error".equals(event.path("type").asText())) {
                         boolean fatal = event.path("fatal").asBoolean(false);
                         String errMsg = event.path("message").asText("");
                         log.warn("[WS] Closing client voice socket {} after Gemini Live error (fatal={}): {}",
                                 session.getId(), fatal, errMsg);
                         String closeReason = truncateUtf8(errMsg, 100);
                         CloseStatus status = fatal
                                 ? new CloseStatus(CloseStatus.POLICY_VIOLATION.getCode(), closeReason)
                                 : new CloseStatus(CloseStatus.SERVER_ERROR.getCode(), closeReason);
                         session.close(status);
                     }
                 }
             }
         } catch (IOException e) {
             log.warn("[WS] Failed to forward Live event to socket {}: {}", session.getId(), e.getMessage());
         }
     }

     private void handleToolCalls(WebSocketSession session, JsonNode toolCall) {
         List<Map<String, Object>> responses = new ArrayList<>();
         String mode = sessionModes.getOrDefault(session.getId(), "cooking");
         boolean ingredientActionHandledInBatch = false;
         List<JsonNode> orderedCalls = new ArrayList<>();
         toolCall.path("functionCalls").forEach(orderedCalls::add);
         // If Gemini emits FREE_USER and NEXT(stove...) together (e.g. "I am free and stove 1 is done"),
         // run FREE_USER first so the user's hands are released before the stove completes and ticks.
         if (!"ingredients".equals(mode) && orderedCalls.size() > 1) {
             orderedCalls.sort((a, b) -> {
                 boolean aFree = "FREE_USER".equalsIgnoreCase(a.path("args").path("command").asText(""));
                 boolean bFree = "FREE_USER".equalsIgnoreCase(b.path("args").path("command").asText(""));
                 return Boolean.compare(!aFree, !bFree);
             });
         }
         java.util.Set<String> handledCookingCommands = new java.util.HashSet<>();
         for (JsonNode functionCall : orderedCalls) {
             String id = functionCall.path("id").asText("");
             String name = functionCall.path("name").asText("");
             Map<String, Object> result;
             try {
                 if ("ingredients".equals(mode)) {
                     if (ingredientActionHandledInBatch) {
                         log.info("[WS] Ignored extra ingredient tool call in same batch (socket={}, name={})",
                                 session.getId(), name);
                         result = Map.of(
                                 "success", false,
                                 "message", "Ignored duplicate call in the same turn. Wait silently for the user's next spoken okay or next.");
                     } else {
                         result = handleIngredientToolCall(session, functionCall, name);
                         ingredientActionHandledInBatch = true;
                     }
                 } else if ("confirm_cooking_ready".equals(name)) {
                     log.info("[WS] READY_CONFIRMED for socket {}", session.getId());
                     handleLiveEvent(session, objectMapper.createObjectNode()
                             .put("type", "READY_CONFIRMED"));
                     result = Map.of("success", true,
                             "message", "The user is ready. Wait silently for the first cooking step prompt, then read it aloud.");
                 } else {
                     String cmdKey = cookingCommandCooldownKey(functionCall);
                     if (cmdKey != null && !handledCookingCommands.add(cmdKey)) {
                         log.info("[WS] Ignored duplicate cooking tool call {} in same batch (socket={})",
                                 cmdKey, session.getId());
                         result = Map.of(
                                 "success", false,
                                 "message", "Already applied for this turn. Stop and wait silently for the user's next spoken command.");
                     } else if (cmdKey != null && isOnCookingCooldown(session.getId(), cmdKey)) {
                         log.info("[WS] Suppressed rapid repeat cooking tool call {} (socket={})",
                                 cmdKey, session.getId());
                         result = Map.of(
                                 "success", false,
                                 "message", "Already applied a moment ago. Stop and wait silently for the user's next spoken command.");
                     } else {
                         log.info("[WS] Executing cooking tool call (socket={}, name={}, args={})",
                                 session.getId(), name, functionCall.path("args"));
                         result = liveToolDispatcher.dispatch(functionCall,
                                 command -> executeLiveCommand(session, command));
                         if (cmdKey != null && Boolean.TRUE.equals(result.get("success"))) {
                             lastCookingActionAt.put(session.getId() + ":" + cmdKey, System.currentTimeMillis());
                         }
                     }
                 }
             } catch (Exception e) {
                 log.warn("[WS] Tool call failed (socket={}, mode={}, name={}): {}",
                         session.getId(), mode, name, e.getMessage());
                 result = Map.of("success", false, "message",
                         e.getMessage() == null ? "The command could not be applied." : e.getMessage());
             }
             Map<String, Object> functionResponse = new LinkedHashMap<>();
             if (!id.isBlank()) functionResponse.put("id", id);
             functionResponse.put("name", name);
             functionResponse.put("response", result);
             responses.add(functionResponse);
         }
         if (!responses.isEmpty()) {
             try {
                 liveBridge.sendToolResponses(session.getId(), responses);
             } catch (RuntimeException e) {
                 log.warn("[WS] Could not deliver toolResponses to Gemini Live (socket={}): {}",
                         session.getId(), e.getMessage());
                 handleLiveEvent(session, objectMapper.createObjectNode()
                         .put("type", "error")
                         .put("message", "The cooking action finished, but Gemini Live could not receive its result."));
             }
         }
     }

     /**
      * Ingredients mode only exposes ingredient_action. The backend forwards the decision to the
      * Flutter flip-card screen; Gemini Live never talks to the cooking scheduler in this mode.
      * Guarded by a per-socket cooldown so a burst of repeated OKAY tool calls cannot auto-confirm
      * the rest of the deck.
      */
     private Map<String, Object> handleIngredientToolCall(
             WebSocketSession session, JsonNode functionCall, String name) {
         if (!"ingredient_action".equals(name)) {
             throw new IllegalArgumentException("Unsupported ingredient tool: " + name);
         }
         String action = functionCall.path("args").path("action").asText("").trim().toUpperCase();
         if (!"OKAY".equals(action) && !"NEXT".equals(action)) {
             throw new IllegalArgumentException("Unknown ingredient action.");
         }
         long now = System.currentTimeMillis();
         Long last = lastIngredientActionAt.get(session.getId());
         if (last != null && (now - last) < INGREDIENT_ACTION_COOLDOWN_MS) {
             log.info("[WS] Suppressed rapid ingredient_action={} on socket {} ({}ms since last)",
                     action, session.getId(), now - last);
             return Map.of(
                     "success", false,
                     "action", action,
                     "message", "Ignored rapid repeat. Stop and wait silently for the user's next spoken okay or next.");
         }
         lastIngredientActionAt.put(session.getId(), now);
         log.info("[WS] Forwarding ingredient_command={} to socket {}", action, session.getId());
         handleLiveEvent(session, objectMapper.createObjectNode()
                 .put("type", "ingredient_command")
                 .put("action", action));
         return Map.of(
                 "success", true,
                 "action", action,
                 "message", "Recorded for the current card. Stop and wait silently for the user's next spoken okay or next.");
     }

     private String cookingCommandCooldownKey(JsonNode functionCall) {
         if (!"execute_cooking_command".equals(functionCall.path("name").asText(""))) {
             return null;
         }
         JsonNode args = functionCall.path("args");
         String cmd = args.path("command").asText("").trim().toUpperCase();
         if ("NEXT".equals(cmd)) {
             boolean hasStove = args.hasNonNull("stoveIndex")
                     || (args.path("stoveIndices").isArray() && !args.path("stoveIndices").isEmpty());
             // Distinct key for stove completion vs generic NEXT so "I am free and stove 1 is done"
             // or completing stove 1 right after a user task is never suppressed.
             return hasStove ? "NEXT_STOVE:" + args.path("stoveIndices") + args.path("stoveIndex").asText("") : "NEXT";
         }
         if ("FREE_USER".equals(cmd)) {
             return "FREE_USER";
         }
         return null;
     }

     private boolean isOnCookingCooldown(String socketId, String cmdKey) {
         Long last = lastCookingActionAt.get(socketId + ":" + cmdKey);
         return last != null && (System.currentTimeMillis() - last) < COOKING_DUPLICATE_ACTION_COOLDOWN_MS;
     }

     private Map<String, Object> executeLiveCommand(
             WebSocketSession session, VoiceCommandResultDto command) {
         try {
             // Snapshots pushed during this tool call are marked spokenByTool=true so Flutter
             // updates the steps UI without sending a duplicate spoken prompt back to Gemini.
             // Return the exact reply produced by the handler (with personalized quantities,
             // stove numbers, dish-completion prefixes, and HELP/REPEAT/STOP answers) instead
             // of overwriting it with a separate schedulerService.status() lookup.
             final String[] replyHolder = new String[1];
             NotificationService.runAsToolCall(() ->
                     replyHolder[0] = handleClassifiedUserText(session, "", command));
             Map<String, Object> result = new LinkedHashMap<>();
             result.put("success", true);
             result.put("command", command.command);

             String reply = replyHolder[0];
             UUID sessionId = extractSessionId(session);
             if (sessionId != null) {
                 SessionSnapshotDto snapshot = schedulerService.status(sessionId);
                 result.put("message", (reply != null && !reply.isBlank()) ? reply : snapshot.message);
                 result.put("sessionStatus", snapshot.sessionStatus);
             } else if (reply != null && !reply.isBlank()) {
                 result.put("message", reply);
             }
             return result;
         } catch (Exception e) {
             String raw = e.getMessage();
             return Map.of("success", false, "message",
                     raw == null || raw.isBlank()
                             ? "I couldn't apply that command. Please try again."
                             : raw);
         }
     }

     private void sendAudio(WebSocketSession session, byte[] pcm) {
         try {
             if (session.isOpen()) {
                 synchronized (session) {
                     session.sendMessage(new BinaryMessage(pcm));
                 }
             }
         } catch (IOException e) {
             throw new IllegalStateException("Could not forward Gemini Live audio.", e);
         }
     }

    /**
     * Handles free-text commands (already transcribed on the device). Shared by the typed
     * {"type":"user_text"} protocol and the legacy {"action":"step_command"} audio protocol.
     */
    private void handleUserText(
            WebSocketSession session, String transcript, List<String> ingredientCandidates) throws Exception {
        if (transcript == null || transcript.isBlank()) {
            sendPrompt(session, "step_command", "I didn't catch that. Could you say it again?");
            return;
        }

        VoiceCommandResultDto parsed = voiceCommandService.classify(transcript, ingredientCandidates);
        handleClassifiedUserText(session, transcript, parsed);
    }

    private String handleClassifiedUserText(
            WebSocketSession session, String transcript, VoiceCommandResultDto parsed) throws Exception {
        VoiceCommandService.Command command;
        try {
            command = VoiceCommandService.Command.valueOf(parsed.command);
        } catch (Exception e) {
            command = VoiceCommandService.Command.UNKNOWN;
        }
        UUID sessionId = extractSessionId(session);

        if (command == VoiceCommandService.Command.HELP) {
            String answer = (parsed.helpResponse != null && !parsed.helpResponse.isBlank())
                    ? parsed.helpResponse
                    : "I'm here to help - what would you like to know about the app?";
            sendPrompt(session, "help", answer);
            return answer;
        }

        if (command == VoiceCommandService.Command.REMOVE) {
            return handleRemove(session, sessionId, parsed);
        }

        if (command == VoiceCommandService.Command.REMAINING_ITEMS) {
            // The checklist itself lives on the Flutter Ingredient screen - ask it to read out
            // whatever is still pending.
            handleRemainingItems(session);
            return "Checking the remaining items on your list.";
        }

        if (command == VoiceCommandService.Command.UNKNOWN) {
            String msg = "I'm sorry, I didn't understand that. You can say next, wait, repeat, stop, or \"I am free\".";
            sendPrompt(session, "step_command", msg);
            return msg;
        }

        if (sessionId == null) {
            String msg = "sessionId query param is required for cooking commands";
            send(session, "error", Map.of("message", msg));
            return msg;
        }
        return handleParsedStepCommand(session, sessionId, transcript, Map.of(), parsed);
    }

    /** Broadcasts every understood ingredient (single OR multiple) to the Ingredient screen's
     *  socket and acknowledges on the speaker's socket. */
    private String handleRemove(WebSocketSession session, UUID sessionId, VoiceCommandResultDto parsed) throws Exception {
        List<String> names = new ArrayList<>();
        if (parsed.ingredientNames != null) {
            for (String n : parsed.ingredientNames) {
                if (n != null && !n.isBlank()) names.add(n.trim());
            }
        }
        if (names.isEmpty() && parsed.ingredientName != null && !parsed.ingredientName.isBlank()) {
            names.add(parsed.ingredientName.trim());
        }

        String message = names.isEmpty()
                ? "Which ingredient should I remove?"
                : "Okay, removing " + joinNames(names) + " from your list.";

        broadcast(sessionId, "remove_ingredient", Map.of(
                "ingredientNames", names,
                "ingredientName", names.isEmpty() ? "" : names.get(0),
                "message", message), null);
        sendPrompt(session, "remove_ingredient", message);
        return message;
    }

    private void handleRemainingItems(WebSocketSession session) throws Exception {
        send(session, "remaining_items_request", Map.of("message", "Which items are still on the list?"));
    }

    private static String joinNames(List<String> names) {
        if (names.size() == 1) return names.get(0);
        if (names.size() == 2) return names.get(0) + " and " + names.get(1);
        return String.join(", ", names.subList(0, names.size() - 1)) + " and " + names.get(names.size() - 1);
    }

    private void handleStepCommand(WebSocketSession session, UUID sessionId, String transcript, Map<String, Object> meta) throws Exception {
        VoiceCommandResultDto parsed = voiceCommandService.classify(transcript);
        handleParsedStepCommand(session, sessionId, transcript, meta, parsed);
    }

    private String handleParsedStepCommand(WebSocketSession session, UUID sessionId, String transcript,
                                         Map<String, Object> meta, VoiceCommandResultDto parsed) throws Exception {
        VoiceCommandService.Command command;
        try {
            command = VoiceCommandService.Command.valueOf(parsed.command);
        } catch (Exception e) {
            command = VoiceCommandService.Command.UNKNOWN;
        }

        // HELP and REMOVE don't touch scheduler state - handle immediately.
        if (command == VoiceCommandService.Command.HELP) {
            String answer = (parsed.helpResponse != null && !parsed.helpResponse.isBlank())
                    ? parsed.helpResponse
                    : "I'm here to help - what would you like to know about the app?";
            sendPrompt(session, "help", answer);
            return answer;
        }
        if (command == VoiceCommandService.Command.REMOVE) {
            return handleRemove(session, sessionId, parsed);
        }
        if (command == VoiceCommandService.Command.REMAINING_ITEMS) {
            handleRemainingItems(session);
            return "Checking the remaining items on your list.";
        }
        if (command == VoiceCommandService.Command.FREE_USER) {
            SessionSnapshotDto snapshot = schedulerService.releaseUser(sessionId);
            lastSpokenMessage.put(session.getId(), snapshot.message);
            sendSnapshot(session, sessionId, snapshot);
            return snapshot.message;
        }
        if (command == VoiceCommandService.Command.NEXT
                && ((parsed.stoveIndices != null && !parsed.stoveIndices.isEmpty())
                || parsed.stoveIndex != null)) {
            List<Integer> stoveIndices = parsed.stoveIndices != null && !parsed.stoveIndices.isEmpty()
                    ? parsed.stoveIndices
                    : List.of(parsed.stoveIndex);
            SessionSnapshotDto snapshot = schedulerService.completeStoveSteps(sessionId, stoveIndices);
            lastSpokenMessage.put(session.getId(), snapshot.message);
            sendSnapshot(session, sessionId, snapshot);
            return snapshot.message;
        }

        // Resolve which step this applies to: an explicit stove number or dish name (needed when
        // more than one might be waiting on the user at once) takes priority over the scheduler's
        // single implicit "current task" guess.
        UUID stepId = null;
        if (parsed.stoveIndex != null) {
            stepId = schedulerService.findStepIdForStove(sessionId, parsed.stoveIndex).orElse(null);
        }
        if (stepId == null && parsed.dishName != null && !parsed.dishName.isBlank()) {
            stepId = schedulerService.findActiveStepIdForDish(sessionId, parsed.dishName).orElse(null);
        }
        if (stepId == null) {
            stepId = resolveClientStepId(sessionId, meta.get("stepId"));
        }
        if (stepId == null) {
            log.warn("[WS] Could not resolve step for command={} on sessionId={} (stove={}, dish={})",
                    command, sessionId, parsed.stoveIndex, parsed.dishName);
            String msg = "I couldn't tell which step you mean - try naming the stove number or dish.";
            send(session, "error", Map.of("message", msg, "recoverable", true));
            if (Boolean.TRUE.equals(NotificationService.isInToolCall())) {
                throw new IllegalStateException(msg);
            }
            return msg;
        }

        SessionSnapshotDto snapshot;
        switch (command) {
            case NEXT -> snapshot = schedulerService.completeStep(sessionId, stepId);
            case WAIT -> snapshot = schedulerService.waitOnStep(sessionId, stepId);
            case EXTEND_TIMER -> {
                int seconds = parsed.timerSeconds != null ? parsed.timerSeconds : extractFirstNumber(transcript, 300);
                snapshot = schedulerService.extendTimer(sessionId, stepId, seconds);
            }
            case TIMER_YES -> {
                int seconds = parsed.timerSeconds != null ? parsed.timerSeconds : extractFirstNumber(transcript, 180);
                snapshot = schedulerService.startOptionalTimer(sessionId, stepId, seconds);
            }
            case TIMER_NO -> {
                schedulerService.acknowledgeAnnouncement(sessionId, stepId);
                snapshot = schedulerService.tick(sessionId);
            }
            case REPEAT -> {
                String last = lastSpokenMessage.get(session.getId());
                if ((last == null || last.isBlank()) && sessionId != null) {
                    last = schedulerService.status(sessionId).message;
                }
                String reply = (last == null || last.isBlank()) ? "Nothing to repeat yet." : last;
                if (!Boolean.TRUE.equals(NotificationService.isInToolCall())) {
                    sendPrompt(session, "step_command", reply);
                }
                return reply;
            }
            case STOP -> {
                String msg = "Okay, pausing here. Say \"next\" whenever you're ready to continue.";
                send(session, "info", Map.of("message", msg));
                return msg;
            }
            default -> {
                String msg = "Didn't understand step command: \"" + transcript + "\"";
                send(session, "error", Map.of("message", msg));
                return msg;
            }
        }

        lastSpokenMessage.put(session.getId(), snapshot.message);
        sendSnapshot(session, sessionId, snapshot);
        return snapshot.message;
    }

    /**
     * The scheduler methods (tick/completeStep/waitOnStep/...) already broadcast the snapshot to
     * every socket of the session through NotificationService.pushSnapshot(). Sending it again
     * from here gave the requester two identical frames with two different sequence numbers, so
     * the app's seq check could not drop the second one and the instruction appeared twice.
     */
    private void sendSnapshot(WebSocketSession session, UUID sessionId, SessionSnapshotDto snapshot) throws Exception {
        boolean alreadyReceived = snapshot.alreadyPushed
                && sessionId != null
                && registry.get(sessionId).contains(session);
        if (alreadyReceived) return;
        send(session, "session_snapshot", snapshot);
    }

    /**
     * A command that cannot be applied must never escape the handler: Spring closes the websocket
     * on an uncaught exception, which the app shows as "connection lost" mid-cook. Report it as a
     * normal error frame instead so the assistant keeps listening.
     */
    private void sendFriendlyError(WebSocketSession session, Exception e) {
        String raw = e.getMessage() == null ? "" : e.getMessage();
        String message = raw.contains("not currently active")
                ? "That step isn't active right now - say \"repeat\" to hear where you are."
                : "I couldn't apply that just now. Please say it again.";
        try {
            send(session, "error", Map.of("message", message));
        } catch (Exception ignored) {
            // Socket already gone - nothing left to notify.
        }
    }

    /**
     * A client-supplied step id is trusted only when the row actually belongs to this session
     * (it may be stale from a previous run of the screen). The live current task is then used as
     * the fallback. Server-derived ids are never re-checked: an extra lookup used to call
     * {@code tick()} twice, and each tick spoke its own (AI-rewritten) version of the instruction.
     */
    private UUID resolveClientStepId(UUID sessionId, Object rawStepId) {
        UUID candidate = parseStepId(rawStepId);
        if (candidate != null && sessionId != null
                && sessionDishStepRepository.existsByIdAndSessionDishSession_Id(candidate, sessionId)) {
            return candidate;
        }
        return currentUserTaskStepId(sessionId);
    }

    private UUID currentUserTaskStepId(UUID sessionId) {
        // Quiet on purpose: resolving the step must not push/speak a snapshot of its own. The
        // command that follows pushes exactly one frame.
        SessionSnapshotDto snapshot = schedulerService.tickQuietly(sessionId);
        UserTaskDto task = snapshot.currentUserTask;
        if (task != null) return task.stepId;
        if (snapshot.announcementStepId != null) return snapshot.announcementStepId;
        // When only a single stove step is active (no separate hands-on task), treat "done" /
        // "next" as referring to that obvious stove step instead of failing.
        List<UUID> activeStoveSteps = snapshot.stoves.stream()
                .map(s -> s.occupiedByStepId)
                .filter(id -> id != null)
                .distinct()
                .toList();
        return activeStoveSteps.size() == 1 ? activeStoveSteps.get(0) : null;
    }

    /** meta.stepId arrives as free-form text; a malformed id must not blow up the socket. */
    private UUID parseStepId(Object raw) {
        if (raw == null) return null;
        try {
            return UUID.fromString(raw.toString());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private boolean containsAny(String haystack, String... needles) {
        for (String n : needles) {
            if (haystack.contains(n)) return true;
        }
        return false;
    }

    private List<String> readIngredientCandidates(JsonNode node) {
        if (!node.isArray()) return List.of();
        List<String> candidates = new ArrayList<>();
        node.forEach(value -> {
            if (candidates.size() < 100 && value.isTextual()
                    && !value.asText().isBlank() && value.asText().length() <= 120) {
                candidates.add(value.asText().trim());
            }
        });
        return candidates;
    }

    private int extractFirstNumber(String text, int fallback) {
        if (text == null) return fallback;
        Matcher m = DIGITS.matcher(text);
        if (m.find()) {
            try {
                return Integer.parseInt(m.group(1));
            } catch (NumberFormatException ignored) {
            }
        }
        return fallback;
    }

    private boolean isIngredientEventsChannel(WebSocketSession session) {
        URI uri = session.getUri();
        if (uri == null || uri.getRawQuery() == null) return false;
        for (String parameter : uri.getRawQuery().split("&")) {
            if (INGREDIENT_EVENTS_CHANNEL.equals(parameter)) return true;
        }
        return false;
    }

    private UUID extractSessionId(WebSocketSession session) {
        URI uri = session.getUri();
        if (uri == null || uri.getQuery() == null) return null;
        for (String param : uri.getQuery().split("&")) {
            String[] kv = param.split("=", 2);
            if (kv.length == 2 && kv[0].equals("sessionId")) {
                try {
                    return UUID.fromString(kv[1]);
                } catch (IllegalArgumentException ignored) {
                    return null;
                }
            }
        }
        return null;
    }

    /**
     * The same /ws/audio socket serves two Live personalities: the cooking assistant and the
     * ingredient flip-card checklist. Flutter selects one with {@code mode=ingredients}.
     */
    private String extractMode(WebSocketSession session) {
        URI uri = session.getUri();
        if (uri == null || uri.getQuery() == null) return "cooking";
        for (String param : uri.getQuery().split("&")) {
            String[] kv = param.split("=", 2);
            if (kv.length == 2 && kv[0].equals("mode")
                    && "ingredients".equalsIgnoreCase(kv[1])) {
                return "ingredients";
            }
        }
        return "cooking";
    }

    private String extractLanguage(WebSocketSession session) {
        URI uri = session.getUri();
        if (uri == null || uri.getQuery() == null) return "en";
        for (String param : uri.getQuery().split("&")) {
            String[] kv = param.split("=", 2);
            if (kv.length == 2 && kv[0].equals("lang")) {
                String val = kv[1].trim().toLowerCase();
                if (val.startsWith("hi")) return "hi";
                if (val.startsWith("te")) return "te";
            }
        }
        return "en";
    }

    /** Sends text; the live model produces the corresponding audio on the same socket. */
    private void sendPrompt(WebSocketSession session, String field, String message) throws Exception {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("field", field);
        data.put("message", message);
        send(session, "prompt", data);
    }

    /** Sends a message to every socket registered for this session. One sequence number per event. */
    private void broadcast(UUID sessionId, String type, Object data, WebSocketSession exclude) throws Exception {
        if (sessionId == null) return;
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", type);
        payload.put("data", data);
        payload.put("seq", registry.nextSeq(WebSocketSessionRegistry.sessionChannel(sessionId)));
        String json = objectMapper.writeValueAsString(payload);
        for (WebSocketSession ws : registry.get(sessionId)) {
            if (ws == exclude || !ws.isOpen()) continue;
            synchronized (ws) {
                ws.sendMessage(new TextMessage(json));
            }
        }
    }

    private void send(WebSocketSession session, String type, Object data) throws Exception {
        send(session, type, data, false);
    }

    /**
     * Sends a frame stamped with a per-session sequence number. {@code replay} marks a
     * response that merely repeats current state (a client re-asked for the snapshot), which
     * the app shows without re-speaking if it already said the same thing.
     */
    private void send(WebSocketSession session, String type, Object data, boolean replay) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", type);
        payload.put("data", data);
        payload.put("seq", nextSeq(session));
        if (replay) payload.put("replay", true);
        if (session.isOpen()) {
            String json = objectMapper.writeValueAsString(payload);
            synchronized (session) {
                session.sendMessage(new TextMessage(json));
            }
        }
    }

    /** Frames for a cooking session share its counter; frames outside one (help mode) use the socket. */
    /** WebSocket RFC 6455 caps close reasons at 123 UTF-8 bytes; truncate on char boundaries. */
    private static String truncateUtf8(String value, int maxBytes) {
        if (value == null || value.isEmpty()) return "";
        byte[] bytes = value.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (bytes.length <= maxBytes) return value;
        int end = maxBytes;
        while (end > 0 && (bytes[end] & 0xC0) == 0x80) {
            end--;
        }
        return new String(bytes, 0, end, java.nio.charset.StandardCharsets.UTF_8);
    }

    private long nextSeq(WebSocketSession session) {
        UUID sessionId = extractSessionId(session);
        String channel = sessionId != null
                ? WebSocketSessionRegistry.sessionChannel(sessionId)
                : "socket:" + session.getId();
        return registry.nextSeq(channel);
    }
}

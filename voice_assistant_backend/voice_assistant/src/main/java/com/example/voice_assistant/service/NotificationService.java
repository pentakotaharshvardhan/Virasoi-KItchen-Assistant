package com.example.voice_assistant.service;

import com.example.voice_assistant.dto.response.SessionSnapshotDto;
import com.example.voice_assistant.dto.response.UserTaskDto;
import com.example.voice_assistant.entity.RecipeIngredient;
import com.example.voice_assistant.entity.SessionDishStep;
import com.example.voice_assistant.properties.LiveVoiceProperties;
import com.example.voice_assistant.repository.SessionDishStepRepository;
import com.example.voice_assistant.websocket.WebSocketSessionRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Optional;
import java.util.UUID;

@Service
public class NotificationService {

    private static final ThreadLocal<Boolean> SUPPRESS_LIVE_PROMPT =
            ThreadLocal.withInitial(() -> Boolean.FALSE);

    private final WebSocketSessionRegistry registry;
    private final ObjectMapper objectMapper;
    private final InstructionPersonalizationService instructionPersonalizationService;
    private final SessionDishStepRepository sessionDishStepRepository; // ADD
    private final boolean personalizeViaRest;

    @Autowired
    public NotificationService(WebSocketSessionRegistry registry, ObjectMapper objectMapper,
                               InstructionPersonalizationService instructionPersonalizationService,
                               SessionDishStepRepository sessionDishStepRepository,
                               LiveVoiceProperties liveVoiceProperties) {
        this.registry = registry;
        this.objectMapper = objectMapper;
        this.instructionPersonalizationService = instructionPersonalizationService;
        this.sessionDishStepRepository = sessionDishStepRepository;
        this.personalizeViaRest = liveVoiceProperties == null || liveVoiceProperties.isPersonalizeViaRest();
    }

    public NotificationService(WebSocketSessionRegistry registry, ObjectMapper objectMapper,
                               InstructionPersonalizationService instructionPersonalizationService,
                               SessionDishStepRepository sessionDishStepRepository) { // ADD param
        this.registry = registry;
        this.objectMapper = objectMapper;
        this.instructionPersonalizationService = instructionPersonalizationService;
        this.sessionDishStepRepository = sessionDishStepRepository; // ADD
        this.personalizeViaRest = true;
    }

    @FunctionalInterface
    public interface ThrowingRunnable {
        void run() throws Exception;
    }

    public static boolean isInToolCall() {
        return Boolean.TRUE.equals(SUPPRESS_LIVE_PROMPT.get());
    }

    /** Marks any snapshot pushed inside [action] as already delivered via toolResponse so
     *  Flutter updates its UI without relaying a duplicate spoken prompt back to Gemini Live. */
    public static void runAsToolCall(ThrowingRunnable action) throws Exception {
        boolean previous = Boolean.TRUE.equals(SUPPRESS_LIVE_PROMPT.get());
        SUPPRESS_LIVE_PROMPT.set(Boolean.TRUE);
        try {
            action.run();
        } finally {
            if (previous) {
                SUPPRESS_LIVE_PROMPT.set(Boolean.TRUE);
            } else {
                SUPPRESS_LIVE_PROMPT.remove();
            }
        }
    }

    public void pushSnapshot(UUID cookingSessionId, SessionSnapshotDto snapshot) {
        // Mark it first: the caller (WebSocket handler) checks this flag and skips its own
        // copy, so the requester's socket receives the snapshot exactly once.
        snapshot.alreadyPushed = true;
        snapshot.spokenByTool = Boolean.TRUE.equals(SUPPRESS_LIVE_PROMPT.get());
        try {
            snapshot.message = personalize(snapshot);
        } catch (Exception ignored) {
            // fail-open: keep the scheduler's original message
        }

        try {
            long seq = registry.nextSeq(WebSocketSessionRegistry.sessionChannel(cookingSessionId));
            String payload = objectMapper.writeValueAsString(new WsEnvelope("session_snapshot", snapshot, seq));
            for (WebSocketSession ws : registry.get(cookingSessionId)) {
                if (ws.isOpen()) {
                    synchronized (ws) {
                        ws.sendMessage(new TextMessage(payload));
                    }
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("Failed to push session snapshot: " + e.getMessage(), e);
        }
    }

    /**
     * Looks up the real SessionDishStep behind currentUserTask so the ingredient name, its
     * quantityPerServe/unit, and the dish's actual servesRequested can be passed to Gemini for a
     * genuine quantity calculation - not just a stove-number rewrite. Only recipes generated
     * AFTER the ingredientName/FK wiring was added will have a non-null ingredient here; older
     * steps simply fall back to stove-only personalization (or no change, if no stove either).
     * Safe to call mid-transaction: pushSnapshot() is always invoked synchronously from inside
     * an @Transactional SchedulerService method, so this repository read reuses that same
     * open Hibernate session (no LazyInitializationException risk).
     */
    private String personalize(SessionSnapshotDto snapshot) {
        // Only assignment instructions are rewritten. Timer/completion prompts must stay exactly
        // as the scheduler wrote them (the LLM used to drop the "timer's up" wording).
        if (snapshot.announcementKind != null && !"ASSIGNED".equals(snapshot.announcementKind)) {
            return snapshot.message;
        }
        if (snapshot.currentUserTask == null) return snapshot.message;
        UserTaskDto task = snapshot.currentUserTask;

        Integer stoveIndex = snapshot.stoves.stream()
                .filter(s -> task.stepId.equals(s.occupiedByStepId))
                .map(s -> s.stoveIndex)
                .findFirst().orElse(null);

        String ingredientName = null;
        BigDecimal quantityPerServe = null;
        String unit = null;
        int servesRequested = 1;
        String instruction = task.instruction;

        Optional<SessionDishStep> stepOpt = sessionDishStepRepository.findById(task.stepId);
        if (stepOpt.isPresent()) {
            SessionDishStep step = stepOpt.get();
            servesRequested = step.getSessionDish().getServesRequested();
            if (step.getInstruction() != null && !step.getInstruction().isBlank()) {
                instruction = step.getInstruction();
            }
            RecipeIngredient ingredient = step.getIngredient();
            if (ingredient != null) {
                ingredientName = ingredient.getName();
                quantityPerServe = ingredient.getQuantityPerServe();
                unit = ingredient.getUnit();
            }
        }

        // The scheduler prefixes a dish-completion announcement to the instruction
        // ("\"Jeera Rice\" is done! Heat the oil..."): rewrite only the instruction and keep
        // the announcement intact instead of letting the LLM collapse the whole message into
        // one sentence (which used to drop the "X is done!" part entirely).
        String announcement = "";
        String instructionToPersonalize = snapshot.message;
        if (instruction != null && !instruction.isBlank()
                && snapshot.message != null && snapshot.message.endsWith(instruction)) {
            announcement = snapshot.message.substring(0, snapshot.message.length() - instruction.length());
            instructionToPersonalize = instruction;
        }

        String personalized = personalizeViaRest
                ? instructionPersonalizationService.personalize(
                        instructionToPersonalize, ingredientName, quantityPerServe, unit, servesRequested, stoveIndex)
                : formatStepDeterministically(
                        instructionToPersonalize, ingredientName, quantityPerServe, unit, servesRequested, stoveIndex);
        return announcement + personalized;
    }

    private String formatStepDeterministically(String instruction, String ingredientName,
                                               BigDecimal quantityPerServe, String unit,
                                               int servesRequested, Integer stoveIndex) {
        if (instruction == null || instruction.isBlank()) return instruction;
        StringBuilder out = new StringBuilder(instruction.trim());
        String lower = instruction.toLowerCase();

        if (quantityPerServe != null && servesRequested > 0 && ingredientName != null && !ingredientName.isBlank()) {
            BigDecimal total = quantityPerServe
                    .multiply(BigDecimal.valueOf(servesRequested))
                    .setScale(2, RoundingMode.HALF_UP)
                    .stripTrailingZeros();
            String amount = total.toPlainString() + (unit == null || unit.isBlank() ? "" : " " + unit.trim());
            if (!lower.contains(total.toPlainString().toLowerCase())) {
                out.append(" (Use ").append(amount).append(" ").append(ingredientName.trim()).append(".)");
            }
        }
        if (stoveIndex != null && !lower.contains("stove")) {
            out.append(" On stove ").append(stoveIndex).append('.');
        }
        return out.toString();
    }

    /** seq = per-session frame counter; lets the app drop a frame it has already handled. */
    public record WsEnvelope(String type, Object data, long seq) {
    }
}
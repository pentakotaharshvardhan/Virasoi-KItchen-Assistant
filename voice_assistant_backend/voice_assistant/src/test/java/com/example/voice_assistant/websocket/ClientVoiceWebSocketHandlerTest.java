package com.example.voice_assistant.websocket;

import com.example.voice_assistant.dto.ai.VoiceCommandResultDto;
import com.example.voice_assistant.dto.response.SessionSnapshotDto;
import com.example.voice_assistant.dto.response.UserTaskDto;
import com.example.voice_assistant.repository.SessionDishStepRepository;
import com.example.voice_assistant.service.CookingSessionService;
import com.example.voice_assistant.service.InstructionPersonalizationService;
import com.example.voice_assistant.service.NotificationService;
import com.example.voice_assistant.service.RecipeService;
import com.example.voice_assistant.service.SchedulerService;
import com.example.voice_assistant.service.GeminiLiveBridgeService;
import com.example.voice_assistant.service.LiveToolDispatcher;
import com.example.voice_assistant.service.VoiceCommandService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.net.URI;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * One "next" must reach the requesting socket exactly once. The scheduler broadcasts the
 * snapshot to the whole session (NotificationService.pushSnapshot) and the handler used to send
 * its own copy on top of it: two identical frames with two different sequence numbers, so the
 * app's seq check could not drop the second one and the instruction showed up twice.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ClientVoiceWebSocketHandlerTest {

    private final WebSocketSessionRegistry registry = new WebSocketSessionRegistry();
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final List<TextMessage> sent = new ArrayList<>();
    private final UUID sessionId = UUID.randomUUID();
    private final UUID stepId = UUID.randomUUID();

    @Mock
    private RecipeService recipeService;
    @Mock
    private CookingSessionService cookingSessionService;
    @Mock
    private SchedulerService schedulerService;
    @Mock
    private VoiceCommandService voiceCommandService;
    @Mock
    private SessionDishStepRepository sessionDishStepRepository;
    @Mock
    private InstructionPersonalizationService instructionPersonalizationService;
    @Mock
    private GeminiLiveBridgeService liveBridge;
    @Mock
    private LiveToolDispatcher liveToolDispatcher;
    @Mock
    private WebSocketSession socket;

    private ClientVoiceWebSocketHandler handler;
    private NotificationService notificationService;

    @BeforeEach
    void setUp() throws Exception {
        notificationService = new NotificationService(registry, objectMapper,
                instructionPersonalizationService, sessionDishStepRepository);
        handler = new ClientVoiceWebSocketHandler(schedulerService, registry, objectMapper, voiceCommandService,
                sessionDishStepRepository, liveBridge, liveToolDispatcher);

        when(socket.isOpen()).thenReturn(true);
        // Not every path touches the socket id (e.g. a rejected command), so keep it lenient.
        lenient().when(socket.getId()).thenReturn("sock-1");
        when(socket.getUri()).thenReturn(URI.create("ws://localhost/ws/audio?sessionId=" + sessionId));
        doAnswer(invocation -> {
            sent.add(invocation.getArgument(0));
            return null;
        }).when(socket).sendMessage(any(TextMessage.class));
        registry.register(sessionId, socket);
    }

    @Test
    void ingredientEventsSocketDoesNotOpenAnExtraGeminiSession() throws Exception {
        when(socket.getUri()).thenReturn(URI.create(
                "ws://localhost/ws/audio?sessionId=" + sessionId + "&channel=ingredient_events"));

        handler.afterConnectionEstablished(socket);

        verify(liveBridge, never()).open(any(), any(), any(), any(), any(), any());
    }

    @Test
    void voiceSocketStillOpensGeminiLive() throws Exception {
        handler.afterConnectionEstablished(socket);

        verify(liveBridge).open(eq("sock-1"), eq("cooking"), eq(sessionId.toString()), eq("en"), any(), any());
    }

    @Test
    void ingredientsSocketOpensGeminiLiveInIngredientsMode() throws Exception {
        when(socket.getUri()).thenReturn(URI.create(
                "ws://localhost/ws/audio?sessionId=" + sessionId + "&mode=ingredients"));

        handler.afterConnectionEstablished(socket);

        verify(liveBridge).open(eq("sock-1"), eq("ingredients"), eq("sock-1"), eq("en"), any(), any());
    }

    @Test
    void aSnapshotTheSchedulerAlreadyPushedIsNotSentASecondTime() throws Exception {
        when(voiceCommandService.classify(eq("next"), any())).thenReturn(nextCommand());
        when(schedulerService.tickQuietly(sessionId)).thenReturn(snapshot("Finely chop the onion.", stepId));
        when(instructionPersonalizationService.personalize(any(), any(), any(), any(), anyInt(), any()))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(schedulerService.completeStep(sessionId, stepId)).thenAnswer(invocation -> {
            SessionSnapshotDto pushed = snapshot("Heat the pan and saute the onions.", stepId);
            // exactly what SchedulerService.tick() does inside completeStep() for real
            notificationService.pushSnapshot(sessionId, pushed);
            return pushed;
        });

        handler.handleTextMessage(socket, userText("next"));

        List<JsonNode> frames = snapshotFrames();
        assertEquals(1, frames.size(),
                "the requester already got the broadcast - a second copy is the duplicate reply");
        assertTrue(frames.get(0).path("seq").asLong() > 0, "every frame carries a sequence number");
        // Resolving the implicit step must not dispatch-and-speak on its own.
        verify(schedulerService, never()).tick(sessionId);
        verify(schedulerService).tickQuietly(sessionId);
    }

    @Test
    void aSnapshotTheSchedulerNeverPushedStillReachesTheRequester() throws Exception {
        when(voiceCommandService.classify(eq("next"), any())).thenReturn(nextCommand());
        when(schedulerService.tickQuietly(sessionId)).thenReturn(snapshot("Finely chop the onion.", stepId));
        // e.g. the "session is no longer active" early return: returned before any push
        when(schedulerService.completeStep(sessionId, stepId))
                .thenReturn(snapshot("This cooking session is no longer active.", null));

        handler.handleTextMessage(socket, userText("next"));

        List<JsonNode> frames = snapshotFrames();
        assertEquals(1, frames.size(), "an unpushed snapshot must still be delivered directly");
        assertTrue(frames.get(0).path("seq").asLong() > 0, "every frame carries a sequence number");
    }

    @Test
    void aSecondCommandAfterTheFirstPushStillDeliversOneFrameEach() throws Exception {
        when(voiceCommandService.classify(eq("next"), any())).thenReturn(nextCommand());
        when(schedulerService.tickQuietly(sessionId)).thenReturn(snapshot("Finely chop the onion.", stepId));
        when(instructionPersonalizationService.personalize(any(), any(), any(), any(), anyInt(), any()))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(schedulerService.completeStep(eq(sessionId), eq(stepId))).thenAnswer(invocation -> {
            SessionSnapshotDto pushed = snapshot("Add the tomatoes.", stepId);
            notificationService.pushSnapshot(sessionId, pushed);
            return pushed;
        });

        handler.handleTextMessage(socket, userText("next"));
        handler.handleTextMessage(socket, userText("next"));

        assertEquals(2, snapshotFrames().size(), "two commands, two snapshots - never three");
    }

    @Test
    void aRejectedCommandRepliesWithAnErrorInsteadOfClosingTheSocket() throws Exception {
        when(voiceCommandService.classify(eq("next"), any())).thenReturn(nextCommand());
        when(schedulerService.tickQuietly(sessionId)).thenReturn(snapshot("Add the tea leaves.", stepId));
        // Used to escape the handler, which made Spring close the socket mid-cook.
        when(schedulerService.completeStep(sessionId, stepId))
                .thenThrow(new IllegalStateException("Step is not currently active (status=PENDING)"));

        handler.handleTextMessage(socket, userText("next"));

        List<JsonNode> errors = framesOfType("error");
        assertEquals(1, errors.size(), "the failure must be reported on the same socket");
        assertTrue(errors.get(0).path("data").path("message").asText().contains("isn't active"));
    }

    @Test
    void microphonePcmFramesAreForwardedWithoutBuffering() {
        byte[] pcm = {1, 2, 3, 4};

        handler.handleBinaryMessage(socket, new BinaryMessage(ByteBuffer.wrap(pcm)));

        verify(liveBridge).sendAudio(eq("sock-1"), argThat(actual -> Arrays.equals(actual, pcm)));
    }

    @Test
    void textInputWhenLiveBridgeIsNotReadyReportsAnErrorInsteadOfClosingTheSocket() throws Exception {
        org.mockito.Mockito.doThrow(new IllegalStateException("Gemini Live session is not ready."))
                .when(liveBridge).sendText(eq("sock-1"), eq("next step"));

        handler.handleTextMessage(socket, new TextMessage(
                objectMapper.writeValueAsString(Map.of("type", "text_input", "text", "next step"))));

        List<JsonNode> errors = framesOfType("error");
        assertEquals(1, errors.size());
        assertTrue(errors.get(0).path("data").path("message").asText().contains("reconnecting"));
    }

    @Test
    void audioEndForwardsToLiveBridge() throws Exception {
        handler.handleTextMessage(socket, new TextMessage(
                objectMapper.writeValueAsString(Map.of("type", "audio_end"))));

        verify(liveBridge).sendAudioStreamEnd("sock-1");
    }

    @Test
    void promptUsesQueuedPromptPath() throws Exception {
        handler.handleTextMessage(socket, new TextMessage(
                objectMapper.writeValueAsString(Map.of("type", "prompt", "text", "Timer is done."))));

        verify(liveBridge).sendPrompt(eq("sock-1"), eq("Say this naturally to the user: Timer is done."));
    }

    @Test
    void sendAudioFailureIsCaughtInsteadOfCrashingTheSocket() {
        org.mockito.Mockito.doThrow(new IllegalStateException("Gemini Live socket closed"))
                .when(liveBridge).sendAudio(eq("sock-1"), any());

        handler.handleBinaryMessage(socket, new BinaryMessage(ByteBuffer.wrap(new byte[]{1, 2, 3})));

        verify(liveBridge).sendAudio(eq("sock-1"), any());
    }

    @Test
    void multipleIngredientActionsInOneTurnOnlyForwardOnce() throws Exception {
        when(socket.getUri()).thenReturn(URI.create(
                "ws://localhost/ws/audio?sessionId=" + sessionId + "&mode=ingredients"));
        org.mockito.ArgumentCaptor<java.util.function.Consumer<JsonNode>> eventCaptor =
                org.mockito.ArgumentCaptor.forClass(java.util.function.Consumer.class);
        handler.afterConnectionEstablished(socket);
        verify(liveBridge).open(eq("sock-1"), eq("ingredients"), eq("sock-1"), eq("en"), eventCaptor.capture(), any());

        JsonNode batch = objectMapper.readTree("""
                {"functionCalls":[
                  {"id":"1","name":"ingredient_action","args":{"action":"OKAY"}},
                  {"id":"2","name":"ingredient_action","args":{"action":"OKAY"}}
                ]}
                """);
        eventCaptor.getValue().accept(batch);

        long deadline = System.currentTimeMillis() + 1000;
        while (framesOfType("ingredient_command").isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        Thread.sleep(60);

        assertEquals(1, framesOfType("ingredient_command").size());
        verify(liveBridge, org.mockito.Mockito.timeout(1000)).sendToolResponses(eq("sock-1"), any());
    }

    @Test
    void nextResolvesSingleActiveStoveStepWhenCurrentUserTaskIsNull() throws Exception {
        UUID stoveStepId = UUID.randomUUID();
        SessionSnapshotDto stoveOnly = new SessionSnapshotDto();
        stoveOnly.sessionId = sessionId;
        stoveOnly.sessionStatus = "ACTIVE";
        stoveOnly.message = "Heat the ghee.";
        com.example.voice_assistant.dto.response.StoveStatusDto stove =
                new com.example.voice_assistant.dto.response.StoveStatusDto();
        stove.stoveIndex = 1;
        stove.occupiedByStepId = stoveStepId;
        stoveOnly.stoves = List.of(stove);

        when(voiceCommandService.classify(eq("I am done"), any())).thenReturn(nextCommand());
        when(schedulerService.tickQuietly(sessionId)).thenReturn(stoveOnly);
        when(schedulerService.completeStep(sessionId, stoveStepId))
                .thenReturn(snapshot("Add cumin seeds.", UUID.randomUUID()));

        handler.handleTextMessage(socket, userText("I am done"));

        verify(schedulerService).completeStep(sessionId, stoveStepId);
        assertEquals(0, framesOfType("error").size());
    }

    @Test
    void freeUserAndStoveNextInOneBatchRunsFreeUserFirstAndReturnsActualStepMessage() throws Exception {
        org.mockito.ArgumentCaptor<java.util.function.Consumer<JsonNode>> eventCaptor =
                org.mockito.ArgumentCaptor.forClass(java.util.function.Consumer.class);
        handler.afterConnectionEstablished(socket);
        verify(liveBridge).open(eq("sock-1"), eq("cooking"), eq(sessionId.toString()), eq("en"), eventCaptor.capture(), any());

        when(liveToolDispatcher.dispatch(any(), any())).thenAnswer(invocation -> {
            JsonNode fn = invocation.getArgument(0);
            java.util.function.Function<VoiceCommandResultDto, Map<String, Object>> exec =
                    invocation.getArgument(1);
            VoiceCommandResultDto cmd = objectMapper.treeToValue(fn.path("args"), VoiceCommandResultDto.class);
            return exec.apply(cmd);
        });
        when(schedulerService.releaseUser(sessionId))
                .thenReturn(snapshot("User freed.", UUID.randomUUID()));
        when(schedulerService.completeStoveSteps(eq(sessionId), eq(List.of(1))))
                .thenReturn(snapshot("On stove 1: Add cumin seeds.", UUID.randomUUID()));
        when(schedulerService.status(sessionId))
                .thenReturn(snapshot("STALE STATUS MESSAGE", UUID.randomUUID()));

        JsonNode batch = objectMapper.readTree("""
                {"functionCalls":[
                  {"id":"1","name":"execute_cooking_command","args":{"command":"NEXT","stoveIndex":1}},
                  {"id":"2","name":"execute_cooking_command","args":{"command":"FREE_USER"}}
                ]}
                """);
        eventCaptor.getValue().accept(batch);

        org.mockito.ArgumentCaptor<List<Map<String, Object>>> respCaptor =
                org.mockito.ArgumentCaptor.forClass(List.class);
        verify(liveBridge, org.mockito.Mockito.timeout(1000)).sendToolResponses(eq("sock-1"), respCaptor.capture());

        org.mockito.InOrder order = org.mockito.Mockito.inOrder(schedulerService);
        order.verify(schedulerService).releaseUser(sessionId);
        order.verify(schedulerService).completeStoveSteps(eq(sessionId), eq(List.of(1)));

        List<Map<String, Object>> responses = respCaptor.getValue();
        assertEquals(2, responses.size());
        @SuppressWarnings("unchecked")
        Map<String, Object> stoveResp = (Map<String, Object>) responses.get(1).get("response");
        assertEquals("On stove 1: Add cumin seeds.", stoveResp.get("message"));
    }

    @Test
    void duplicateGenericNextInSameBatchIsExecutedOnlyOnce() throws Exception {
        org.mockito.ArgumentCaptor<java.util.function.Consumer<JsonNode>> eventCaptor =
                org.mockito.ArgumentCaptor.forClass(java.util.function.Consumer.class);
        handler.afterConnectionEstablished(socket);
        verify(liveBridge).open(eq("sock-1"), eq("cooking"), eq(sessionId.toString()), eq("en"), eventCaptor.capture(), any());

        when(liveToolDispatcher.dispatch(any(), any())).thenAnswer(invocation -> {
            JsonNode fn = invocation.getArgument(0);
            java.util.function.Function<VoiceCommandResultDto, Map<String, Object>> exec =
                    invocation.getArgument(1);
            VoiceCommandResultDto cmd = objectMapper.treeToValue(fn.path("args"), VoiceCommandResultDto.class);
            return exec.apply(cmd);
        });
        when(schedulerService.tickQuietly(sessionId)).thenReturn(snapshot("Step 1.", stepId));
        when(schedulerService.completeStep(sessionId, stepId))
                .thenReturn(snapshot("Step 2.", UUID.randomUUID()));
        when(schedulerService.status(sessionId))
                .thenReturn(snapshot("Step 2.", UUID.randomUUID()));

        JsonNode batch = objectMapper.readTree("""
                {"functionCalls":[
                  {"id":"1","name":"execute_cooking_command","args":{"command":"NEXT"}},
                  {"id":"2","name":"execute_cooking_command","args":{"command":"NEXT"}}
                ]}
                """);
        eventCaptor.getValue().accept(batch);

        verify(liveBridge, org.mockito.Mockito.timeout(1000)).sendToolResponses(eq("sock-1"), any());
        verify(schedulerService, org.mockito.Mockito.times(1)).completeStep(sessionId, stepId);
    }

    @Test
    void languageQueryParamSetLanguageAndRepeatAreForwardedToLiveBridge() throws Exception {
        when(socket.getUri()).thenReturn(URI.create(
                "ws://localhost/ws/audio?sessionId=" + sessionId + "&lang=te"));
        when(schedulerService.status(sessionId))
                .thenReturn(snapshot("Simmer the curry for 5 minutes.", stepId));

        handler.afterConnectionEstablished(socket);
        verify(liveBridge).open(eq("sock-1"), eq("cooking"), eq(sessionId.toString()), eq("te"), any(), any());

        handler.handleTextMessage(socket, new TextMessage(
                objectMapper.writeValueAsString(Map.of("type", "set_language", "language", "hi"))));
        verify(liveBridge).updateLanguage("sock-1", "hi");

        handler.handleTextMessage(socket, new TextMessage(
                objectMapper.writeValueAsString(Map.of("type", "repeat"))));
        verify(liveBridge).sendPrompt(eq("sock-1"),
                eq("Repeat this step clearly for the user: Simmer the curry for 5 minutes."));
    }

    private VoiceCommandResultDto nextCommand() {
        VoiceCommandResultDto dto = new VoiceCommandResultDto();
        dto.command = "NEXT";
        return dto;
    }

    private SessionSnapshotDto snapshot(String message, UUID taskStepId) {
        SessionSnapshotDto snapshot = new SessionSnapshotDto();
        snapshot.sessionId = sessionId;
        snapshot.sessionStatus = "ACTIVE";
        snapshot.message = message;
        if (taskStepId != null) {
            UserTaskDto task = new UserTaskDto();
            task.stepId = taskStepId;
            task.instruction = message;
            snapshot.currentUserTask = task;
        }
        return snapshot;
    }

    private TextMessage userText(String text) throws Exception {
        return new TextMessage(objectMapper.writeValueAsString(Map.of("type", "user_text", "text", text)));
    }

    private List<JsonNode> snapshotFrames() throws Exception {
        return framesOfType("session_snapshot");
    }

    private List<JsonNode> framesOfType(String type) throws Exception {
        List<JsonNode> frames = new ArrayList<>();
        for (TextMessage message : sent) {
            JsonNode node = objectMapper.readTree(message.getPayload());
            if (type.equals(node.path("type").asText())) frames.add(node);
        }
        return frames;
    }
}

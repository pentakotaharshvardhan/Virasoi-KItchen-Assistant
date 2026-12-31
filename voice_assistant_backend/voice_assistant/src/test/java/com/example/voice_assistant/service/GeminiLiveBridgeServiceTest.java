package com.example.voice_assistant.service;

import com.example.voice_assistant.properties.LiveVoiceProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.WebSocket;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class GeminiLiveBridgeServiceTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    @SuppressWarnings("unchecked")
    void setupOmitsThinkingConfigWhenBlankAndUsesSavedResumptionHandle() throws Exception {
        LiveVoiceProperties props = new LiveVoiceProperties();
        props.setModel("gemini-4-live");
        props.setThinkingLevel("");
        GeminiLiveBridgeService service = new GeminiLiveBridgeService(props, objectMapper);
        WebSocket socket = mock(WebSocket.class);
        service.registerSessionForTest("c1", "cooking", "sess-1", socket, e -> {}, pcm -> {});

        service.handleServerMessageForTest("c1",
                "{\"sessionResumptionUpdate\":{\"resumable\":true,\"newHandle\":\"handle-42\"}}");

        Map<String, Object> root = service.setupPayload("cooking", "sess-1");
        Map<String, Object> setup = (Map<String, Object>) root.get("setup");
        Map<String, Object> genConfig = (Map<String, Object>) setup.get("generationConfig");
        Map<String, Object> resumption = (Map<String, Object>) setup.get("sessionResumption");

        assertEquals(List.of("AUDIO"), genConfig.get("responseModalities"));
        assertFalse(genConfig.containsKey("thinkingConfig"));
        assertEquals("handle-42", resumption.get("handle"));
        service.shutdown();
    }

    @Test
    @SuppressWarnings("unchecked")
    void ingredientsSetupUsesAudioWithoutOutputTranscription() {
        LiveVoiceProperties props = new LiveVoiceProperties();
        GeminiLiveBridgeService service = new GeminiLiveBridgeService(props, objectMapper);

        Map<String, Object> root = service.setupPayload("ingredients", "c1");
        Map<String, Object> setup = (Map<String, Object>) root.get("setup");
        Map<String, Object> genConfig = (Map<String, Object>) setup.get("generationConfig");

        assertEquals(List.of("AUDIO"), genConfig.get("responseModalities"));
        assertTrue(setup.containsKey("inputAudioTranscription"));
        assertFalse(setup.containsKey("outputAudioTranscription"));
        assertFalse(setup.containsKey("tools"));
        service.shutdown();
    }

    @Test
    void sendAudioSupportsMediaChunksFormat() throws Exception {
        LiveVoiceProperties props = new LiveVoiceProperties();
        props.setAudioInputFormat("mediaChunks");
        GeminiLiveBridgeService service = new GeminiLiveBridgeService(props, objectMapper);
        WebSocket socket = mock(WebSocket.class);
        when(socket.send(anyString())).thenReturn(true);
        service.registerSessionForTest("c1", "cooking", "sess-1", socket, e -> {}, pcm -> {});

        service.sendAudio("c1", new byte[]{1, 2, 3, 4});

        ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
        verify(socket).send(captor.capture());
        JsonNode sent = objectMapper.readTree(captor.getValue());
        assertTrue(sent.path("realtimeInput").path("mediaChunks").isArray());
        assertEquals("audio/pcm;rate=16000",
                sent.path("realtimeInput").path("mediaChunks").get(0).path("mimeType").asText());
        service.shutdown();
    }

    @Test
    void promptQueuesWhileTurnIsInFlightAndFlushesOnTurnComplete() throws Exception {
        LiveVoiceProperties props = new LiveVoiceProperties();
        GeminiLiveBridgeService service = new GeminiLiveBridgeService(props, objectMapper);
        WebSocket socket = mock(WebSocket.class);
        when(socket.send(anyString())).thenReturn(true);
        List<JsonNode> events = new ArrayList<>();
        service.registerSessionForTest("c1", "cooking", "sess-1", socket, events::add, pcm -> {});

        service.handleServerMessageForTest("c1",
                "{\"serverContent\":{\"outputTranscription\":{\"text\":\"Stir now.\"}}}");
        service.sendPrompt("c1", "Timer done!");

        verify(socket, never()).send(anyString());

        service.handleServerMessageForTest("c1",
                "{\"serverContent\":{\"turnComplete\":true}}");

        ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
        verify(socket).send(captor.capture());
        assertTrue(captor.getValue().contains("Timer done!"));
        service.shutdown();
    }

    @Test
    void goAwayForwardsSessionExpiringEvent() throws Exception {
        LiveVoiceProperties props = new LiveVoiceProperties();
        GeminiLiveBridgeService service = new GeminiLiveBridgeService(props, objectMapper);
        WebSocket socket = mock(WebSocket.class);
        List<JsonNode> events = new ArrayList<>();
        service.registerSessionForTest("c1", "cooking", "sess-1", socket, events::add, pcm -> {});

        service.handleServerMessageForTest("c1", "{\"goAway\":{\"timeLeft\":\"30s\"}}");

        assertEquals(1, events.size());
        assertEquals("session_expiring", events.get(0).path("type").asText());
        assertEquals("30s", events.get(0).path("timeLeft").asText());
        service.shutdown();
    }

    @Test
    void inactivityCloseCode1008IsRecoverableWhilePolicyErrorsStayFatal() {
        assertFalse(GeminiLiveBridgeService.isFatalCloseCode(
                1008, "Session closed due to client inactivity."));
        assertFalse(GeminiLiveBridgeService.shouldClearResumptionHandle(
                1008, "Session closed due to client inactivity."));
        assertFalse(GeminiLiveBridgeService.isFatalCloseCode(
                1008, "BidiGenerateContent session is already connected to an existing client"));
        assertTrue(GeminiLiveBridgeService.shouldClearResumptionHandle(
                1008, "BidiGenerateContent session is already connected to an existing client"));
        assertTrue(GeminiLiveBridgeService.isFatalCloseCode(
                1008, "API key rejected by policy"));
        assertTrue(GeminiLiveBridgeService.isFatalCloseCode(1008, null));
        assertTrue(GeminiLiveBridgeService.isFatalCloseCode(1003, "unsupported"));
        assertTrue(GeminiLiveBridgeService.isFatalCloseCode(1007, "invalid payload"));
    }
}

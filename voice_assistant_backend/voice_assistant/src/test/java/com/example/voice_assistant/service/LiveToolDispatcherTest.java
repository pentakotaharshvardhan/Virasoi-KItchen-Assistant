package com.example.voice_assistant.service;

import com.example.voice_assistant.dto.ai.VoiceCommandResultDto;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class LiveToolDispatcherTest {
    private final LiveToolDispatcher dispatcher = new LiveToolDispatcher(new ObjectMapper());

    @Test
    void dispatchesTypedCookingArgumentsToTheExistingCommandHandler() {
        AtomicReference<VoiceCommandResultDto> executed = new AtomicReference<>();
        var call = new ObjectMapper().createObjectNode()
                .put("name", "execute_cooking_command");
        call.set("args", new ObjectMapper().createObjectNode()
                .put("command", "EXTEND_TIMER")
                .put("timerSeconds", 120));

        Map<String, Object> result = dispatcher.dispatch(
                call, command -> {
                    executed.set(command);
                    return Map.of("success", true);
                });

        assertEquals("EXTEND_TIMER", executed.get().command);
        assertEquals(120, executed.get().timerSeconds);
        assertEquals(true, result.get("success"));
    }

    @Test
    void rejectsUnknownLiveTools() {
        var call = new ObjectMapper().createObjectNode().put("name", "delete_everything");

        assertThrows(IllegalArgumentException.class,
                () -> dispatcher.dispatch(call, command -> Map.of()));
    }
}

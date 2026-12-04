package com.example.voice_assistant.service;

import com.example.voice_assistant.dto.ai.VoiceCommandResultDto;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.function.Function;

@Service
public class LiveToolDispatcher {
    private final ObjectMapper objectMapper;

    public LiveToolDispatcher(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public Map<String, Object> dispatch(
            JsonNode functionCall,
            Function<VoiceCommandResultDto, Map<String, Object>> commandExecutor) {
        String name = functionCall.path("name").asText("");
        if (!"execute_cooking_command".equals(name)) {
            throw new IllegalArgumentException("Unsupported live tool: " + name);
        }

        JsonNode args = functionCall.path("args");
        if (!args.isObject() || !args.hasNonNull("command")) {
            throw new IllegalArgumentException("The cooking command tool requires a command.");
        }

        VoiceCommandResultDto command;
        try {
            command = objectMapper.treeToValue(args, VoiceCommandResultDto.class);
        } catch (Exception e) {
            throw new IllegalArgumentException("Invalid cooking command tool arguments.", e);
        }
        try {
            VoiceCommandService.Command.valueOf(command.command);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Unsupported cooking command.", e);
        }

        return commandExecutor.apply(command);
    }
}

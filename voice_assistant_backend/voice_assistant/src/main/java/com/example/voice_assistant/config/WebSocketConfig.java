package com.example.voice_assistant.config;

import com.example.voice_assistant.security.JwtHandshakeInterceptor;
import com.example.voice_assistant.security.JwtService;
import com.example.voice_assistant.repository.SessionDishStepRepository;
import com.example.voice_assistant.service.GeminiLiveBridgeService;
import com.example.voice_assistant.service.LiveToolDispatcher;
import com.example.voice_assistant.service.SchedulerService;
import com.example.voice_assistant.service.VoiceCommandService;
import com.example.voice_assistant.websocket.ClientVoiceWebSocketHandler;
import com.example.voice_assistant.websocket.WebSocketSessionRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

@Configuration
@EnableWebSocket
public class WebSocketConfig implements WebSocketConfigurer {

    private final SchedulerService schedulerService;
    private final WebSocketSessionRegistry registry;
    private final ObjectMapper objectMapper;
    private final JwtService jwtService;

    private final VoiceCommandService voiceCommandService;
    private final SessionDishStepRepository sessionDishStepRepository;
    private final GeminiLiveBridgeService liveBridge;
    private final LiveToolDispatcher liveToolDispatcher;

    public WebSocketConfig(SchedulerService schedulerService, WebSocketSessionRegistry registry,
                           ObjectMapper objectMapper, JwtService jwtService,
                           VoiceCommandService voiceCommandService,
                           SessionDishStepRepository sessionDishStepRepository,
                           GeminiLiveBridgeService liveBridge,
                           LiveToolDispatcher liveToolDispatcher) {
        this.schedulerService = schedulerService;
        this.registry = registry;
        this.objectMapper = objectMapper;
        this.jwtService = jwtService;
        this.voiceCommandService = voiceCommandService; // ADD
        this.sessionDishStepRepository = sessionDishStepRepository;
        this.liveBridge = liveBridge;
        this.liveToolDispatcher = liveToolDispatcher;
    }

    private ClientVoiceWebSocketHandler clientVoiceWebSocketHandler() {
        return new ClientVoiceWebSocketHandler(schedulerService, registry, objectMapper, voiceCommandService,
                sessionDishStepRepository, liveBridge, liveToolDispatcher);
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registryConfig) {
        // /ws/audio?token=<jwt>&sessionId=<uuid> - JwtHandshakeInterceptor rejects the upgrade
        // (HTTP 401) before the handler ever sees the connection if the token is missing/invalid.
        registryConfig.addHandler(clientVoiceWebSocketHandler(), "/ws/audio")
                .addInterceptors(new JwtHandshakeInterceptor(jwtService))
                .setAllowedOrigins("*");
    }

}

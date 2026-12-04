package com.example.voice_assistant.service;

import com.example.voice_assistant.properties.AiProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;

@Service
public class GeminiAudioTranscriptionService implements AudioTranscriptionService {
    private final WebClient.Builder webClientBuilder;
    private final AiProperties aiProperties;
    private final ObjectMapper objectMapper;

    public GeminiAudioTranscriptionService(
            WebClient.Builder webClientBuilder,
            AiProperties aiProperties,
            ObjectMapper objectMapper) {
        this.webClientBuilder = webClientBuilder;
        this.aiProperties = aiProperties;
        this.objectMapper = objectMapper;
    }

    @Override
    public String transcribe(byte[] audioBytes) {
        if (audioBytes == null || audioBytes.length == 0) {
            throw new IllegalArgumentException("The audio recording is empty.");
        }

        Map<String, Object> body = Map.of(
                "contents", List.of(Map.of("parts", List.of(
                        Map.of("text", "Transcribe the spoken words verbatim in the language spoken. "
                                + "Return only the transcript, without translation or commentary."),
                        Map.of("inlineData", Map.of(
                                "mimeType", "audio/wav",
                                "data", Base64.getEncoder().encodeToString(audioBytes)))))));
        String model = aiProperties.getModel().startsWith("models/")
                ? aiProperties.getModel().substring("models/".length())
                : aiProperties.getModel();
        String rawJson = webClientBuilder.baseUrl(aiProperties.getBaseUrl()).build()
                .post()
                .uri(uri -> uri.path("/models/" + model + ":generateContent")
                        .queryParam("key", aiProperties.getApiKey())
                        .build())
                .bodyValue(body)
                .retrieve()
                .bodyToMono(String.class)
                .block(Duration.ofSeconds(aiProperties.getGenerationTimeoutSeconds()));

        try {
            JsonNode candidates = objectMapper.readTree(rawJson).path("candidates");
            if (!candidates.isArray() || candidates.isEmpty()) {
                throw new IllegalStateException("Gemini returned no transcript.");
            }
            StringBuilder transcript = new StringBuilder();
            for (JsonNode part : candidates.path(0).path("content").path("parts")) {
                String text = part.path("text").asText("");
                if (!text.isBlank()) {
                    if (!transcript.isEmpty()) transcript.append(' ');
                    transcript.append(text.trim());
                }
            }
            if (transcript.isEmpty()) {
                throw new IllegalStateException("Gemini returned an empty transcript.");
            }
            return transcript.toString();
        } catch (Exception e) {
            throw new IllegalStateException("Could not read the Gemini audio transcription response.", e);
        }
    }
}

package com.example.voice_assistant.service;

import com.example.voice_assistant.properties.TtsProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Google Cloud Text-to-Speech used by the ingredient flip-card screen.
 *
 * <p>The Flutter app asks the backend to synthesize the current card ("Onion, you need 2 pcs")
 * so the Google Cloud key never ships inside the app. Realtime speech-to-text and the
 * okay/next command detection remain on Gemini 4 Live.</p>
 */
@Service
public class GoogleCloudTtsService {
    private static final String BASE_URL = "https://texttospeech.googleapis.com";

    private final WebClient.Builder webClientBuilder;
    private final TtsProperties properties;
    private final ObjectMapper objectMapper;

    public GoogleCloudTtsService(
            WebClient.Builder webClientBuilder,
            TtsProperties properties,
            ObjectMapper objectMapper) {
        this.webClientBuilder = webClientBuilder;
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    public TtsAudio synthesize(String text) {
        return synthesize(text, null);
    }

    public TtsAudio synthesize(String text, String requestedLanguageCode) {
        String trimmed = text == null ? "" : text.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("Text is required for speech synthesis.");
        }
        String apiKey = properties.getApiKey();
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("Google Cloud TTS is not configured. Set GC_API_KEY.");
        }

        String lang = (requestedLanguageCode == null || requestedLanguageCode.isBlank())
                ? properties.getLanguageCode()
                : requestedLanguageCode.trim();
        Map<String, Object> voice = new LinkedHashMap<>();
        voice.put("languageCode", lang);
        String voiceName = resolveVoiceName(lang);
        if (voiceName != null && !voiceName.isBlank()) {
            voice.put("name", voiceName);
        }

        Map<String, Object> audioConfig = new LinkedHashMap<>();
        audioConfig.put("audioEncoding", properties.getAudioEncoding());
        audioConfig.put("speakingRate", properties.getSpeakingRate());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("input", Map.of("text", trimmed));
        body.put("voice", voice);
        body.put("audioConfig", audioConfig);

        String rawJson = webClientBuilder.baseUrl(BASE_URL).build()
                .post()
                .uri(uri -> uri.path("/v1/text:synthesize")
                        .queryParam("key", apiKey)
                        .build())
                .bodyValue(body)
                .retrieve()
                .bodyToMono(String.class)
                .block(Duration.ofSeconds(20));

        JsonNode node;
        try {
            node = objectMapper.readTree(rawJson);
        } catch (Exception e) {
            throw new IllegalStateException("Could not read the Google Cloud TTS response.", e);
        }
        String encoded = node.path("audioContent").asText("");
        if (encoded.isBlank()) {
            throw new IllegalStateException("Google Cloud TTS returned no audio.");
        }
        try {
            return new TtsAudio(Base64.getDecoder().decode(encoded), mimeType());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("Google Cloud TTS returned invalid audio.", e);
        }
    }

    private String resolveVoiceName(String languageCode) {
        String lower = languageCode.toLowerCase();
        if (lower.startsWith("hi")) return "hi-IN-Wavenet-A";
        if (lower.startsWith("te")) return "te-IN-Standard-A";
        if (lower.equalsIgnoreCase(properties.getLanguageCode())) {
            return properties.getVoiceName();
        }
        return null;
    }

    private String mimeType() {
        String encoding = properties.getAudioEncoding();
        if (encoding == null) return "audio/mpeg";
        return switch (encoding.toUpperCase()) {
            case "OGG_OPUS" -> "audio/ogg";
            case "LINEAR16" -> "audio/wav";
            default -> "audio/mpeg";
        };
    }

    public record TtsAudio(byte[] bytes, String mimeType) {}
}

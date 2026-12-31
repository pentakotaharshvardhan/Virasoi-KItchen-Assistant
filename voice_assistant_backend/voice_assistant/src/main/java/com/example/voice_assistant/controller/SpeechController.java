package com.example.voice_assistant.controller;

import com.example.voice_assistant.service.AudioTranscriptionService;
import com.example.voice_assistant.service.GoogleCloudTtsService;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.Base64;
import java.util.Map;

@RestController
public class SpeechController {
    private final AudioTranscriptionService audioTranscriptionService;
    private final GoogleCloudTtsService ttsService;

    public SpeechController(AudioTranscriptionService audioTranscriptionService,
                            GoogleCloudTtsService ttsService) {
        this.audioTranscriptionService = audioTranscriptionService;
        this.ttsService = ttsService;
    }

    @PostMapping(value = "/api/speech/transcribe", consumes = "multipart/form-data")
    public Map<String, String> transcribe(@RequestParam("file") MultipartFile file) throws IOException {
        return Map.of("text", audioTranscriptionService.transcribe(file.getBytes()));
    }

    /**
     * Google Cloud TTS used by the ingredient flip-card screen. The Flutter app posts
     * {@code {"text": "Onion, you need 2 pcs"}} and receives base64 MP3 audio back.
     */
    @PostMapping("/api/speech/synthesize")
    public Map<String, String> synthesize(@RequestBody Map<String, String> request) {
        String text = request.getOrDefault("text", "");
        String languageCode = request.getOrDefault("languageCode", "");
        GoogleCloudTtsService.TtsAudio audio = ttsService.synthesize(text, languageCode);
        return Map.of(
                "audioBase64", Base64.getEncoder().encodeToString(audio.bytes()),
                "mimeType", audio.mimeType());
    }
}

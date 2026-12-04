package com.example.voice_assistant.controller;

import com.example.voice_assistant.service.AudioTranscriptionService;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.Map;

@RestController
public class SpeechController {
    private final AudioTranscriptionService audioTranscriptionService;

    public SpeechController(AudioTranscriptionService audioTranscriptionService) {
        this.audioTranscriptionService = audioTranscriptionService;
    }

    @PostMapping(value = "/api/speech/transcribe", consumes = "multipart/form-data")
    public Map<String, String> transcribe(@RequestParam("file") MultipartFile file) throws IOException {
        return Map.of("text", audioTranscriptionService.transcribe(file.getBytes()));
    }
}

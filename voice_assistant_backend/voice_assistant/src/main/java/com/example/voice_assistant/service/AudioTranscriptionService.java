package com.example.voice_assistant.service;

public interface AudioTranscriptionService {
    String transcribe(byte[] audioBytes);
}

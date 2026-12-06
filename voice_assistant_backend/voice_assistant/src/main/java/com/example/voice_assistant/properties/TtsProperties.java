package com.example.voice_assistant.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Google Cloud Text-to-Speech configuration.
 *
 * <p>The ingredient checklist speaks each card with Google Cloud TTS, authenticated by
 * {@code GC_API_KEY}. All Gemini features use {@code AI_API_KEY}.</p>
 */
@Component
@ConfigurationProperties(prefix = "voice.tts")
public class TtsProperties {
    private String apiKey;
    private String languageCode = "en-IN";
    private String voiceName = "en-IN-Wavenet-D";
    private String audioEncoding = "MP3";
    private double speakingRate = 1.0;

    public String getApiKey() { return apiKey; }
    public void setApiKey(String apiKey) { this.apiKey = apiKey; }
    public String getLanguageCode() { return languageCode; }
    public void setLanguageCode(String languageCode) { this.languageCode = languageCode; }
    public String getVoiceName() { return voiceName; }
    public void setVoiceName(String voiceName) { this.voiceName = voiceName; }
    public String getAudioEncoding() { return audioEncoding; }
    public void setAudioEncoding(String audioEncoding) { this.audioEncoding = audioEncoding; }
    public double getSpeakingRate() { return speakingRate; }
    public void setSpeakingRate(double speakingRate) { this.speakingRate = speakingRate; }
}

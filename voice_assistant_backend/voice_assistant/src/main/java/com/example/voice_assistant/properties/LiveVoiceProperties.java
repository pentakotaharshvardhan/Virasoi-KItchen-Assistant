package com.example.voice_assistant.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties(prefix = "voice.live")
public class LiveVoiceProperties {
    private String apiKey;
    private String model = "gemini-4-live";
    private String thinkingLevel = "MINIMAL";
    private String voiceName = "Aoede";
    private String audioInputFormat = "audio";
    private boolean personalizeViaRest = false;

    public String getApiKey() { return apiKey; }
    public void setApiKey(String apiKey) { this.apiKey = apiKey; }
    public String getModel() { return model; }
    public void setModel(String model) { this.model = model; }
    public String getThinkingLevel() { return thinkingLevel; }
    public void setThinkingLevel(String thinkingLevel) { this.thinkingLevel = thinkingLevel; }
    public String getVoiceName() { return voiceName; }
    public void setVoiceName(String voiceName) { this.voiceName = voiceName; }
    public String getAudioInputFormat() { return audioInputFormat; }
    public void setAudioInputFormat(String audioInputFormat) { this.audioInputFormat = audioInputFormat; }
    public boolean isPersonalizeViaRest() { return personalizeViaRest; }
    public void setPersonalizeViaRest(boolean personalizeViaRest) { this.personalizeViaRest = personalizeViaRest; }
}

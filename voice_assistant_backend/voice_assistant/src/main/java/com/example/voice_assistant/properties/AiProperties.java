package com.example.voice_assistant.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

@Component
@ConfigurationProperties(prefix = "ai")
public class AiProperties {
    private String baseUrl;
    private String apiKey;
    private String model;
    /**
     * Speech-to-text models tried in order. Gemini 3.5 Flash is the primary STT
     * model; the lite models are fallbacks for transient 503 / high-demand errors.
     * Override with a comma-separated GEMINI_STT_MODELS env var.
     */
    private List<String> sttModels = new ArrayList<>(List.of(
            "gemini-3.5-flash",
            "gemini-3.5-flash-lite",
            "gemini-3.1-flash-lite"
    ));
    /**
     * The contextual helper is the only call that may carry an image (the screen screenshot),
     * so every model listed here MUST accept multimodal (text + inline image) input. Models are
     * tried in order: busy/rate-limited/quota-exhausted/errored models are skipped and the next
     * one answers. Override with a comma-separated AI_HELPER_MODELS env var.
     */
    private List<String> helperModels = new ArrayList<>(List.of(
            "gemini-3.5-flash",
            "gemini-3.1-flash-lite",
            "gemini-2.5-flash"
    ));
    private int helperTimeoutSeconds = 25;
    /**
     * Whole-request budget for the helper, shared by every fallback attempt. Keeps a chain of
     * busy models from holding the request open longer than the app's own HTTP timeout.
     */
    private int helperTotalTimeoutSeconds = 45;
    /** Interactive calls (classify/help/personalize): fail over to local logic quickly. */
    private int timeoutSeconds = 10;
    /** Recipe formatting/generation is a long single AI call - give Gemini room to answer. */
    private int generationTimeoutSeconds = 60;

    public String getBaseUrl() { return baseUrl; }
    public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
    public String getApiKey() { return apiKey; }
    public void setApiKey(String apiKey) { this.apiKey = apiKey; }
    public String getModel() { return model; }
    public void setModel(String model) { this.model = model; }
    public List<String> getSttModels() { return sttModels; }
    public void setSttModels(List<String> sttModels) { this.sttModels = sttModels; }
    public List<String> getHelperModels() { return helperModels; }
    public void setHelperModels(List<String> helperModels) { this.helperModels = helperModels; }
    public int getHelperTimeoutSeconds() { return helperTimeoutSeconds; }
    public void setHelperTimeoutSeconds(int helperTimeoutSeconds) {
        this.helperTimeoutSeconds = helperTimeoutSeconds;
    }
    public int getHelperTotalTimeoutSeconds() { return helperTotalTimeoutSeconds; }
    public void setHelperTotalTimeoutSeconds(int helperTotalTimeoutSeconds) {
        this.helperTotalTimeoutSeconds = helperTotalTimeoutSeconds;
    }
    public int getTimeoutSeconds() { return timeoutSeconds; }
    public void setTimeoutSeconds(int timeoutSeconds) { this.timeoutSeconds = timeoutSeconds; }
    public int getGenerationTimeoutSeconds() { return generationTimeoutSeconds; }
    public void setGenerationTimeoutSeconds(int generationTimeoutSeconds) {
        this.generationTimeoutSeconds = generationTimeoutSeconds;
    }
}

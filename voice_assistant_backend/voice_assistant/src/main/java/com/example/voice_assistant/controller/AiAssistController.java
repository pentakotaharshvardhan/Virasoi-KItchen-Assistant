package com.example.voice_assistant.controller;

import com.example.voice_assistant.dto.ai.VoiceCommandResultDto;
import com.example.voice_assistant.service.InstructionPersonalizationService;
import com.example.voice_assistant.service.SchedulerService;
import com.example.voice_assistant.service.VoiceCommandService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
public class AiAssistController {

    private final VoiceCommandService voiceCommandService;
    private final InstructionPersonalizationService instructionPersonalizationService;
    private final SchedulerService schedulerService;

    public AiAssistController(VoiceCommandService voiceCommandService,
                              InstructionPersonalizationService instructionPersonalizationService,
                              SchedulerService schedulerService) {
        this.voiceCommandService = voiceCommandService;
        this.instructionPersonalizationService = instructionPersonalizationService;
        this.schedulerService = schedulerService;
    }

    /** Classifies a transcript into a command and validated parameters. Ingredient candidates
     *  let REMOVE resolve to the exact names currently shown in the UI. */
    @PostMapping("/api/ai/command")
    public VoiceCommandResultDto classifyCommand(@Valid @RequestBody ClassifyCommandRequest request) {
        return voiceCommandService.classify(request.transcript, request.availableIngredientNames);
    }

    @PostMapping("/api/ai/personalize-instruction")
    public Map<String, String> personalizeInstruction(@Valid @RequestBody PersonalizeInstructionRequest request) {
        String text = instructionPersonalizationService.personalize(
                request.instruction,
                request.ingredientName,
                request.quantityPerServe,
                request.unit,
                request.servesRequested == null ? 1 : request.servesRequested,
                request.stoveIndex
        );
        return Map.of("text", text);
    }

    /** Dedicated Q&A for the standalone Help screen - always answers directly, no classification. */
    @PostMapping("/api/ai/help")
    public Map<String, String> help(@Valid @RequestBody HelpQuestionRequest request) {
        return Map.of("answer", voiceCommandService.answerHelpQuestion(request.question));
    }

    /** One-shot contextual help. Requests and optional screenshots are not persisted. */
    @PostMapping("/api/ai/helper")
    public Map<String, String> contextualHelp(@Valid @RequestBody ContextualHelpRequest request) {
        String liveContext = request.sessionId == null
                ? null
                : schedulerService.helpContext(request.sessionId);
        return Map.of("answer", voiceCommandService.answerContextualHelp(
                request.question, request.screenName, request.screenSummary, request.screenshot,
                liveContext));
    }

    /** Reference list of example phrases per command, so the Help screen can show users exactly
     *  what to say instead of hardcoding a second copy of the list in Flutter. */
    @GetMapping("/api/ai/help/commands")
    public List<VoiceCommandService.CommandExample> commandReference() {
        return VoiceCommandService.CANONICAL_EXAMPLES;
    }

    public static class ClassifyCommandRequest {
        @NotBlank
        public String transcript;

        @Size(max = 100)
        public List<@NotBlank @Size(max = 120) String> availableIngredientNames = List.of();
    }

    public static class PersonalizeInstructionRequest {
        @NotBlank
        public String instruction;
        public String ingredientName;
        public BigDecimal quantityPerServe;
        public String unit;
        public Integer servesRequested;
        public Integer stoveIndex;
    }

    public static class HelpQuestionRequest {
        @NotBlank
        public String question;
    }

    public static class ContextualHelpRequest {
        @NotBlank
        @Size(max = 600)
        public String question;

        /** Optional: lets the helper answer with the current cooking state (compact, ~700 chars). */
        public UUID sessionId;

        @Size(max = 80)
        public String screenName;

        @Size(max = 1000)
        public String screenSummary;

        @Size(max = 2_000_000)
        public byte[] screenshot;
    }
}


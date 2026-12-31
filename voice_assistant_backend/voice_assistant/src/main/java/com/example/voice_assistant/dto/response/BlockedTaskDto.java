package com.example.voice_assistant.dto.response;

/** Explains why a dish's next pending step is waiting and what unlocks it. */
public class BlockedTaskDto {
    public String dishName;
    public int stepNumber;
    public String stepInstruction;
    /** STOVE | USER | STOVE_AND_USER | ANNOUNCEMENT */
    public String lockedBy;
    public String reason;
    public String unlockCommand;
    /** Short phrase the UI can send on tap (matches a normal voice command). */
    public String quickCommand;
}

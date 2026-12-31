package com.example.voice_assistant.dto.response;

import com.fasterxml.jackson.annotation.JsonIgnore;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Full picture of a session: sent after every scheduler tick, over the WebSocket and from the status REST endpoint. */
public class SessionSnapshotDto {
    public UUID sessionId;
    public String sessionStatus;
    public List<StoveStatusDto> stoves = new ArrayList<>();
    public UserTaskDto currentUserTask; // null when the user has nothing to do right now
    public List<DishSnapshotDto> dishes = new ArrayList<>();
    /** Pending head steps that cannot start yet, with the resource blocking them and how to unlock. */
    public List<BlockedTaskDto> blockedTasks = new ArrayList<>();
    public String message; // human-readable prompt the assistant should speak next

    /** Identity of the announcement currently being spoken (null for generic status messages).
     *  The app dedupes by this id + kind instead of by text, so AI-personalized rewordings of
     *  the same step are never spoken twice. */
    public UUID announcementStepId;
    public String announcementKind; // ASSIGNED | TIMER_DONE | COMPLETED

    /** True when this snapshot was triggered by a Gemini Live tool call whose toolResponse
     *  already returned the updated message to Gemini. Flutter updates the UI without sending
     *  a duplicate prompt back to the model. */
    public boolean spokenByTool = false;

    /** Set by NotificationService.pushSnapshot(): every socket of the session has already been
     *  given this frame, so the WebSocket handler must not send it to the requester a second
     *  time (that double delivery is what made one "next" show up twice in the chat). */
    @JsonIgnore
    public boolean alreadyPushed = false;
}

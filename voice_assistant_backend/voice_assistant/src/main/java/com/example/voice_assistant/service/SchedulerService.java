package com.example.voice_assistant.service;

import com.example.voice_assistant.dto.response.*;
import com.example.voice_assistant.entity.*;
import com.example.voice_assistant.entity.enums.DishStatus;
import com.example.voice_assistant.entity.enums.SessionStatus;
import com.example.voice_assistant.entity.enums.StepStatus;
import com.example.voice_assistant.entity.enums.StepType;
import com.example.voice_assistant.exception.ResourceNotFoundException;
import com.example.voice_assistant.repository.CookingSessionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * THE BRAIN of the assistant.
 *
 * Models the kitchen as a tiny OS-style resource scheduler with two resource pools:
 *   - N stove resources (StoveResource rows, N = session.numberOfStoves)
 *   - 1 user resource (there's only one cook)
 *
 * Every dish is a "process" walking through an ordered list of "instructions" (SessionDishStep).
 * Each instruction declares what resource it needs (StepType: STOVE / USER_ACTION /
 * STOVE_AND_USER / PASSIVE).
 * tick() is the scheduler's dispatch loop: for every active dish, if its current step's required
 * resource is free, the step is dispatched (assigned) - first-come-first-served across dishes,
 * ordered by the order they were added to the session (priorityOrder), mirroring FCFS scheduling.
 * PASSIVE steps need no resource and start immediately (background work, e.g. "let it rest").
 *
 * This is exactly how the app avoids ever double-booking a stove, and how it fills otherwise-idle
 * user time on dish B with a chopping/whisking task while dish A simmers unattended on the stove.
 */
@Service
public class SchedulerService {

    private final CookingSessionRepository sessionRepository;
    private final TimerService timerService;
    private final NotificationService notificationService;
    private final CookingSessionService cookingSessionService;
    private final ObjectProvider<SchedulerService> self;

    private static final Logger log = LoggerFactory.getLogger(SchedulerService.class);

    private static final Duration USER_REMINDER_INTERVAL = Duration.ofMinutes(6);

    /** Ordered announcement kinds; higher ordinal wins when the same step is re-announced. */
    private enum AnnouncementKind { ASSIGNED, TIMER_DONE, COMPLETED }

    private record Announcement(UUID stepId, AnnouncementKind kind) {}


    public SchedulerService(CookingSessionRepository sessionRepository, TimerService timerService,
                             NotificationService notificationService, CookingSessionService cookingSessionService,
                             ObjectProvider<SchedulerService> self) {
        this.sessionRepository = sessionRepository;
        this.timerService = timerService;
        this.notificationService = notificationService;
        this.cookingSessionService = cookingSessionService;
        this.self = self;
    }

    /** Re-evaluates the whole session, dispatching any steps whose required resource just became free. */
    @Transactional
    public SessionSnapshotDto tick(UUID sessionId) {
        CookingSession session = loadSessionForUpdate(sessionId);
        return tickInternal(session, true, new ArrayList<>());
    }

    /**
     * Same dispatch pass as {@link #tick(UUID)}, but without notifying any socket.
     *
     * <p>Used when a caller only needs to *read* the current instruction (e.g. the WebSocket
     * handler resolving the implicit "current user task"). A lookup must never speak a snapshot
     * on its own: the action that follows already pushes exactly one frame, and a lookup that
     * also pushed made one "next" produce two different-sounding instructions.</p>
     */
    @Transactional
    public SessionSnapshotDto tickQuietly(UUID sessionId) {
        CookingSession session = loadSessionForUpdate(sessionId);
        return tickInternal(session, false, new ArrayList<>());
    }

    private SessionSnapshotDto tickInternal(CookingSession session, boolean notify,
                                            List<String> completedDishNames) {
        if (session.getStatus() != SessionStatus.ACTIVE) {
            return buildSnapshot(session, session.getStatus() == SessionStatus.CANCELLED
                    ? "This cooking session was cancelled."
                    : "This session has already finished.");
        }

        log.debug("TICK start session={} notify={} dishes={}", session.getId(), notify, session.getDishes().size());

        // Loop so that auto-completing PASSIVE (no-timer) steps immediately free up the next
        // step in that dish within the same tick, instead of waiting for an external event.
        boolean changed = true;
        int guard = 0;
        while (changed && guard++ < 100) {
            changed = dispatchOnce(session, completedDishNames);
        }

        log.debug("TICK end session={} passes={} completedDishes={}", session.getId(), guard, completedDishNames);

        sessionRepository.save(session);
        cookingSessionService.markSessionCompletedIfAllDishesDone(session);
        if (session.getStatus() == SessionStatus.COMPLETED) {
            timerService.cancelTimersForSession(session.getId());
        }

        SessionSnapshotDto snapshot = buildSnapshot(session, computeMessage(session, completedDishNames));
        if (notify) {
            notificationService.pushSnapshot(session.getId(), snapshot);
        }
        return snapshot;
    }

    /** Current state of the session WITHOUT dispatching or notifying anyone. Used when a client
     *  (re)connects mid-cook and needs the active instruction spoken back to it. */
    public SessionSnapshotDto status(UUID sessionId) {
        CookingSession session = loadSession(sessionId);
        String message = session.getStatus() == SessionStatus.ACTIVE
                ? computeMessage(session, List.of())
                : session.getStatus() == SessionStatus.CANCELLED
                        ? "This cooking session was cancelled."
                        : "This session has already finished.";
        return buildSnapshot(session, message);
    }

    @Transactional
    public void heartbeat(UUID sessionId) {
        CookingSession session = loadSessionForUpdate(sessionId);
        if (session.getStatus() == SessionStatus.ACTIVE) {
            session.setLastHeartbeatAt(Instant.now());
            sessionRepository.save(session);
        }
    }

    @Transactional
    public SessionSnapshotDto cancelSession(UUID sessionId) {
        CookingSession session = loadSessionForUpdate(sessionId);
        if (session.getStatus() == SessionStatus.ACTIVE) {
            cancelSessionLocked(session);
        }
        return buildSnapshot(session, session.getStatus() == SessionStatus.CANCELLED
                ? "Cooking session cancelled. Its timers and resource reservations have been cleared."
                : "This session has already finished.");
    }

    /** Cancels an abandoned session only after rechecking its heartbeat under the session lock. */
    @Transactional
    public void cancelIfHeartbeatExpired(UUID sessionId, Instant cutoff) {
        CookingSession session = loadSessionForUpdate(sessionId);
        if (session.getStatus() == SessionStatus.ACTIVE
                && (session.getLastHeartbeatAt() == null || session.getLastHeartbeatAt().isBefore(cutoff))) {
            cancelSessionLocked(session);
        }
    }

    /** Resolves which step is currently occupying a given stove, if any. Lets the user say
     *  "stove 1 is free" instead of relying on the single implicit currentUserTask when multiple
     *  stoves might have simultaneous waiting timers. */
    public Optional<UUID> findStepIdForStove(UUID sessionId, int stoveIndex) {
        CookingSession session = loadSession(sessionId);
        return session.getStoves().stream()
                .filter(s -> s.getStoveIndex() == stoveIndex)
                .findFirst()
                .map(StoveResource::getOccupiedByStepId);
    }

    /** Resolves the currently-active step for a named dish (fuzzy, case-insensitive contains match),
     *  so the user can say "the paneer is done" instead of only ever addressing one implicit task. */
    public Optional<UUID> findActiveStepIdForDish(UUID sessionId, String dishNameQuery) {
        if (dishNameQuery == null || dishNameQuery.isBlank()) return Optional.empty();
        CookingSession session = loadSession(sessionId);
        String normalized = dishNameQuery.trim().toLowerCase();
        return session.getDishes().stream()
                .filter(d -> d.getDishName() != null && d.getDishName().toLowerCase().contains(normalized))
                .flatMap(d -> d.getSteps().stream())
                .filter(s -> s.getStatus() == StepStatus.IN_PROGRESS
                        || s.getStatus() == StepStatus.TIMER_RUNNING
                        || s.getStatus() == StepStatus.TIMER_COMPLETED_AWAITING_USER)
                .map(SessionDishStep::getId)
                .findFirst();
    }

    /** One fair dispatch pass across all active dishes.
     *
     *  <p>Pass 0: finish exhausted dishes and start PASSIVE steps immediately.<br>
     *  Pass 1: fill free stoves across dishes, preferring dishes that do not already hold a stove
     *  so multi-stove sessions advance recipes in parallel instead of draining Recipe 1 first.<br>
     *  Pass 2: when the user's hands are free, assign a ready USER_ACTION step (preferring dishes
     *  that are not already occupying a stove) so the cook stays productive while stoves run.</p>
     */
    private boolean dispatchOnce(CookingSession session, List<String> completedDishNames) {
        boolean changedAnything = false;

        logDishStepPriorityQueue(session);

        List<SessionDish> orderedDishes = session.getDishes().stream()
                .filter(d -> d.getStatus() != DishStatus.COMPLETED)
                .sorted(Comparator.comparingInt(SessionDish::getPriorityOrder))
                .toList();

        // Pass 0: mark exhausted dishes complete and auto-dispatch PASSIVE steps.
        for (SessionDish dish : orderedDishes) {
            if (dish.getCurrentStepIndex() >= dish.getSteps().size()) {
                log.debug("  DISH DONE   '{}' (all {} steps consumed)", dish.getDishName(), dish.getSteps().size());
                dish.setStatus(DishStatus.COMPLETED);
                recordDishCompleted(dish, completedDishNames);
                changedAnything = true;
                continue;
            }

            SessionDishStep step = dish.getSteps().get(dish.getCurrentStepIndex());
            if (step.getStatus() != StepStatus.PENDING) {
                continue;
            }

            if (step.getStepType() == StepType.PASSIVE) {
                if (dish.getStatus() == DishStatus.PENDING) {
                    dish.setStatus(DishStatus.IN_PROGRESS);
                }
                log.debug("  ASSIGN PASSIVE dish='{}' step#{} '{}' timer={}s (no resource needed)",
                        dish.getDishName(), step.getStepNumber(), step.getInstruction(), step.getTimerSeconds());
                beginStep(session, step, null);
                changedAnything = true;
                if (!step.isRequiresTimer()) {
                    completeStepInternal(session, dish, step, completedDishNames, false);
                }
            }
        }

        // Helper set: dishes currently holding at least one busy stove, so idle dishes get priority.
        Set<UUID> dishesHoldingStove = new java.util.HashSet<>();
        for (StoveResource stove : session.getStoves()) {
            if (stove.isBusy() && stove.getOccupiedByStepId() != null) {
                findStep(session, stove.getOccupiedByStepId())
                        .ifPresent(s -> dishesHoldingStove.add(findDishOwning(session, s).getId()));
            }
        }

        List<SessionDish> fairOrder = orderedDishes.stream()
                .filter(d -> d.getStatus() != DishStatus.COMPLETED
                        && d.getCurrentStepIndex() < d.getSteps().size())
                .sorted(Comparator
                        .comparing((SessionDish d) -> dishesHoldingStove.contains(d.getId()))
                        .thenComparingInt(SessionDish::getPriorityOrder))
                .toList();

        // Pass 1: fill free stoves (STOVE and STOVE_AND_USER).
        // Each dish stays pinned to the stove it already started on so the cook never has to
        // move a hot pan to another burner. A dish that has never used a stove yet picks an
        // unclaimed free stove; if its own pinned stove is busy, it waits for that stove.
        java.util.Map<UUID, Integer> preferredStoveByDish = new java.util.HashMap<>();
        java.util.Map<Integer, UUID> claimedByDish = new java.util.HashMap<>();
        for (SessionDish dish : orderedDishes) {
            Integer preferred = preferredStoveForDish(dish);
            if (preferred != null) {
                preferredStoveByDish.put(dish.getId(), preferred);
                claimedByDish.putIfAbsent(preferred, dish.getId());
            }
        }

        for (SessionDish dish : fairOrder) {
            SessionDishStep step = dish.getSteps().get(dish.getCurrentStepIndex());
            if (step.getStatus() != StepStatus.PENDING || !step.getStepType().requiresStove()) {
                continue;
            }

            boolean needsUser = step.getStepType().requiresUser();
            Integer preferredStove = preferredStoveByDish.get(dish.getId());
            Optional<StoveResource> freeStove;
            if (preferredStove != null) {
                // Dish is already cooking on a specific stove: reuse only that stove (or wait).
                freeStove = session.getStoves().stream()
                        .filter(stove -> stove.getStoveIndex() == preferredStove && !stove.isBusy())
                        .findFirst();
            } else {
                // First stove step for this dish: prefer a free stove not claimed by another dish.
                freeStove = session.getStoves().stream()
                        .filter(stove -> !stove.isBusy() && !claimedByDish.containsKey(stove.getStoveIndex()))
                        .min(Comparator.comparingInt(StoveResource::getStoveIndex))
                        .or(() -> session.getStoves().stream()
                                .filter(stove -> !stove.isBusy())
                                .min(Comparator.comparingInt(StoveResource::getStoveIndex)));
            }
            boolean stoveAvailable = freeStove.isPresent();
            boolean userAvailable = !needsUser || session.getUserOccupiedByStepId() == null;

            // Acquire both resources only after confirming both are available; never leave a
            // STOVE_AND_USER step holding just one resource while it waits for the other.
            if (stoveAvailable && userAvailable) {
                if (dish.getStatus() == DishStatus.PENDING) {
                    dish.setStatus(DishStatus.IN_PROGRESS);
                }
                StoveResource stove = freeStove.orElseThrow();
                stove.setBusy(true);
                stove.setOccupiedByStepId(step.getId());
                int stoveIndex = stove.getStoveIndex();
                preferredStoveByDish.putIfAbsent(dish.getId(), stoveIndex);
                claimedByDish.putIfAbsent(stoveIndex, dish.getId());
                if (needsUser) {
                    session.setUserOccupiedByStepId(step.getId());
                }
                log.debug("  ASSIGN dish='{}' priority={} step#{} type={} -> stove=#{} user={} timer={}s '{}'",
                        dish.getDishName(), dish.getPriorityOrder(), step.getStepNumber(), step.getStepType(),
                        stoveIndex, needsUser ? "held" : "-",
                        step.getTimerSeconds(), step.getInstruction());
                beginStep(session, step, stoveIndex);
                dishesHoldingStove.add(dish.getId());
                changedAnything = true;
            } else {
                log.debug("  WAIT dish='{}' priority={} step#{} type={} preferredStove={} stove={} user={}",
                        dish.getDishName(), dish.getPriorityOrder(), step.getStepNumber(), step.getStepType(),
                        preferredStove, stoveAvailable ? "free" : "busy", userAvailable ? "free" : "busy");
            }
        }

        // Pass 2: if the user's hands are free, assign a ready USER_ACTION step from any dish
        // (preferring dishes that are not currently occupying a stove). Stove announcements do not
        // block assigning hands-on work while a stove cooks in parallel.
        if (session.getUserOccupiedByStepId() == null) {
            List<SessionDish> userOrder = orderedDishes.stream()
                    .filter(d -> d.getStatus() != DishStatus.COMPLETED
                            && d.getCurrentStepIndex() < d.getSteps().size())
                    .sorted(Comparator
                            .comparing((SessionDish d) -> dishesHoldingStove.contains(d.getId()))
                            .thenComparingInt(SessionDish::getPriorityOrder))
                    .toList();
            for (SessionDish dish : userOrder) {
                SessionDishStep step = dish.getSteps().get(dish.getCurrentStepIndex());
                if (step.getStatus() != StepStatus.PENDING || step.getStepType() != StepType.USER_ACTION) {
                    continue;
                }
                if (dish.getStatus() == DishStatus.PENDING) {
                    dish.setStatus(DishStatus.IN_PROGRESS);
                }
                session.setUserOccupiedByStepId(step.getId());
                log.debug("  ASSIGN dish='{}' priority={} step#{} type=USER_ACTION -> stove=- user=held timer={}s '{}'",
                        dish.getDishName(), dish.getPriorityOrder(), step.getStepNumber(),
                        step.getTimerSeconds(), step.getInstruction());
                beginStep(session, step, null);
                changedAnything = true;
                break; // single user resource
            }
        }

        return changedAnything;
    }

    /**
     * Dumps the current "dish step priority queue" the dispatcher walks each pass: every
     * not-yet-completed dish in FCFS priorityOrder, with its pending steps in stepNumber order.
     * The step at {@code currentStepIndex} is the head that may be assigned this pass; the rest
     * are queued behind it. Debug-only so it can be silenced in normal runs.
     */
    private void logDishStepPriorityQueue(CookingSession session) {
        if (!log.isDebugEnabled()) {
            return;
        }
        log.debug("---------- DISH STEP PRIORITY QUEUE | session={} status={} stoves={} userBusyStep={} ----------",
                session.getId(), session.getStatus(), session.getNumberOfStoves(),
                session.getUserOccupiedByStepId());
        for (StoveResource stove : session.getStoves().stream()
                .sorted(Comparator.comparingInt(StoveResource::getStoveIndex)).toList()) {
            log.debug("   STOVE #{} busy={} occupiedByStep={}",
                    stove.getStoveIndex(), stove.isBusy(), stove.getOccupiedByStepId());
        }

        int slot = 1;
        List<SessionDish> orderedDishes = session.getDishes().stream()
                .filter(d -> d.getStatus() != DishStatus.COMPLETED)
                .sorted(Comparator.comparingInt(SessionDish::getPriorityOrder))
                .toList();
        if (orderedDishes.isEmpty()) {
            log.debug("   QUEUE: <empty - every dish is complete>");
        }
        for (SessionDish dish : orderedDishes) {
            log.debug("   DISH '{}' priority={} status={} currentStepIndex={}/{}",
                    dish.getDishName(), dish.getPriorityOrder(), dish.getStatus(),
                    dish.getCurrentStepIndex(), dish.getSteps().size());
            for (int i = dish.getCurrentStepIndex(); i < dish.getSteps().size(); i++) {
                SessionDishStep step = dish.getSteps().get(i);
                boolean head = i == dish.getCurrentStepIndex();
                log.debug("      QUEUE[{}] step#{} id={} type={} status={} assignable={} needsStove={} needsUser={} timer={}s {} '{}'",
                        slot++, step.getStepNumber(), step.getId(), step.getStepType(), step.getStatus(),
                        head && step.getStatus() == StepStatus.PENDING,
                        step.getStepType().requiresStove(), step.getStepType().requiresUser(),
                        step.getTimerSeconds(), head ? "[HEAD]" : "[behind head]",
                        step.getInstruction());
            }
        }
        log.debug("--------------------------------------------------------------------------------------");
    }

    private void beginStep(CookingSession session, SessionDishStep step, Integer stoveIndex) {
        log.debug("  BEGIN  step id={} step#{} stove={} timer={}s userReminder={}",
                step.getId(), step.getStepNumber(), stoveIndex, step.getTimerSeconds(),
                step.getStepType().requiresUser());
        enqueueAnnouncement(session, step.getId(), AnnouncementKind.ASSIGNED);
        step.setAssignedStoveIndex(stoveIndex);
        if (step.isRequiresTimer() && step.getTimerSeconds() != null && step.getTimerSeconds() > 0) {
            step.setStatus(StepStatus.TIMER_RUNNING);
            step.setTimerStartAt(Instant.now());
            step.setTimerEndAt(Instant.now().plusSeconds(step.getTimerSeconds()));
            timerService.startTimer(session.getId(), step.getId(), step.getTimerSeconds(),
                    () -> self.getObject().handleTimerElapsed(session.getId(), step.getId()));
        } else {
            step.setStatus(StepStatus.IN_PROGRESS);
        }
        if (step.getStepType().requiresUser()) {
            timerService.startUserReminder(session.getId(), step.getId(), USER_REMINDER_INTERVAL,
                    () -> self.getObject().handleUserReminder(session.getId(), step.getId()));
        }
    }

    /** Called from a background scheduler thread when a step's timer finishes.
     *  Clearly names the dish and step, asks if the user needs more time, and asks how many minutes. */
    @Transactional
    public void handleTimerElapsed(UUID sessionId, UUID stepId) {
        log.info("[TIMER] ELAPSED sessionId={} stepId={}", sessionId, stepId);
        CookingSession session = loadSessionForUpdate(sessionId);
        if (session.getStatus() != SessionStatus.ACTIVE) return;
        findStep(session, stepId).ifPresent(step -> {
            if (step.getStatus() == StepStatus.TIMER_RUNNING) {
                step.setStatus(StepStatus.TIMER_COMPLETED_AWAITING_USER);
                enqueueAnnouncement(session, step.getId(), AnnouncementKind.TIMER_DONE);
                sessionRepository.save(session);
                SessionDish dish = findDishOwning(session, step);
                String dishName = dish != null ? dish.getDishName() : "this dish";
                SessionSnapshotDto snapshot = buildSnapshot(session,
                        "Timer is done for " + dishName + ", step " + step.getStepNumber()
                                + " (" + step.getInstruction() + "). "
                                + "Do you need more time? If yes, tell me how many minutes to add, "
                                + "or say next to move on.");
                notificationService.pushSnapshot(sessionId, snapshot);
            }
        });
    }

    /** Repeats the exact active hands-on task; it never changes resource ownership. */
    @Transactional
    public void handleUserReminder(UUID sessionId, UUID stepId) {
        CookingSession session = loadSessionForUpdate(sessionId);
        if (session.getStatus() != SessionStatus.ACTIVE
                || !stepId.equals(session.getUserOccupiedByStepId())) return;
        findStep(session, stepId)
                .filter(step -> step.getStatus() != StepStatus.COMPLETED
                        && step.getStatus() != StepStatus.CANCELLED)
                .ifPresent(step -> {
                    SessionDish dish = findDishOwning(session, step);
                    SessionSnapshotDto snapshot = buildSnapshot(session, "Are you still working on step "
                            + step.getStepNumber() + " for " + dish.getDishName() + ": \""
                            + step.getInstruction() + "\"? Say \"I am free\" when your hands are free.");
                    notificationService.pushSnapshot(sessionId, snapshot);
                });
    }

    /**
     * User (via voice: "done" / "next") confirms a step is finished. Works for:
     *  - a USER_ACTION or STOVE step with no timer that the user manually finished, or
     *  - a step whose timer already elapsed (TIMER_COMPLETED_AWAITING_USER) and the user says "go to next step".
     */
    @Transactional
    public SessionSnapshotDto completeStep(UUID sessionId, UUID stepId) {
        CookingSession session = loadSessionForUpdate(sessionId);
        if (session.getStatus() != SessionStatus.ACTIVE) {
            return buildSnapshot(session, "This cooking session is no longer active.");
        }
        SessionDishStep step = findStep(session, stepId)
                .orElseThrow(() -> new ResourceNotFoundException("Step not found: " + stepId));

        // A timer is advisory: the user may finish early ("next") while it is still counting down,
        // and "next" after a finished timer is the normal path. Only genuinely inactive steps are
        // rejected here - rejecting TIMER_RUNNING used to throw and close the websocket.
        if (step.getStatus() != StepStatus.IN_PROGRESS
                && step.getStatus() != StepStatus.TIMER_RUNNING
                && step.getStatus() != StepStatus.TIMER_COMPLETED_AWAITING_USER) {
            throw new IllegalStateException("Step is not currently active (status=" + step.getStatus() + ")");
        }

        SessionDish dish = findDishOwning(session, step);
        List<String> completedDishNames = new ArrayList<>();
        completeStepInternal(session, dish, step, completedDishNames, true);
        popAnnouncement(session, step.getId());
        sessionRepository.save(session);

        return tickInternal(session, true, completedDishNames);
    }

    /**
     * Frees the named occupied stoves once each. Invalid or idle stoves are ignored without
     * affecting any other resource; a combined step keeps running if its user portion is held.
     */
    @Transactional
    public SessionSnapshotDto completeStoveSteps(UUID sessionId, List<Integer> stoveIndices) {
        CookingSession session = loadSessionForUpdate(sessionId);
        if (session.getStatus() != SessionStatus.ACTIVE) {
            return buildSnapshot(session, "This cooking session is no longer active.");
        }

        Set<Integer> uniqueIndices = stoveIndices == null
                ? Set.of()
                : new LinkedHashSet<>(stoveIndices.stream().filter(index -> index != null).toList());
        List<String> completedDishNames = new ArrayList<>();
        int released = 0;
        for (Integer index : uniqueIndices) {
            Optional<StoveResource> target = session.getStoves().stream()
                    .filter(stove -> stove.getStoveIndex() == index)
                    .findFirst();
            if (target.isEmpty()) continue;

            StoveResource stove = target.get();
            UUID stepId = stove.getOccupiedByStepId();
            if (!stove.isBusy() || stepId == null) continue;

            SessionDishStep step = findStep(session, stepId).orElse(null);
            if (step == null || !step.getStepType().requiresStove()
                    || !isActiveStatus(step.getStatus())) continue;

            stove.setBusy(false);
            stove.setOccupiedByStepId(null);
            released++;

            // Completing the stove task releases both the stove and any human lock held by that
            // same step so the dish never gets stuck in limbo with a free stove and a live step.
            completeStepInternal(session, findDishOwning(session, step), step, completedDishNames, true);
            popAnnouncement(session, stepId);
        }

        if (released == 0) {
            return buildSnapshot(session,
                    "I couldn't find an active cooking task on the stove number you named.");
        }
        Set<UUID> previousQueuedIds = announcements(session).stream()
                .map(Announcement::stepId)
                .collect(java.util.stream.Collectors.toSet());
        sessionRepository.save(session);
        SessionSnapshotDto snapshot = tickInternal(session, false, completedDishNames);
        // If an older user-task announcement stayed at the head of the queue while a new step
        // was just dispatched onto the freed stove, append the new step so Gemini 4 Live speaks it
        // instead of repeating the old task.
        if (snapshot.announcementStepId != null && previousQueuedIds.contains(snapshot.announcementStepId)) {
            List<String> newlyAssigned = new ArrayList<>();
            for (Announcement entry : announcements(session)) {
                if (entry.kind() == AnnouncementKind.ASSIGNED && !previousQueuedIds.contains(entry.stepId())) {
                    findStep(session, entry.stepId()).ifPresent(newStep -> {
                        String instruction = newStep.getInstruction() == null ? "" : newStep.getInstruction();
                        boolean alreadyMentionsStove = instruction.toLowerCase().contains("on stove");
                        String stovePrefix = (newStep.getAssignedStoveIndex() != null && !alreadyMentionsStove)
                                ? "On stove " + newStep.getAssignedStoveIndex() + ": "
                                : "";
                        newlyAssigned.add(stovePrefix + instruction);
                    });
                }
            }
            if (!newlyAssigned.isEmpty()) {
                snapshot.message = snapshot.message + " Next: " + String.join(" ", newlyAssigned);
            }
        }
        notificationService.pushSnapshot(session.getId(), snapshot);
        return snapshot;
    }

    /** Releases only the user resource. Stove ownership is independent and remains untouched. */
    @Transactional
    public SessionSnapshotDto releaseUser(UUID sessionId) {
        CookingSession session = loadSessionForUpdate(sessionId);
        if (session.getStatus() != SessionStatus.ACTIVE) {
            return buildSnapshot(session, "This cooking session is no longer active.");
        }

        UUID stepId = session.getUserOccupiedByStepId();
        List<String> completedDishNames = new ArrayList<>();
        // When the cook has an active hands-on step, acknowledge only THAT step's announcement
        // so a pending announcement for another stove is never accidentally dropped. When no
        // hands-on step is held, "I am free" acknowledges the head prompt so queued work can start.
        if (stepId != null) {
            popAnnouncement(session, stepId);
        } else {
            popAnnouncement(session, null);
        }
        if (stepId == null) {
            sessionRepository.save(session);
            return tickInternal(session, true, completedDishNames);
        }

        SessionDishStep step = findStep(session, stepId).orElse(null);
        session.setUserOccupiedByStepId(null);
        timerService.cancelUserReminder(sessionId, stepId);
        if (step == null || !isActiveStatus(step.getStatus())) {
            sessionRepository.save(session);
            return tickInternal(session, true, completedDishNames);
        }

        boolean stoveStillHeld = step.getStepType().requiresStove()
                && session.getStoves().stream().anyMatch(stove ->
                        stepId.equals(stove.getOccupiedByStepId()) && stove.isBusy());
        if (!stoveStillHeld) {
            completeStepInternal(session, findDishOwning(session, step), step, completedDishNames, true);
        }
        sessionRepository.save(session);
        return tickInternal(session, true, completedDishNames);
    }

    /**
     * Lets the user opt into a timer on a step that's already IN_PROGRESS but wasn't pre-assigned one by the
     * recipe (e.g. "should I keep a timer for chopping?" -> "yes, 3 minutes"). Reuses the same
     * TIMER_COMPLETED_AWAITING_USER -> next/wait flow as recipe-driven timers.
     */
    @Transactional
    public SessionSnapshotDto startOptionalTimer(UUID sessionId, UUID stepId, int seconds) {
        if (seconds < 1) {
            throw new IllegalArgumentException("seconds must be at least 1");
        }
        CookingSession session = loadSessionForUpdate(sessionId);
        if (session.getStatus() != SessionStatus.ACTIVE) {
            return buildSnapshot(session, "This cooking session is no longer active.");
        }
        SessionDishStep step = findStep(session, stepId)
                .orElseThrow(() -> new ResourceNotFoundException("Step not found: " + stepId));
        if (step.getStatus() == StepStatus.TIMER_COMPLETED_AWAITING_USER) {
            // "Yes" after "timer's up - next or wait?" means advance, not start another timer.
            return completeStep(sessionId, stepId);
        }
        if (step.getStatus() != StepStatus.IN_PROGRESS && step.getStatus() != StepStatus.TIMER_RUNNING) {
            throw new IllegalStateException("Can only start a timer on an active step (status=" + step.getStatus() + ")");
        }
        if (step.getStatus() == StepStatus.TIMER_RUNNING) {
            timerService.cancelTimer(step.getId());
        }

        step.setRequiresTimer(true);
        step.setTimerSeconds(seconds);
        step.setStatus(StepStatus.TIMER_RUNNING);
        step.setTimerStartAt(Instant.now());
        step.setTimerEndAt(Instant.now().plusSeconds(seconds));
        popAnnouncement(session, stepId);
        sessionRepository.save(session);

        log.info("[TIMER] STARTED sessionId={} stepId={} seconds={}", sessionId, stepId, seconds);
        timerService.startTimer(sessionId, step.getId(), seconds,
                () -> self.getObject().handleTimerElapsed(sessionId, step.getId()));

        SessionSnapshotDto snapshot = buildSnapshot(session, "Timer started for " + seconds + " seconds.");
        notificationService.pushSnapshot(sessionId, snapshot);
        return snapshot;
    }

    /**
     * "Extend the timer by 5 minutes" - works both while a timer is running and after it has
     * elapsed (the cook decides to give it more time instead of advancing).
     */
    @Transactional
    public SessionSnapshotDto extendTimer(UUID sessionId, UUID stepId, int seconds) {
        CookingSession session = loadSessionForUpdate(sessionId);
        if (session.getStatus() != SessionStatus.ACTIVE) {
            return buildSnapshot(session, "This cooking session is no longer active.");
        }
        SessionDishStep step = findStep(session, stepId)
                .orElseThrow(() -> new ResourceNotFoundException("Step not found: " + stepId));
        if (step.getStatus() != StepStatus.TIMER_RUNNING
                && step.getStatus() != StepStatus.TIMER_COMPLETED_AWAITING_USER) {
            throw new IllegalStateException("Step has no running or completed timer to extend (status="
                    + step.getStatus() + ")");
        }

        int add = seconds > 0 ? seconds : 300;
        Instant now = Instant.now();
        Instant base = step.getTimerEndAt() != null && step.getTimerEndAt().isAfter(now)
                ? step.getTimerEndAt()
                : now;
        step.setStatus(StepStatus.TIMER_RUNNING);
        step.setTimerSeconds((step.getTimerSeconds() == null ? 0 : step.getTimerSeconds()) + add);
        step.setTimerEndAt(base.plusSeconds(add));
        if (step.getTimerStartAt() == null) step.setTimerStartAt(now);
        popAnnouncement(session, stepId);
        sessionRepository.save(session);

        long remaining = Math.max(1, Duration.between(now, step.getTimerEndAt()).getSeconds());
        timerService.startTimer(sessionId, stepId, (int) remaining,
                () -> self.getObject().handleTimerElapsed(sessionId, stepId));

        SessionSnapshotDto snapshot = buildSnapshot(session,
                "Okay, I've extended the timer by " + add + " seconds.");
        notificationService.pushSnapshot(sessionId, snapshot);
        return snapshot;
    }

    /** User says "wait" after a timer completes: keep the resource held, don't advance, just re-confirm state. */
    @Transactional
    public SessionSnapshotDto waitOnStep(UUID sessionId, UUID stepId) {
        CookingSession session = loadSessionForUpdate(sessionId);
        if (session.getStatus() != SessionStatus.ACTIVE) {
            return buildSnapshot(session, "This cooking session is no longer active.");
        }
        SessionDishStep step = findStep(session, stepId)
                .orElseThrow(() -> new ResourceNotFoundException("Step not found: " + stepId));
        if (step.getStatus() != StepStatus.TIMER_COMPLETED_AWAITING_USER) {
            throw new IllegalStateException("Step has no completed timer awaiting a decision (status=" + step.getStatus() + ")");
        }
        popAnnouncement(session, step.getId());
        sessionRepository.save(session);
        SessionSnapshotDto snapshot = buildSnapshot(session, "Okay, take your time. Just say \"next\" when you're ready to move on.");
        notificationService.pushSnapshot(sessionId, snapshot);
        return snapshot;
    }

    private void completeStepInternal(CookingSession session, SessionDish dish, SessionDishStep step,
                                      List<String> completedDishNames, boolean userInitiated) {
        step.setStatus(StepStatus.COMPLETED);
        step.setTimerEndAt(null);
        timerService.cancelTimer(step.getId());
        timerService.cancelUserReminder(session.getId(), step.getId());

        if (step.getAssignedStoveIndex() != null) {
            session.getStoves().stream()
                    .filter(s -> s.getStoveIndex() == step.getAssignedStoveIndex())
                    .findFirst()
                    .filter(stove -> step.getId().equals(stove.getOccupiedByStepId()))
                    .ifPresent(stove -> {
                        stove.setBusy(false);
                        stove.setOccupiedByStepId(null);
                    });
        }
        if (step.getId().equals(session.getUserOccupiedByStepId())) {
            session.setUserOccupiedByStepId(null);
        }

        dish.setCurrentStepIndex(dish.getCurrentStepIndex() + 1);
        if (dish.getCurrentStepIndex() >= dish.getSteps().size()) {
            dish.setStatus(DishStatus.COMPLETED);
            recordDishCompleted(dish, completedDishNames);
            // The dish-completion announcement already covers this step; don't queue a stale
            // "step started" or a redundant "step done" on top of it.
            removeAnnouncement(session, step.getId());
        } else if (!userInitiated) {
            // A background PASSIVE step finishes with no user action; announce it so it is not
            // silently skipped. User-confirmed steps are already known to the cook.
            enqueueAnnouncement(session, step.getId(), AnnouncementKind.COMPLETED);
        } else {
            removeAnnouncement(session, step.getId());
        }
    }

    /** Remembers a dish finishing inside this tick so the spoken message can announce it. */
    private void recordDishCompleted(SessionDish dish, List<String> completedDishNames) {
        String name = dish.getDishName();
        if (name == null || name.isBlank()) return;
        if (!completedDishNames.contains(name)) {
            completedDishNames.add(name);
        }
    }

    private CookingSession loadSession(UUID sessionId) {
        return sessionRepository.findById(sessionId)
                .orElseThrow(() -> new ResourceNotFoundException("Cooking session not found: " + sessionId));
    }

    private CookingSession loadSessionForUpdate(UUID sessionId) {
        return sessionRepository.findByIdForUpdate(sessionId)
                .orElseThrow(() -> new ResourceNotFoundException("Cooking session not found: " + sessionId));
    }

    private Optional<SessionDishStep> findStep(CookingSession session, UUID stepId) {
        return session.getDishes().stream()
                .flatMap(d -> d.getSteps().stream())
                .filter(s -> s.getId().equals(stepId))
                .findFirst();
    }

    private SessionDish findDishOwning(CookingSession session, SessionDishStep step) {
        return session.getDishes().stream()
                .filter(d -> d.getSteps().contains(step))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("Step is not attached to any dish in this session"));
    }

    private List<Announcement> announcements(CookingSession session) {
        List<Announcement> out = new ArrayList<>();
        String raw = session.getAnnouncementQueue();
        if (raw == null || raw.isBlank()) return out;
        for (String entry : raw.split(";")) {
            if (entry.isBlank()) continue;
            String[] parts = entry.split(":", 2);
            if (parts.length != 2) continue;
            try {
                out.add(new Announcement(UUID.fromString(parts[0]), AnnouncementKind.valueOf(parts[1])));
            } catch (IllegalArgumentException ignored) {
                // Drop malformed entries rather than breaking the whole tick.
            }
        }
        return out;
    }

    private void saveAnnouncements(CookingSession session, List<Announcement> queue) {
        StringBuilder sb = new StringBuilder();
        for (Announcement a : queue) {
            if (sb.length() > 0) sb.append(';');
            sb.append(a.stepId()).append(':').append(a.kind().name());
        }
        session.setAnnouncementQueue(sb.toString());
    }

    private void enqueueAnnouncement(CookingSession session, UUID stepId, AnnouncementKind kind) {
        if (stepId == null) return;
        List<Announcement> queue = announcements(session);
        for (int i = 0; i < queue.size(); i++) {
            Announcement existing = queue.get(i);
            if (existing.stepId().equals(stepId)) {
                if (kind.ordinal() > existing.kind().ordinal()) {
                    queue.set(i, new Announcement(stepId, kind));
                }
                saveAnnouncements(session, queue);
                return;
            }
        }
        queue.add(new Announcement(stepId, kind));
        saveAnnouncements(session, queue);
    }

    private void removeAnnouncement(CookingSession session, UUID stepId) {
        List<Announcement> queue = announcements(session);
        if (queue.removeIf(a -> a.stepId().equals(stepId))) {
            saveAnnouncements(session, queue);
        }
    }

    private Optional<Announcement> peekAnnouncement(CookingSession session) {
        List<Announcement> queue = announcements(session);
        return queue.isEmpty() ? Optional.empty() : Optional.of(queue.get(0));
    }

    /** Removes the given step's announcement (or the head when stepId is null). */
    private void popAnnouncement(CookingSession session, UUID stepId) {
        List<Announcement> queue = announcements(session);
        if (queue.isEmpty()) return;
        boolean removed = stepId == null
                ? queue.remove(0) != null
                : queue.removeIf(a -> a.stepId().equals(stepId));
        if (removed) saveAnnouncements(session, queue);
    }

    private void clearAnnouncements(CookingSession session) {
        session.setAnnouncementQueue("");
    }

    /**
     * Frontend/voice acknowledgement that the currently spoken announcement was handled. Kept
     * separate from the step action so e.g. "timer yes" can acknowledge the prompt before the
     * scheduler starts/continues the step.
     */
    @Transactional
    public void acknowledgeAnnouncement(UUID sessionId, UUID stepId) {
        CookingSession session = loadSessionForUpdate(sessionId);
        popAnnouncement(session, stepId);
        sessionRepository.save(session);
    }

    private String computeMessage(CookingSession session, Collection<String> completedDishNames) {
        String completion = completionAnnouncement(completedDishNames);

        // Speak exactly one queued event at a time. The head is acknowledged by the user's next
        // action (next / free / timer yes / timer no / wait), so two stoves never talk over each
        // other and a hands-on task is never announced while another task is still pending.
        Optional<Announcement> head = peekAnnouncement(session);
        while (head.isPresent()) {
            UUID stepId = head.get().stepId();
            Optional<SessionDishStep> maybeStep = findStep(session, stepId);
            if (maybeStep.isEmpty()) {
                popAnnouncement(session, stepId);
                head = peekAnnouncement(session);
                continue;
            }
            SessionDishStep step = maybeStep.get();
            String message = switch (head.get().kind()) {
                case ASSIGNED -> step.getInstruction();
                case TIMER_DONE -> "Timer's up for \"" + step.getInstruction()
                        + "\". Should I move to the next step, or do you want to wait a bit?";
                case COMPLETED -> "Step " + step.getStepNumber() + " is done: \""
                        + step.getInstruction() + "\".";
            };
            return prefix(completion, message);
        }

        Optional<SessionDishStep> activeUserStep = Optional.ofNullable(session.getUserOccupiedByStepId())
                .flatMap(stepId -> findStep(session, stepId));
        if (activeUserStep.isPresent()) return prefix(completion, activeUserStep.get().getInstruction());
        return session.getDishes().stream()
                .flatMap(d -> d.getSteps().stream())
                .filter(s -> s.getStatus() == StepStatus.TIMER_COMPLETED_AWAITING_USER)
                .findFirst()
                .map(s -> prefix(completion, s.getInstruction()))
                .orElseGet(() -> {
                    boolean anyoneCooking = session.getDishes().stream()
                            .flatMap(d -> d.getSteps().stream())
                            .anyMatch(s -> s.getStatus() == StepStatus.TIMER_RUNNING);
                    boolean allDone = session.getDishes().stream().allMatch(d -> d.getStatus() == DishStatus.COMPLETED);
                    if (allDone && !session.getDishes().isEmpty()) {
                        return prefix(completion, "All dishes are done. Happy meal!");
                    }
                    List<BlockedTaskDto> blocked = computeBlockedTasks(session);
                    String base = anyoneCooking
                            ? "Everything's cooking - I'll let you know when something needs you."
                            : "Waiting for the next available stove or task.";
                    if (!blocked.isEmpty()) {
                        BlockedTaskDto first = blocked.get(0);
                        return prefix(completion,
                                base + " " + first.dishName + " step " + first.stepNumber
                                        + " is waiting: " + first.reason + " " + first.unlockCommand);
                    }
                    return prefix(completion, base);
                });
    }

    /** "Dal Tadka is done!" / "Dal Tadka and Paneer are done!" - empty when nothing finished. */
    private String completionAnnouncement(Collection<String> completedDishNames) {
        if (completedDishNames == null || completedDishNames.isEmpty()) return "";
        List<String> names = completedDishNames.stream().distinct().toList();
        String joined;
        if (names.size() == 1) {
            joined = "\"" + names.get(0) + "\" is done!";
        } else {
            joined = String.join(", ", names.subList(0, names.size() - 1))
                    + " and \"" + names.get(names.size() - 1) + "\" are done!";
        }
        return joined;
    }

    private String prefix(String prefix, String message) {
        return prefix == null || prefix.isEmpty() ? message : prefix + " " + message;
    }

    public SessionSnapshotDto buildSnapshot(CookingSession session, String message) {
        SessionSnapshotDto dto = new SessionSnapshotDto();
        dto.sessionId = session.getId();
        dto.sessionStatus = session.getStatus().name();
        dto.message = message;
        peekAnnouncement(session).ifPresent(head -> {
            dto.announcementStepId = head.stepId();
            dto.announcementKind = head.kind().name();
        });

        for (StoveResource stove : session.getStoves().stream()
                .sorted(Comparator.comparingInt(StoveResource::getStoveIndex)).toList()) {
            StoveStatusDto s = new StoveStatusDto();
            s.stoveIndex = stove.getStoveIndex();
            s.busy = stove.isBusy();
            s.occupiedByStepId = stove.getOccupiedByStepId();
            if (stove.getOccupiedByStepId() != null) {
                findStep(session, stove.getOccupiedByStepId()).ifPresent(step -> {
                    s.occupiedByInstruction = step.getInstruction();
                    if (step.getTimerEndAt() != null) {
                        long remaining = step.getTimerEndAt().getEpochSecond() - Instant.now().getEpochSecond();
                        s.secondsRemaining = Math.max(remaining, 0);
                        s.timerEndAt = step.getTimerEndAt().toEpochMilli();
                    }
                });
                s.occupiedByDishName = findDishOwning(session, findStep(session, stove.getOccupiedByStepId()).orElseThrow()).getDishName();
            }
            dto.stoves.add(s);
        }

        Optional<Map1> currentUserPair = Optional.ofNullable(session.getUserOccupiedByStepId())
                .flatMap(stepId -> findStep(session, stepId)
                        .map(step -> new Map1(findDishOwning(session, step), step)));
        currentUserPair
                .or(() -> session.getDishes().stream()
                        .flatMap(d -> d.getSteps().stream().map(s -> Map1.of(d, s)))
                        .filter(pair -> pair.step().getStatus() == StepStatus.TIMER_COMPLETED_AWAITING_USER)
                        .findFirst())
                .ifPresent(pair -> {
                    UserTaskDto t = new UserTaskDto();
                    t.sessionDishId = pair.dish().getId();
                    t.stepId = pair.step().getId();
                    t.dishName = pair.dish().getDishName();
                    t.instruction = pair.step().getInstruction();
                    t.stepType = pair.step().getStepType().name();
                    t.status = pair.step().getStatus().name();
                    t.requiresTimer = pair.step().isRequiresTimer();
                    t.timerSeconds = pair.step().getTimerSeconds();
                    dto.currentUserTask = t;
                });

        for (SessionDish dish : session.getDishes()) {
            DishSnapshotDto d = new DishSnapshotDto();
            d.sessionDishId = dish.getId();
            d.dishName = dish.getDishName();
            d.status = dish.getStatus().name();
            d.totalSteps = dish.getSteps().size();
            d.currentStepIndex = dish.getCurrentStepIndex();
            d.completedSteps = (int) dish.getSteps().stream().filter(s -> s.getStatus() == StepStatus.COMPLETED).count();
            for (SessionDishStep step : dish.getSteps()) {
                StepSnapshotDto sd = new StepSnapshotDto();
                sd.stepId = step.getId();
                sd.stepNumber = step.getStepNumber();
                sd.instruction = step.getInstruction();
                sd.status = step.getStatus().name();
                sd.stepType = step.getStepType().name();
                sd.assignedStoveIndex = step.getAssignedStoveIndex();
                sd.requiresTimer = step.isRequiresTimer();
                sd.timerSeconds = step.getTimerSeconds();
                if (step.getTimerEndAt() != null) {
                    sd.timerEndAt = step.getTimerEndAt().toEpochMilli();
                    if (step.getStatus() == StepStatus.TIMER_RUNNING) {
                        long remaining = step.getTimerEndAt().getEpochSecond() - Instant.now().getEpochSecond();
                        sd.secondsRemaining = Math.max(remaining, 0);
                    }
                }
                d.steps.add(sd);
            }
            dto.dishes.add(d);
        }

        dto.blockedTasks = computeBlockedTasks(session);
        return dto;
    }

    /** Explains every dish's waiting head step: what resource holds it and what phrase unlocks it. */
    private List<BlockedTaskDto> computeBlockedTasks(CookingSession session) {
        List<BlockedTaskDto> blocked = new ArrayList<>();
        if (session.getStatus() != SessionStatus.ACTIVE) return blocked;

        UUID userStepId = session.getUserOccupiedByStepId();
        List<StoveResource> orderedStoves = session.getStoves().stream()
                .sorted(Comparator.comparingInt(StoveResource::getStoveIndex))
                .toList();
        boolean anyFreeStove = orderedStoves.stream().anyMatch(stove -> !stove.isBusy());

        for (SessionDish dish : session.getDishes().stream()
                .filter(d -> d.getStatus() != DishStatus.COMPLETED)
                .sorted(Comparator.comparingInt(SessionDish::getPriorityOrder))
                .toList()) {
            if (dish.getCurrentStepIndex() < 0 || dish.getCurrentStepIndex() >= dish.getSteps().size()) {
                continue;
            }
            SessionDishStep step = dish.getSteps().get(dish.getCurrentStepIndex());
            if (step.getStatus() != StepStatus.PENDING) continue;
            if (step.getStepType() == StepType.PASSIVE) continue;

            boolean needsStove = step.getStepType().requiresStove();
            boolean needsUser = step.getStepType().requiresUser();
            Integer preferredStove = preferredStoveForDish(dish);
            boolean stoveBlocked;
            int waitStoveIndex;
            if (needsStove && preferredStove != null) {
                waitStoveIndex = preferredStove;
                stoveBlocked = orderedStoves.stream()
                        .anyMatch(stove -> stove.getStoveIndex() == preferredStove && stove.isBusy());
            } else {
                waitStoveIndex = orderedStoves.isEmpty() ? 1 : orderedStoves.get(0).getStoveIndex();
                stoveBlocked = needsStove && !anyFreeStove;
            }
            boolean userBlocked = needsUser && userStepId != null;

            if (!stoveBlocked && !userBlocked) continue;

            BlockedTaskDto dto = new BlockedTaskDto();
            dto.dishName = dish.getDishName();
            dto.stepNumber = step.getStepNumber();
            dto.stepInstruction = step.getInstruction();

            if (stoveBlocked && userBlocked) {
                dto.lockedBy = "STOVE_AND_USER";
                String stoveLabel = describeStove(session, orderedStoves, waitStoveIndex);
                String userLabel = describeStep(session, userStepId);
                dto.reason = stoveLabel + " and your hands are busy with " + userLabel + ".";
                dto.quickCommand = "I am free and stove " + waitStoveIndex + " is done";
                dto.unlockCommand = "Say \"" + dto.quickCommand + "\" to unlock.";
            } else if (stoveBlocked) {
                dto.lockedBy = "STOVE";
                dto.reason = describeStove(session, orderedStoves, waitStoveIndex) + ".";
                dto.quickCommand = "stove " + waitStoveIndex + " is done";
                dto.unlockCommand = "Say \"" + dto.quickCommand + "\" when finished.";
            } else {
                dto.lockedBy = "USER";
                dto.reason = "Your hands are busy with " + describeStep(session, userStepId) + ".";
                dto.quickCommand = "I am free";
                dto.unlockCommand = "Say \"I am free\" when ready.";
            }
            blocked.add(dto);
        }
        return blocked;
    }

    /** Returns the most recent stove index this dish has already been placed on, if any. */
    private Integer preferredStoveForDish(SessionDish dish) {
        if (dish == null || dish.getSteps() == null) return null;
        Integer preferred = null;
        for (SessionDishStep s : dish.getSteps()) {
            if (s.getAssignedStoveIndex() != null) {
                preferred = s.getAssignedStoveIndex();
            }
        }
        return preferred;
    }

    private String describeStove(CookingSession session, List<StoveResource> orderedStoves, int stoveIndex) {
        return orderedStoves.stream()
                .filter(stove -> stove.getStoveIndex() == stoveIndex && stove.isBusy())
                .findFirst()
                .map(stove -> "Stove " + stove.getStoveIndex() + " is busy with "
                        + describeStep(session, stove.getOccupiedByStepId()))
                .orElseGet(() -> describeFirstBusyStove(session, orderedStoves));
    }

    private String describeFirstBusyStove(CookingSession session, List<StoveResource> orderedStoves) {
        return orderedStoves.stream()
                .filter(StoveResource::isBusy)
                .findFirst()
                .map(stove -> "Stove " + stove.getStoveIndex() + " is busy with "
                        + describeStep(session, stove.getOccupiedByStepId()))
                .orElse("All stoves are busy");
    }

    private String describeStep(CookingSession session, UUID stepId) {
        if (stepId == null) return "another task";
        return findStep(session, stepId)
                .map(s -> {
                    SessionDish owner = findDishOwning(session, s);
                    String dishName = owner != null && owner.getDishName() != null ? owner.getDishName() : "a dish";
                    return dishName + " (step " + s.getStepNumber() + ": " + cleanForHelp(s.getInstruction(), 60) + ")";
                })
                .orElse("another task");
    }

    /**
     * Very compact live state for the helper overlay (kept under ~700 chars so it can be sent
     * with every helper question without bloating the prompt/token bill). Never throws - help
     * must keep working even if the session was deleted.
     */
    public String helpContext(UUID sessionId) {
        if (sessionId == null) return "";
        try {
            CookingSession session = loadSession(sessionId);
            StringBuilder sb = new StringBuilder();
            sb.append("Session ").append(session.getStatus().name()).append(". ");

            long busyStoves = session.getStoves().stream().filter(StoveResource::isBusy).count();
            sb.append(busyStoves).append(" of ").append(session.getStoves().size())
                    .append(" stoves busy. ");

            List<String> dishes = new ArrayList<>();
            for (SessionDish dish : session.getDishes()) {
                if (dishes.size() >= 4) break;
                String step = null;
                if (dish.getCurrentStepIndex() >= 0
                        && dish.getCurrentStepIndex() < dish.getSteps().size()) {
                    SessionDishStep current = dish.getSteps().get(dish.getCurrentStepIndex());
                    if (current.getStatus() != StepStatus.COMPLETED
                            && current.getStatus() != StepStatus.CANCELLED) {
                        step = current.getInstruction();
                    }
                }
                dishes.add(dish.getDishName() + " (" + dish.getStatus().name()
                        + (step == null ? "" : ": " + cleanForHelp(step, 70)) + ")");
            }
            if (!dishes.isEmpty()) {
                sb.append("Dishes: ").append(String.join("; ", dishes)).append(". ");
            }

            UUID userStepId = session.getUserOccupiedByStepId();
            if (userStepId != null) {
                findStep(session, userStepId).ifPresent(step ->
                        sb.append("Cook is currently on: ").append(cleanForHelp(step.getInstruction(), 80))
                                .append(" (").append(step.getStatus().name()).append("). "));
            } else {
                sb.append("Cook has no hands-on task right now. ");
            }
            List<BlockedTaskDto> blocked = computeBlockedTasks(session);
            if (!blocked.isEmpty()) {
                BlockedTaskDto first = blocked.get(0);
                sb.append("Blocked: ").append(first.dishName).append(" S").append(first.stepNumber)
                        .append(" (").append(cleanForHelp(first.reason, 80)).append(" ").append(first.unlockCommand).append(")");
            }

            String out = sb.toString().trim();
            return out.length() > 700 ? out.substring(0, 700) : out;
        } catch (Exception ignored) {
            return "";
        }
    }

    private String cleanForHelp(String text, int max) {
        if (text == null) return "";
        String cleaned = text.replaceAll("\\s+", " ").trim();
        return cleaned.length() > max ? cleaned.substring(0, max) + "..." : cleaned;
    }

    public StoveStatusDto getStoveStatus(UUID sessionId, int stoveIndex) {
        if (sessionId == null) {
            throw new IllegalArgumentException("Session ID cannot be null");
        }

        if (stoveIndex < 1) {
            throw new IllegalArgumentException("Invalid stove index");
        }

        // 2. Fetch session from DB
        CookingSession session = sessionRepository.findById(sessionId)
                .orElseThrow(() -> new RuntimeException("Session not found"));

        // 3. Get stove from session
        List<StoveResource> stoves = session.getStoves();

        if (stoves == null || stoves.stream().noneMatch(stove -> stove.getStoveIndex() == stoveIndex)) {
            throw new RuntimeException("Stove not found for given index");
        }

        StoveResource stove = stoves.stream()
                .filter(resource -> resource.getStoveIndex() == stoveIndex)
                .findFirst()
                .orElseThrow();

        // 4. Map to DTO
        StoveStatusDto dto = new StoveStatusDto();
        dto.setStoveIndex(stoveIndex);
        dto.setBusy(stove.isBusy());
        return dto;
    }

    private void cancelSessionLocked(CookingSession session) {
        timerService.cancelTimersForSession(session.getId());
        session.setStatus(SessionStatus.CANCELLED);
        session.setUserOccupiedByStepId(null);
        clearAnnouncements(session);
        for (StoveResource stove : session.getStoves()) {
            stove.setBusy(false);
            stove.setOccupiedByStepId(null);
        }
        for (SessionDish dish : session.getDishes()) {
            if (dish.getStatus() != DishStatus.COMPLETED) {
                dish.setStatus(DishStatus.CANCELLED);
            }
            for (SessionDishStep step : dish.getSteps()) {
                if (step.getStatus() != StepStatus.COMPLETED) {
                    step.setStatus(StepStatus.CANCELLED);
                }
            }
        }
        sessionRepository.save(session);
        SessionSnapshotDto snapshot = buildSnapshot(session, "Cooking session cancelled. Timers and resources were cleared.");
        notificationService.pushSnapshot(session.getId(), snapshot);
    }

    private boolean isActiveStatus(StepStatus status) {
        return status == StepStatus.IN_PROGRESS
                || status == StepStatus.TIMER_RUNNING
                || status == StepStatus.TIMER_COMPLETED_AWAITING_USER;
    }

    /** Tiny local pair record, kept private to avoid polluting the dto package with a throwaway type. */
    private record Map1(SessionDish dish, SessionDishStep step) {
        static Map1 of(SessionDish d, SessionDishStep s) { return new Map1(d, s); }
    }
}

package com.example.voice_assistant.service;

import com.example.voice_assistant.entity.CookingSession;
import com.example.voice_assistant.entity.SessionDish;
import com.example.voice_assistant.entity.SessionDishStep;
import com.example.voice_assistant.entity.StoveResource;
import com.example.voice_assistant.entity.enums.DishStatus;
import com.example.voice_assistant.entity.enums.SessionStatus;
import com.example.voice_assistant.entity.enums.StepStatus;
import com.example.voice_assistant.entity.enums.StepType;
import com.example.voice_assistant.repository.CookingSessionRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SchedulerServiceTest {

    private final CookingSessionRepository sessionRepository = mock(CookingSessionRepository.class);
    private final TimerService timerService = mock(TimerService.class);
    private final NotificationService notificationService = mock(NotificationService.class);
    private final CookingSessionService cookingSessionService = mock(CookingSessionService.class);
    private final ObjectProvider<SchedulerService> selfProvider = mock(ObjectProvider.class);

    @Test
    void stoveOnlyAndUserOnlyTasksCanRunAtTheSameTimeImmediately() {
        CookingSession session = sessionWithStoves(1);
        SessionDish stoveDish = addDish(session, "Rice", 0, StepType.STOVE);
        SessionDish userDish = addDish(session, "Salad", 1, StepType.USER_ACTION);

        SchedulerService scheduler = schedulerFor(session);
        scheduler.tick(session.getId());

        // Stove 1 runs Rice and the cook's free hands are immediately assigned Salad in parallel.
        assertTrue(session.getStoves().get(0).isBusy());
        assertEquals(stoveDish.getSteps().get(0).getId(),
                session.getStoves().get(0).getOccupiedByStepId());
        assertEquals(StepStatus.IN_PROGRESS, stoveDish.getSteps().get(0).getStatus());
        assertEquals(userDish.getSteps().get(0).getId(), session.getUserOccupiedByStepId());
        assertEquals(StepStatus.IN_PROGRESS, userDish.getSteps().get(0).getStatus());
    }

    @Test
    void combinedTaskWaitsWithoutPartialReservationThenAcquiresBothTogether() {
        CookingSession session = sessionWithStoves(1);
        SessionDish userDish = addDish(session, "Salad", 0, StepType.USER_ACTION);

        SchedulerService scheduler = schedulerFor(session);
        scheduler.tick(session.getId());
        assertEquals(userDish.getSteps().get(0).getId(), session.getUserOccupiedByStepId());

        // Add a STOVE_AND_USER dish while the user's hands are already held by Salad.
        SessionDish combinedDish = addDish(session, "Curry", 1, StepType.STOVE_AND_USER);
        scheduler.tick(session.getId());

        SessionDishStep combined = combinedDish.getSteps().get(0);
        assertEquals(StepStatus.PENDING, combined.getStatus());
        assertFalse(session.getStoves().get(0).isBusy());
        assertEquals(userDish.getSteps().get(0).getId(), session.getUserOccupiedByStepId());

        scheduler.releaseUser(session.getId());

        assertEquals(StepStatus.COMPLETED, userDish.getSteps().get(0).getStatus());
        assertEquals(StepStatus.IN_PROGRESS, combined.getStatus());
        assertTrue(session.getStoves().get(0).isBusy());
        assertEquals(combined.getId(), session.getStoves().get(0).getOccupiedByStepId());
        assertEquals(combined.getId(), session.getUserOccupiedByStepId());
    }

    @Test
    void freeingUserDuringCombinedStepDoesNotReleaseStoveOrAnotherDishUserTask() {
        CookingSession session = sessionWithStoves(1);
        SessionDish combinedDish = addDish(session, "Curry", 0, StepType.STOVE_AND_USER);
        SessionDish userDish = addDish(session, "Salad", 1, StepType.USER_ACTION);
        SessionDishStep combined = combinedDish.getSteps().get(0);
        SessionDishStep userTask = userDish.getSteps().get(0);

        SchedulerService scheduler = schedulerFor(session);
        scheduler.tick(session.getId());
        scheduler.releaseUser(session.getId());

        assertTrue(session.getStoves().get(0).isBusy());
        assertEquals(combined.getId(), session.getStoves().get(0).getOccupiedByStepId());
        assertEquals(userTask.getId(), session.getUserOccupiedByStepId());
        assertEquals(StepStatus.IN_PROGRESS, combined.getStatus());
        assertEquals(StepStatus.IN_PROGRESS, userTask.getStatus());

        scheduler.completeStoveSteps(session.getId(), java.util.List.of(1, 1));

        assertFalse(session.getStoves().get(0).isBusy());
        assertEquals(StepStatus.COMPLETED, combined.getStatus());
        assertEquals(userTask.getId(), session.getUserOccupiedByStepId());
        assertEquals(StepStatus.IN_PROGRESS, userTask.getStatus());
    }

    @Test
    void duplicateAndInvalidStoveIndicesCompleteEachOccupiedStoveOnlyOnce() {
        CookingSession session = sessionWithStoves(2);
        SessionDish first = addDish(session, "Rice", 0, StepType.STOVE);
        SessionDish second = addDish(session, "Curry", 1, StepType.STOVE);
        SchedulerService scheduler = schedulerFor(session);
        scheduler.tick(session.getId());

        scheduler.completeStoveSteps(session.getId(), java.util.List.of(1, 1, 2, 99));

        assertEquals(StepStatus.COMPLETED, first.getSteps().get(0).getStatus());
        assertEquals(StepStatus.COMPLETED, second.getSteps().get(0).getStatus());
        assertEquals(1, first.getCurrentStepIndex());
        assertEquals(1, second.getCurrentStepIndex());
        assertTrue(session.getStoves().stream().noneMatch(StoveResource::isBusy));
    }

    @Test
    void invalidOrUnoccupiedStoveDoesNotChangeSessionResources() {
        CookingSession session = sessionWithStoves(1);
        SessionDish dish = addDish(session, "Rice", 0, StepType.STOVE);
        SchedulerService scheduler = schedulerFor(session);
        scheduler.tick(session.getId());

        scheduler.completeStoveSteps(session.getId(), java.util.List.of(4));

        assertTrue(session.getStoves().get(0).isBusy());
        assertEquals(StepStatus.IN_PROGRESS, dish.getSteps().get(0).getStatus());
        verify(timerService, never()).cancelTimer(dish.getSteps().get(0).getId());
    }

    @Test
    void schedulesOneSixMinuteReminderForAnActiveUserTask() {
        CookingSession session = sessionWithStoves(1);
        SessionDish dish = addDish(session, "Salad", 0, StepType.USER_ACTION);
        SchedulerService scheduler = schedulerFor(session);

        scheduler.tick(session.getId());
        scheduler.tick(session.getId());

        verify(timerService, times(1)).startUserReminder(
                eq(session.getId()),
                eq(dish.getSteps().get(0).getId()),
                eq(Duration.ofMinutes(6)),
                any(Runnable.class));
    }

    @Test
    void startOptionalTimerReplacesAlreadyRunningTimerOnActiveStep() {
        CookingSession session = sessionWithStoves(1);
        SessionDish dish = addDish(session, "Cake", 0, StepType.STOVE);
        SessionDishStep step = dish.getSteps().get(0);
        step.setRequiresTimer(true);
        step.setTimerSeconds(180);
        SchedulerService scheduler = schedulerFor(session);
        scheduler.tick(session.getId());
        assertEquals(StepStatus.TIMER_RUNNING, step.getStatus());

        var snapshot = scheduler.startOptionalTimer(session.getId(), step.getId(), 600);

        verify(timerService).cancelTimer(step.getId());
        assertEquals(600, step.getTimerSeconds());
        assertEquals(StepStatus.TIMER_RUNNING, step.getStatus());
        assertTrue(snapshot.message.contains("600"));
    }

    @Test
    void completingStoveWhileOlderUserTaskAnnouncementRemainsStillReportsNewStoveStep() {
        CookingSession session = sessionWithStoves(1);
        SessionDish paneer = addDish(session, "Paneer Masala", 0, StepType.STOVE_AND_USER);
        SessionDishStep paneerStep2 = new SessionDishStep();
        paneerStep2.setId(UUID.randomUUID());
        paneerStep2.setStepNumber(2);
        paneerStep2.setInstruction("Simmer the gravy on low flame.");
        paneerStep2.setStepType(StepType.STOVE);
        paneerStep2.setStatus(StepStatus.PENDING);
        paneer.addStep(paneerStep2);

        SessionDish rice = addDish(session, "Jeera Rice", 1, StepType.USER_ACTION);
        rice.getSteps().get(0).setInstruction("Wash the rice.");

        SchedulerService scheduler = schedulerFor(session);
        scheduler.tick(session.getId());
        scheduler.releaseUser(session.getId()); // frees user from paneer_s1, assigns "Wash the rice."

        var snapshot = scheduler.completeStoveSteps(session.getId(), List.of(1));

        assertTrue(snapshot.message.contains("Wash the rice."));
        assertTrue(snapshot.message.contains("Simmer the gravy on low flame."));
    }

    @Test
    void snapshotExplainsWhyWaitingStepsAreLockedAcrossStoveUserCombinedAndAnnouncementCases() {
        CookingSession session = sessionWithStoves(1);
        SessionDish paneer = addDish(session, "Paneer Masala", 0, StepType.STOVE_AND_USER);
        paneer.getSteps().get(0).setInstruction("Heat butter on pan.");
        SessionDish rice = addDish(session, "Jeera Rice", 1, StepType.STOVE_AND_USER);
        rice.getSteps().get(0).setInstruction("Fry cumin and rice.");
        SessionDish raita = addDish(session, "Raita", 2, StepType.USER_ACTION);
        raita.getSteps().get(0).setInstruction("Mix curd.");

        SchedulerService scheduler = schedulerFor(session);
        var initial = scheduler.tick(session.getId());

        // Both stove and hands are held by Paneer: Rice (STOVE_AND_USER) is STOVE_AND_USER blocked,
        // Raita (USER_ACTION) is USER blocked.
        assertEquals(2, initial.blockedTasks.size());
        assertEquals("STOVE_AND_USER", initial.blockedTasks.get(0).lockedBy);
        assertEquals("Jeera Rice", initial.blockedTasks.get(0).dishName);
        assertTrue(initial.blockedTasks.get(0).reason.contains("Stove 1"));
        assertEquals("I am free and stove 1 is done", initial.blockedTasks.get(0).quickCommand);
        assertEquals("USER", initial.blockedTasks.get(1).lockedBy);
        assertEquals("Raita", initial.blockedTasks.get(1).dishName);
        assertEquals("I am free", initial.blockedTasks.get(1).quickCommand);

        // After user frees hands from Paneer, Stove 1 is still busy with Paneer, and Raita runs on user hands.
        var afterFree = scheduler.releaseUser(session.getId());
        assertEquals(1, afterFree.blockedTasks.size());
        assertEquals("STOVE_AND_USER", afterFree.blockedTasks.get(0).lockedBy);
        assertTrue(afterFree.blockedTasks.get(0).reason.contains("Paneer Masala"));

        // Stove 1 busy, user hands free: Salad (USER_ACTION) starts immediately without waiting
        // on the stove announcement.
        CookingSession parallelSession = sessionWithStoves(1);
        addDish(parallelSession, "Dal", 0, StepType.STOVE);
        SessionDish salad = addDish(parallelSession, "Salad", 1, StepType.USER_ACTION);
        SchedulerService parallelScheduler = schedulerFor(parallelSession);
        var parallelSnap = parallelScheduler.tick(parallelSession.getId());
        assertTrue(parallelSnap.blockedTasks.isEmpty());
        assertEquals(StepStatus.IN_PROGRESS, salad.getSteps().get(0).getStatus());
        assertEquals(salad.getSteps().get(0).getId(), parallelSession.getUserOccupiedByStepId());
    }

    @Test
    void twoStovesDispatchTwoDishesInParallelInsteadOfDrainingRecipe1() {
        CookingSession session = sessionWithStoves(2);
        SessionDish paneer = addDish(session, "Paneer Masala", 0, StepType.STOVE);
        SessionDishStep paneerStep2 = new SessionDishStep();
        paneerStep2.setId(UUID.randomUUID());
        paneerStep2.setStepNumber(2);
        paneerStep2.setInstruction("Simmer paneer gravy");
        paneerStep2.setStepType(StepType.STOVE);
        paneerStep2.setStatus(StepStatus.PENDING);
        paneer.addStep(paneerStep2);

        SessionDish rice = addDish(session, "Jeera Rice", 1, StepType.STOVE);

        SchedulerService scheduler = schedulerFor(session);
        scheduler.tick(session.getId());

        assertTrue(session.getStoves().get(0).isBusy());
        assertTrue(session.getStoves().get(1).isBusy());
        assertEquals(paneer.getSteps().get(0).getId(), session.getStoves().get(0).getOccupiedByStepId());
        assertEquals(rice.getSteps().get(0).getId(), session.getStoves().get(1).getOccupiedByStepId());
        assertEquals(StepStatus.IN_PROGRESS, paneer.getSteps().get(0).getStatus());
        assertEquals(StepStatus.IN_PROGRESS, rice.getSteps().get(0).getStatus());
        assertEquals(StepStatus.PENDING, paneerStep2.getStatus());
    }

    @Test
    void freeingUserOnStoveAndUserKeepsStoveLockedAndAssignsOtherDishUserAction() {
        CookingSession session = sessionWithStoves(1);
        SessionDish paneer = addDish(session, "Paneer Masala", 0, StepType.STOVE_AND_USER);
        SessionDishStep paneerStep = paneer.getSteps().get(0);
        paneerStep.setInstruction("Cook paneer for 5 minutes");
        SessionDish rice = addDish(session, "Jeera Rice", 1, StepType.USER_ACTION);
        SessionDishStep riceStep = rice.getSteps().get(0);
        riceStep.setInstruction("Wash the rice");

        SchedulerService scheduler = schedulerFor(session);
        scheduler.tick(session.getId());

        assertEquals(paneerStep.getId(), session.getStoves().get(0).getOccupiedByStepId());
        assertEquals(paneerStep.getId(), session.getUserOccupiedByStepId());
        assertEquals(StepStatus.PENDING, riceStep.getStatus());

        // "I am free" unlocks ONLY hands; Paneer keeps Stove 1 and stays IN_PROGRESS while
        // Rice's USER_ACTION step immediately locks the user's hands.
        scheduler.releaseUser(session.getId());

        assertTrue(session.getStoves().get(0).isBusy());
        assertEquals(paneerStep.getId(), session.getStoves().get(0).getOccupiedByStepId());
        assertEquals(StepStatus.IN_PROGRESS, paneerStep.getStatus());
        assertEquals(0, paneer.getCurrentStepIndex());
        assertEquals(riceStep.getId(), session.getUserOccupiedByStepId());
        assertEquals(StepStatus.IN_PROGRESS, riceStep.getStatus());
    }

    @Test
    void completingStoveOnStoveAndUserReleasesBothLocksAndAdvancesDish() {
        CookingSession session = sessionWithStoves(1);
        SessionDish paneer = addDish(session, "Paneer Masala", 0, StepType.STOVE_AND_USER);
        SessionDishStep paneerStep = paneer.getSteps().get(0);
        SessionDishStep paneerStep2 = new SessionDishStep();
        paneerStep2.setId(UUID.randomUUID());
        paneerStep2.setStepNumber(2);
        paneerStep2.setInstruction("Garnish with coriander");
        paneerStep2.setStepType(StepType.USER_ACTION);
        paneerStep2.setStatus(StepStatus.PENDING);
        paneer.addStep(paneerStep2);

        SchedulerService scheduler = schedulerFor(session);
        scheduler.tick(session.getId());

        assertEquals(paneerStep.getId(), session.getStoves().get(0).getOccupiedByStepId());
        assertEquals(paneerStep.getId(), session.getUserOccupiedByStepId());

        // Even if the cook didn't say "I am free" first, completing stove 1 finishes the
        // STOVE_AND_USER step, releases both locks, and advances to step 2.
        scheduler.completeStoveSteps(session.getId(), List.of(1));

        assertFalse(session.getStoves().get(0).isBusy());
        assertNull(session.getStoves().get(0).getOccupiedByStepId());
        assertEquals(StepStatus.COMPLETED, paneerStep.getStatus());
        assertEquals(1, paneer.getCurrentStepIndex());
        assertEquals(StepStatus.IN_PROGRESS, paneerStep2.getStatus());
        assertEquals(paneerStep2.getId(), session.getUserOccupiedByStepId());
    }

    @Test
    void dishStaysPinnedToItsOwnStoveAndSecondDishUsesTheOtherFreeStove() {
        CookingSession session = sessionWithStoves(2);
        SessionDish paneer = addDish(session, "Paneer Masala", 0, StepType.STOVE);
        SessionDishStep paneerStep1 = paneer.getSteps().get(0);
        SessionDishStep paneerStep2 = new SessionDishStep();
        paneerStep2.setId(UUID.randomUUID());
        paneerStep2.setStepNumber(2);
        paneerStep2.setInstruction("Simmer paneer gravy");
        paneerStep2.setStepType(StepType.STOVE);
        paneerStep2.setStatus(StepStatus.PENDING);
        paneer.addStep(paneerStep2);

        SessionDish rice = addDish(session, "Jeera Rice", 1, StepType.STOVE);
        SessionDishStep riceStep1 = rice.getSteps().get(0);
        SessionDishStep riceStep2 = new SessionDishStep();
        riceStep2.setId(UUID.randomUUID());
        riceStep2.setStepNumber(2);
        riceStep2.setInstruction("Boil rice water");
        riceStep2.setStepType(StepType.STOVE);
        riceStep2.setStatus(StepStatus.PENDING);
        rice.addStep(riceStep2);

        SchedulerService scheduler = schedulerFor(session);
        scheduler.tick(session.getId());

        // Paneer starts on Stove 1, Rice starts on Stove 2.
        assertEquals(1, paneerStep1.getAssignedStoveIndex());
        assertEquals(2, riceStep1.getAssignedStoveIndex());

        // Finish Rice on Stove 2, leaving Stove 2 free; then finish Paneer on Stove 1.
        // Rice's next step MUST stay on Stove 2, and Paneer's next step MUST stay on Stove 1.
        scheduler.completeStoveSteps(session.getId(), List.of(2));
        assertEquals(2, riceStep2.getAssignedStoveIndex());

        scheduler.completeStoveSteps(session.getId(), List.of(1));
        assertEquals(1, paneerStep2.getAssignedStoveIndex());
    }

    @Test
    void dishWaitsForItsOwnPinnedStoveInsteadOfJumpingToAnotherFreeStove() {
        CookingSession session = sessionWithStoves(2);
        SessionDish paneer = addDish(session, "Paneer Masala", 0, StepType.STOVE);
        SessionDishStep paneerStep1 = paneer.getSteps().get(0);
        paneerStep1.setStatus(StepStatus.COMPLETED);
        paneerStep1.setAssignedStoveIndex(2); // Paneer already started on Stove 2
        paneer.setCurrentStepIndex(1);

        SessionDishStep paneerStep2 = new SessionDishStep();
        paneerStep2.setId(UUID.randomUUID());
        paneerStep2.setStepNumber(2);
        paneerStep2.setInstruction("Simmer paneer gravy");
        paneerStep2.setStepType(StepType.STOVE);
        paneerStep2.setStatus(StepStatus.PENDING);
        paneer.addStep(paneerStep2);

        // Occupy Stove 2 with another dish while Stove 1 is completely free.
        SessionDish rice = addDish(session, "Jeera Rice", 1, StepType.STOVE);
        SessionDishStep riceStep1 = rice.getSteps().get(0);
        riceStep1.setStatus(StepStatus.IN_PROGRESS);
        riceStep1.setAssignedStoveIndex(2);
        session.getStoves().get(1).setBusy(true);
        session.getStoves().get(1).setOccupiedByStepId(riceStep1.getId());

        SchedulerService scheduler = schedulerFor(session);
        var snap = scheduler.tick(session.getId());

        // Stove 1 stays free and Paneer waits specifically for Stove 2!
        assertFalse(session.getStoves().get(0).isBusy());
        assertEquals(StepStatus.PENDING, paneerStep2.getStatus());
        assertEquals(1, snap.blockedTasks.size());
        assertEquals("STOVE", snap.blockedTasks.get(0).lockedBy);
        assertEquals("stove 2 is done", snap.blockedTasks.get(0).quickCommand);
    }

    @Test
    void reminderRepeatsTheHeldTaskWithoutReleasingTheUser() {
        CookingSession session = sessionWithStoves(1);
        SessionDish dish = addDish(session, "Salad", 0, StepType.USER_ACTION);
        ObjectProvider<SchedulerService> provider = mock(ObjectProvider.class);
        SchedulerService scheduler = new SchedulerService(
                sessionRepository, timerService, notificationService, cookingSessionService, provider);
        when(provider.getObject()).thenReturn(scheduler);
        when(sessionRepository.findByIdForUpdate(session.getId())).thenReturn(Optional.of(session));
        when(sessionRepository.save(any(CookingSession.class))).thenAnswer(invocation -> invocation.getArgument(0));
        List<Runnable> reminders = new ArrayList<>();
        org.mockito.Mockito.doAnswer(invocation -> {
            reminders.add(invocation.getArgument(3));
            return null;
        }).when(timerService).startUserReminder(
                eq(session.getId()),
                eq(dish.getSteps().get(0).getId()),
                eq(Duration.ofMinutes(6)),
                any(Runnable.class));

        scheduler.tick(session.getId());
        reminders.get(0).run();

        assertEquals(dish.getSteps().get(0).getId(), session.getUserOccupiedByStepId());
        verify(notificationService, times(2)).pushSnapshot(eq(session.getId()), any());
    }

    @Test
    void cancellationClearsReservationsCancelsStepsAndStopsTimers() {
        CookingSession session = sessionWithStoves(1);
        SessionDish dish = addDish(session, "Curry", 0, StepType.STOVE_AND_USER);
        SchedulerService scheduler = schedulerFor(session);
        scheduler.tick(session.getId());

        scheduler.cancelSession(session.getId());

        assertEquals(SessionStatus.CANCELLED, session.getStatus());
        assertEquals(DishStatus.CANCELLED, dish.getStatus());
        assertEquals(StepStatus.CANCELLED, dish.getSteps().get(0).getStatus());
        assertNull(session.getUserOccupiedByStepId());
        assertFalse(session.getStoves().get(0).isBusy());
        assertNull(session.getStoves().get(0).getOccupiedByStepId());
        verify(timerService).cancelTimersForSession(session.getId());

        scheduler.tick(session.getId());
        scheduler.handleTimerElapsed(session.getId(), dish.getSteps().get(0).getId());

        assertEquals(StepStatus.CANCELLED, dish.getSteps().get(0).getStatus());
    }

    @Test
    void staleHeartbeatCancellationRechecksTheCurrentHeartbeat() {
        CookingSession session = sessionWithStoves(1);
        session.setLastHeartbeatAt(Instant.now());
        SchedulerService scheduler = schedulerFor(session);

        scheduler.cancelIfHeartbeatExpired(session.getId(), Instant.now().minusSeconds(1));

        assertEquals(SessionStatus.ACTIVE, session.getStatus());
        verify(timerService, never()).cancelTimersForSession(session.getId());
    }

    @Test
    void quietTickDispatchesButNeverNotifiesSockets() {
        CookingSession session = sessionWithStoves(1);
        addDish(session, "Rice", 0, StepType.STOVE);
        SchedulerService scheduler = schedulerFor(session);

        scheduler.tickQuietly(session.getId());

        assertTrue(session.getStoves().get(0).isBusy(), "the dispatch still happens");
        verify(notificationService, never()).pushSnapshot(eq(session.getId()), any());
    }

    @Test
    void finishingTheLastStepOfADishAnnouncesItAndTheEndOfTheMeal() {
        CookingSession session = sessionWithStoves(1);
        SessionDish dish = addDish(session, "Dal Tadka", 0, StepType.USER_ACTION);
        SchedulerService scheduler = schedulerFor(session);
        // Mirror the real CookingSessionService: the session is completed as soon as the last dish is.
        org.mockito.Mockito.doAnswer(invocation -> {
            CookingSession s = invocation.getArgument(0);
            if (!s.getDishes().isEmpty()
                    && s.getDishes().stream().allMatch(d -> d.getStatus() == DishStatus.COMPLETED)) {
                s.setStatus(SessionStatus.COMPLETED);
            }
            return null;
        }).when(cookingSessionService).markSessionCompletedIfAllDishesDone(any(CookingSession.class));

        scheduler.tick(session.getId());
        com.example.voice_assistant.dto.response.SessionSnapshotDto snapshot =
                scheduler.completeStep(session.getId(), dish.getSteps().get(0).getId());

        assertEquals(DishStatus.COMPLETED, dish.getStatus());
        assertEquals(SessionStatus.COMPLETED, session.getStatus(), "the session ends once the meal is cooked");
        assertTrue(snapshot.message.contains("Dal Tadka"), snapshot.message);
        assertTrue(snapshot.message.contains("is done"), snapshot.message);
        assertTrue(snapshot.message.contains("Happy meal"), snapshot.message);
    }

    @Test
    void finishingADishAnnouncesItBeforeTheNextDishInstruction() {
        CookingSession session = sessionWithStoves(1);
        SessionDish jeera = twoStepUserDish(session, "Jeera Rice", 0);
        addDish(session, "Paneer Curry", 1, StepType.USER_ACTION);
        SchedulerService scheduler = schedulerFor(session);

        scheduler.tick(session.getId());
        scheduler.completeStep(session.getId(), jeera.getSteps().get(0).getId());
        com.example.voice_assistant.dto.response.SessionSnapshotDto snapshot =
                scheduler.completeStep(session.getId(), jeera.getSteps().get(1).getId());

        assertEquals(DishStatus.COMPLETED, jeera.getStatus());
        assertTrue(snapshot.message.startsWith("\"Jeera Rice\" is done!"), snapshot.message);
        assertTrue(snapshot.message.contains("Prepare Paneer Curry"), snapshot.message);
    }

    @Test
    void nextDuringARunningTimerCompletesTheStepEarlyAndCancelsTheTimer() {
        CookingSession session = sessionWithStoves(1);
        SessionDish dish = addDish(session, "Masala Chai", 0, StepType.STOVE_AND_USER);
        SessionDishStep step = dish.getSteps().get(0);
        step.setRequiresTimer(true);
        step.setTimerSeconds(120);
        SchedulerService scheduler = schedulerFor(session);

        scheduler.tick(session.getId());
        assertEquals(StepStatus.TIMER_RUNNING, step.getStatus());

        scheduler.completeStep(session.getId(), step.getId());

        assertEquals(StepStatus.COMPLETED, step.getStatus());
        assertEquals(DishStatus.COMPLETED, dish.getStatus());
        verify(timerService).cancelTimer(step.getId());
    }

    private SchedulerService schedulerFor(CookingSession session) {
        when(sessionRepository.findByIdForUpdate(session.getId())).thenReturn(Optional.of(session));
        when(sessionRepository.findById(session.getId())).thenReturn(Optional.of(session));
        when(sessionRepository.save(any(CookingSession.class))).thenAnswer(invocation -> invocation.getArgument(0));
        return new SchedulerService(
                sessionRepository, timerService, notificationService, cookingSessionService, selfProvider);
    }

    private CookingSession sessionWithStoves(int count) {
        CookingSession session = new CookingSession();
        session.setId(UUID.randomUUID());
        session.setStatus(SessionStatus.ACTIVE);
        session.setNumberOfStoves(count);
        for (int index = 1; index <= count; index++) {
            session.getStoves().add(new StoveResource(session, index));
        }
        return session;
    }

    private SessionDish twoStepUserDish(CookingSession session, String name, int order) {
        SessionDish dish = new SessionDish();
        dish.setId(UUID.randomUUID());
        dish.setSession(session);
        dish.setDishName(name);
        dish.setPriorityOrder(order);
        dish.setStatus(DishStatus.PENDING);
        for (int number = 1; number <= 2; number++) {
            SessionDishStep step = new SessionDishStep();
            step.setId(UUID.randomUUID());
            step.setStepNumber(number);
            step.setInstruction("Prepare " + name + " step " + number);
            step.setStepType(StepType.USER_ACTION);
            dish.addStep(step);
        }
        session.getDishes().add(dish);
        return dish;
    }

    private SessionDish addDish(CookingSession session, String name, int order, StepType type) {
        SessionDish dish = new SessionDish();
        dish.setId(UUID.randomUUID());
        dish.setSession(session);
        dish.setDishName(name);
        dish.setPriorityOrder(order);
        dish.setStatus(DishStatus.PENDING);
        SessionDishStep step = new SessionDishStep();
        step.setId(UUID.randomUUID());
        step.setStepNumber(1);
        step.setInstruction("Prepare " + name);
        step.setStepType(type);
        dish.addStep(step);
        session.getDishes().add(dish);
        return dish;
    }
}

package com.vcs.valleylib.core.scheduler;

import com.vcs.valleylib.core.command.Command;
import com.vcs.valleylib.core.subsystem.Subsystem;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Cleanup must survive an OpMode stop: {@code CommandOpMode.stop()} is
 * {@code cancelAll()}, and a {@code finallyDo} on the auto routine is how a
 * team hands its final pose to TeleOp.
 */
class StopCleanupTest {

    private static class TestSubsystem extends Subsystem {}

    private final CommandScheduler scheduler = CommandScheduler.getInstance();

    @AfterEach
    void tearDown() {
        try {
            scheduler.reset();
        } catch (RuntimeException ignored) {
            // a test left a throwing command behind; reset still cleared state
        }
    }

    private static Runnable boom(String message) {
        return () -> {
            throw new IllegalStateException(message);
        };
    }

    @Test
    void finallyDoRunsWhenStoppedMidRoutine() {
        TestSubsystem drive = new TestSubsystem();
        AtomicBoolean saved = new AtomicBoolean(false);
        Command auto = drive.run(() -> {})
                .andThen(drive.run(() -> {}))
                .finallyDo(() -> saved.set(true));

        scheduler.schedule(auto);
        scheduler.run();
        scheduler.cancelAll();

        assertTrue(saved.get());
    }

    @Test
    void finallyDoRunsEvenWhenWrappedEndThrows() {
        TestSubsystem drive = new TestSubsystem();
        AtomicBoolean saved = new AtomicBoolean(false);
        Command path = drive.run(() -> {}).finallyDo(boom("follower"));
        scheduler.schedule(path.finallyDo(() -> saved.set(true)));

        IllegalStateException thrown = assertThrows(IllegalStateException.class, scheduler::cancelAll);

        assertEquals("follower", thrown.getMessage());
        assertTrue(saved.get());
    }

    @Test
    void cancelAllEndsEveryCommandWhenAnEarlierEndThrows() {
        TestSubsystem arm = new TestSubsystem();
        TestSubsystem drive = new TestSubsystem();
        AtomicBoolean saved = new AtomicBoolean(false);
        scheduler.schedule(arm.run(() -> {}).finallyDo(boom("arm")));
        scheduler.schedule(drive.run(() -> {}).finallyDo(() -> saved.set(true)));
        Command third = new TestSubsystem().run(() -> {}).finallyDo(boom("third"));
        scheduler.schedule(third);

        IllegalStateException thrown = assertThrows(IllegalStateException.class, scheduler::cancelAll);

        assertTrue(saved.get());
        assertEquals(1, thrown.getSuppressed().length);
        assertTrue(scheduler.getScheduledCommands().isEmpty());
        assertNull(scheduler.requiring(drive));
    }

    @Test
    void cancelReleasesRequirementsWhenEndThrows() {
        TestSubsystem arm = new TestSubsystem();
        Command broken = arm.run(() -> {}).finallyDo(boom("arm"));
        scheduler.schedule(broken);

        assertThrows(IllegalStateException.class, () -> scheduler.cancel(broken));

        assertFalse(scheduler.isScheduled(broken));
        assertNull(scheduler.requiring(arm));
    }

    @Test
    void finishingReleasesRequirementsWhenEndThrows() {
        TestSubsystem arm = new TestSubsystem();
        Command broken = arm.runOnce(() -> {}).finallyDo(boom("arm"));
        scheduler.schedule(broken);

        assertThrows(IllegalStateException.class, scheduler::run);

        assertFalse(scheduler.isScheduled(broken));
        assertNull(scheduler.requiring(arm));
    }

    @Test
    void resetClearsSubsystemsWhenAnEndThrows() {
        TestSubsystem arm = new TestSubsystem();
        Command fallback = arm.run(() -> {});
        arm.setDefaultCommand(fallback);
        scheduler.schedule(arm.run(() -> {}).finallyDo(boom("arm")));

        assertThrows(IllegalStateException.class, scheduler::reset);

        scheduler.run();
        assertFalse(scheduler.isScheduled(fallback), "the old subsystem must be unregistered");
        assertNull(scheduler.requiring(arm));
    }
}

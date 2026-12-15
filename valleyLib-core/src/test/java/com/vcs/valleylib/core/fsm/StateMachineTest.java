package com.vcs.valleylib.core.fsm;

import com.vcs.valleylib.core.command.Command;
import com.vcs.valleylib.core.scheduler.CommandScheduler;
import com.vcs.valleylib.core.subsystem.Subsystem;
import com.vcs.valleylib.core.time.ManualClock;
import com.vcs.valleylib.core.time.RobotClock;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StateMachineTest {

    private enum Cycle { IDLE, INTAKE, TRANSFER, SCORE, DONE }

    /** Finishes after a configurable number of execute() calls (never, if negative). */
    private static class ProbeCommand implements Command {
        private final int finishAfter;
        private int executes;
        int initializeCalls;
        int endCalls;
        Boolean lastInterrupted;

        ProbeCommand(int finishAfter) {
            this.finishAfter = finishAfter;
        }

        @Override
        public void initialize() {
            initializeCalls++;
            executes = 0;
        }

        @Override
        public void execute() {
            executes++;
        }

        @Override
        public boolean isFinished() {
            return finishAfter >= 0 && executes >= finishAfter;
        }

        @Override
        public void end(boolean interrupted) {
            endCalls++;
            lastInterrupted = interrupted;
        }
    }

    private static class TestSubsystem extends Subsystem {}

    @AfterEach
    void tearDown() {
        CommandScheduler.getInstance().reset();
    }

    @Test
    void initializeEntersInitialStateAndStartsItsCommand() {
        ProbeCommand idle = new ProbeCommand(-1);
        List<String> log = new ArrayList<>();

        StateMachine<Cycle> fsm = new StateMachine<>(Cycle.IDLE)
                .state(Cycle.IDLE, idle)
                .onEnter(Cycle.IDLE, () -> log.add("enter"));

        assertNull(fsm.getState());
        fsm.initialize();

        assertEquals(Cycle.IDLE, fsm.getState());
        assertEquals(List.of("enter"), log);
        assertEquals(1, idle.initializeCalls);
    }

    @Test
    void conditionTransitionInterruptsRunningCommandAndRunsExitEnter() {
        AtomicBoolean hasPiece = new AtomicBoolean(false);
        ProbeCommand intake = new ProbeCommand(-1);
        ProbeCommand transfer = new ProbeCommand(-1);
        List<String> log = new ArrayList<>();

        StateMachine<Cycle> fsm = new StateMachine<>(Cycle.INTAKE)
                .state(Cycle.INTAKE, intake)
                .onExit(Cycle.INTAKE, () -> log.add("exit-intake"))
                .state(Cycle.TRANSFER, transfer)
                .onEnter(Cycle.TRANSFER, () -> log.add("enter-transfer"))
                .transition(Cycle.INTAKE, Cycle.TRANSFER, hasPiece::get)
                .onTransition((from, to) -> log.add(from + "->" + to));

        fsm.initialize();
        fsm.execute();
        assertEquals(Cycle.INTAKE, fsm.getState());

        hasPiece.set(true);
        fsm.execute();

        assertEquals(Cycle.TRANSFER, fsm.getState());
        assertEquals(Cycle.INTAKE, fsm.getPreviousState());
        assertEquals(1, intake.endCalls);
        assertEquals(Boolean.TRUE, intake.lastInterrupted);
        assertEquals(1, transfer.initializeCalls);
        assertEquals(List.of("exit-intake", "enter-transfer", "INTAKE->TRANSFER"), log);
    }

    @Test
    void transitionOnFinishWaitsForStateCommand() {
        ProbeCommand transfer = new ProbeCommand(2);
        ProbeCommand score = new ProbeCommand(-1);

        StateMachine<Cycle> fsm = new StateMachine<>(Cycle.TRANSFER)
                .state(Cycle.TRANSFER, transfer)
                .state(Cycle.SCORE, score)
                .transitionOnFinish(Cycle.TRANSFER, Cycle.SCORE);

        fsm.initialize();
        fsm.execute();
        assertEquals(Cycle.TRANSFER, fsm.getState());
        assertFalse(fsm.isStateCommandFinished());

        fsm.execute();
        assertEquals(Cycle.SCORE, fsm.getState());
        assertEquals(1, transfer.endCalls);
        assertEquals(Boolean.FALSE, transfer.lastInterrupted);
    }

    @Test
    void stateWithoutCommandIsPassThroughForTransitionOnFinish() {
        StateMachine<Cycle> fsm = new StateMachine<>(Cycle.IDLE)
                .transitionOnFinish(Cycle.IDLE, Cycle.INTAKE);

        fsm.initialize();
        assertTrue(fsm.isStateCommandFinished());
        fsm.execute();
        assertEquals(Cycle.INTAKE, fsm.getState());
    }

    @Test
    void transitionAfterUsesTimeInState() {
        ManualClock clock = new ManualClock();
        RobotClock.setClock(clock);
        try {
            StateMachine<Cycle> fsm = new StateMachine<>(Cycle.SCORE)
                    .transitionAfter(Cycle.SCORE, 0.5, Cycle.IDLE);

            fsm.initialize();
            clock.advance(0.49);
            fsm.execute();
            assertEquals(Cycle.SCORE, fsm.getState());
            assertEquals(0.49, fsm.getTimeInState(), 1e-9);

            clock.advance(0.01);
            fsm.execute();
            assertEquals(Cycle.IDLE, fsm.getState());
            assertEquals(0.0, fsm.getTimeInState(), 1e-9);
        } finally {
            RobotClock.useSystemClock();
        }
    }

    @Test
    void globalTransitionsWinOverStateTransitionsAndSkipCurrentState() {
        AtomicBoolean abort = new AtomicBoolean(false);
        List<String> log = new ArrayList<>();

        StateMachine<Cycle> fsm = new StateMachine<>(Cycle.INTAKE)
                .transition(Cycle.INTAKE, Cycle.TRANSFER, () -> true)
                .transitionFromAny(Cycle.IDLE, abort::get)
                .onTransition((from, to) -> log.add(from + "->" + to));

        fsm.initialize();
        abort.set(true);
        fsm.execute();
        assertEquals(Cycle.IDLE, fsm.getState());

        // Still held: must not re-enter IDLE every cycle.
        fsm.execute();
        fsm.execute();
        assertEquals(List.of("INTAKE->IDLE"), log);
    }

    @Test
    void atMostOneTransitionPerCycle() {
        StateMachine<Cycle> fsm = new StateMachine<>(Cycle.IDLE)
                .transition(Cycle.IDLE, Cycle.INTAKE, () -> true)
                .transition(Cycle.INTAKE, Cycle.TRANSFER, () -> true);

        fsm.initialize();
        fsm.execute();
        assertEquals(Cycle.INTAKE, fsm.getState());
        fsm.execute();
        assertEquals(Cycle.TRANSFER, fsm.getState());
    }

    @Test
    void transitionsEvaluateInDeclarationOrder() {
        StateMachine<Cycle> fsm = new StateMachine<>(Cycle.IDLE)
                .transition(Cycle.IDLE, Cycle.INTAKE, () -> true)
                .transition(Cycle.IDLE, Cycle.SCORE, () -> true);

        fsm.initialize();
        fsm.execute();
        assertEquals(Cycle.INTAKE, fsm.getState());
    }

    @Test
    void selfTransitionRestartsStateCommand() {
        AtomicBoolean retry = new AtomicBoolean(false);
        ProbeCommand intake = new ProbeCommand(-1);

        StateMachine<Cycle> fsm = new StateMachine<>(Cycle.INTAKE)
                .state(Cycle.INTAKE, intake)
                .transition(Cycle.INTAKE, Cycle.INTAKE, retry::get);

        fsm.initialize();
        retry.set(true);
        fsm.execute();

        assertEquals(Cycle.INTAKE, fsm.getState());
        assertEquals(2, intake.initializeCalls);
        assertEquals(1, intake.endCalls);
        assertEquals(Boolean.TRUE, intake.lastInterrupted);
    }

    @Test
    void terminalStateFinishesMachineAfterItsCommandCompletes() {
        ProbeCommand park = new ProbeCommand(2);

        StateMachine<Cycle> fsm = new StateMachine<>(Cycle.SCORE)
                .transition(Cycle.SCORE, Cycle.DONE, () -> true)
                .state(Cycle.DONE, park)
                .terminal(Cycle.DONE);

        fsm.initialize();
        fsm.execute();                       // SCORE -> DONE, park initialized
        assertEquals(Cycle.DONE, fsm.getState());
        assertFalse(fsm.isFinished());

        fsm.execute();
        assertFalse(fsm.isFinished());
        fsm.execute();                       // park finishes
        assertTrue(fsm.isFinished());
        assertEquals(Boolean.FALSE, park.lastInterrupted);
    }

    @Test
    void commandlessTerminalStateFinishesImmediately() {
        StateMachine<Cycle> fsm = new StateMachine<>(Cycle.SCORE)
                .transition(Cycle.SCORE, Cycle.DONE, () -> true)
                .terminal(Cycle.DONE);

        fsm.initialize();
        assertFalse(fsm.isFinished());
        fsm.execute();
        assertTrue(fsm.isFinished());
    }

    @Test
    void endingMachineInterruptsStateCommandAndRunsExit() {
        ProbeCommand intake = new ProbeCommand(-1);
        List<String> log = new ArrayList<>();

        StateMachine<Cycle> fsm = new StateMachine<>(Cycle.INTAKE)
                .state(Cycle.INTAKE, intake)
                .onExit(Cycle.INTAKE, () -> log.add("exit"));

        fsm.initialize();
        fsm.execute();
        fsm.end(true);

        assertEquals(1, intake.endCalls);
        assertEquals(Boolean.TRUE, intake.lastInterrupted);
        assertEquals(List.of("exit"), log);
    }

    @Test
    void reinitializingRestartsFromInitialState() {
        ProbeCommand idle = new ProbeCommand(-1);

        StateMachine<Cycle> fsm = new StateMachine<>(Cycle.IDLE)
                .state(Cycle.IDLE, idle)
                .transition(Cycle.IDLE, Cycle.INTAKE, () -> true);

        fsm.initialize();
        fsm.execute();
        assertEquals(Cycle.INTAKE, fsm.getState());
        fsm.end(true);

        fsm.initialize();
        assertEquals(Cycle.IDLE, fsm.getState());
        assertNull(fsm.getPreviousState());
        assertEquals(2, idle.initializeCalls);
    }

    @Test
    void forceStateBypassesConditions() {
        ProbeCommand intake = new ProbeCommand(-1);
        List<String> log = new ArrayList<>();

        StateMachine<Cycle> fsm = new StateMachine<>(Cycle.INTAKE)
                .state(Cycle.INTAKE, intake)
                .onEnter(Cycle.IDLE, () -> log.add("enter-idle"))
                .onTransition((from, to) -> log.add(from + "->" + to));

        fsm.initialize();
        fsm.forceState(Cycle.IDLE);

        assertEquals(Cycle.IDLE, fsm.getState());
        assertEquals(Boolean.TRUE, intake.lastInterrupted);
        assertEquals(List.of("enter-idle", "INTAKE->IDLE"), log);
    }

    @Test
    void inSupplierTracksState() {
        StateMachine<Cycle> fsm = new StateMachine<>(Cycle.IDLE)
                .transition(Cycle.IDLE, Cycle.SCORE, () -> true);
        var inScore = fsm.in(Cycle.SCORE);

        assertFalse(inScore.getAsBoolean());
        fsm.initialize();
        fsm.execute();
        assertTrue(inScore.getAsBoolean());
        assertTrue(fsm.isIn(Cycle.SCORE));
    }

    @Test
    void requirementsAreUnionOfStateCommands() {
        TestSubsystem drive = new TestSubsystem();
        TestSubsystem intake = new TestSubsystem();

        StateMachine<Cycle> fsm = new StateMachine<>(Cycle.INTAKE)
                .state(Cycle.INTAKE, intake.run(() -> {}))
                .state(Cycle.SCORE, drive.run(() -> {}));

        assertEquals(Set.of(drive, intake), fsm.getRequirements());
    }

    @Test
    void runsUnderTheSchedulerAndPreemptsConflictingCommands() {
        CommandScheduler scheduler = CommandScheduler.getInstance();
        TestSubsystem drive = new TestSubsystem();
        Command manualDrive = drive.run(() -> {});
        scheduler.schedule(manualDrive);

        StateMachine<Cycle> fsm = new StateMachine<>(Cycle.SCORE)
                .state(Cycle.SCORE, drive.run(() -> {}))
                .transitionAfter(Cycle.SCORE, 0, Cycle.DONE)
                .terminal(Cycle.DONE);

        scheduler.schedule(fsm);
        assertFalse(scheduler.isScheduled(manualDrive));
        assertTrue(scheduler.isScheduled(fsm));

        scheduler.run();
        assertFalse(scheduler.isScheduled(fsm));
        assertNull(scheduler.requiring(drive));
    }

    // ------------------------------------------------------------------
    // Enter/exit commands and strong requirements
    // ------------------------------------------------------------------

    /** A ProbeCommand that also records its lifecycle into a shared log. */
    private static final class LoggedCommand extends ProbeCommand {
        private final String name;
        private final List<String> log;

        LoggedCommand(String name, int finishAfter, List<String> log) {
            super(finishAfter);
            this.name = name;
            this.log = log;
        }

        @Override
        public void initialize() {
            super.initialize();
            log.add(name + ":init");
        }

        @Override
        public void end(boolean interrupted) {
            super.end(interrupted);
            log.add(name + (interrupted ? ":interrupted" : ":done"));
        }
    }

    @Test
    void enterCommandFinishesBeforeStateCommandStarts() {
        List<String> log = new ArrayList<>();
        LoggedCommand raise = new LoggedCommand("raise", 2, log);
        LoggedCommand score = new LoggedCommand("score", -1, log);

        StateMachine<Cycle> fsm = new StateMachine<>(Cycle.SCORE)
                .onEnter(Cycle.SCORE, () -> log.add("enter-action"))
                .onEnter(Cycle.SCORE, raise)
                .state(Cycle.SCORE, score);

        fsm.initialize();
        assertEquals(List.of("enter-action", "raise:init"), log);
        assertFalse(fsm.isStateCommandFinished());

        fsm.execute();
        assertEquals(0, score.initializeCalls);

        fsm.execute();
        assertEquals(List.of("enter-action", "raise:init", "raise:done", "score:init"), log);
    }

    @Test
    void exitCommandFinishesBeforeNextStateIsEntered() {
        List<String> log = new ArrayList<>();
        LoggedCommand retract = new LoggedCommand("retract", 2, log);
        AtomicBoolean go = new AtomicBoolean(false);

        StateMachine<Cycle> fsm = new StateMachine<>(Cycle.SCORE)
                .state(Cycle.SCORE, new LoggedCommand("score", -1, log))
                .onExit(Cycle.SCORE, () -> log.add("exit-action"))
                .onExit(Cycle.SCORE, retract)
                .onEnter(Cycle.INTAKE, () -> log.add("enter-intake"))
                .state(Cycle.INTAKE, new LoggedCommand("intake", -1, log))
                .transition(Cycle.SCORE, Cycle.INTAKE, go::get);

        fsm.initialize();
        go.set(true);
        fsm.execute();

        assertEquals(Cycle.INTAKE, fsm.getState());
        assertEquals(List.of("score:init", "score:interrupted", "exit-action", "retract:init"), log);

        fsm.execute();
        fsm.execute();
        assertEquals(List.of("score:init", "score:interrupted", "exit-action", "retract:init",
                "retract:done", "enter-intake", "intake:init"), log);
    }

    @Test
    void severalEnterCommandsRunInOrder() {
        List<String> log = new ArrayList<>();

        StateMachine<Cycle> fsm = new StateMachine<>(Cycle.SCORE)
                .onEnter(Cycle.SCORE,
                        new LoggedCommand("first", 1, log),
                        new LoggedCommand("second", 1, log));

        fsm.initialize();
        fsm.execute();
        fsm.execute();

        assertEquals(List.of("first:init", "first:done", "second:init", "second:done"), log);
        assertTrue(fsm.isStateCommandFinished());
    }

    @Test
    void transitionOnFinishWaitsForEnterCommand() {
        StateMachine<Cycle> fsm = new StateMachine<>(Cycle.TRANSFER)
                .onEnter(Cycle.TRANSFER, new ProbeCommand(2))
                .transitionOnFinish(Cycle.TRANSFER, Cycle.SCORE);

        fsm.initialize();
        fsm.execute();
        assertEquals(Cycle.TRANSFER, fsm.getState());

        fsm.execute();
        assertEquals(Cycle.SCORE, fsm.getState());
    }

    @Test
    void transitionDuringEnterCommandInterruptsItAndSkipsStateCommand() {
        ProbeCommand raise = new ProbeCommand(-1);
        ProbeCommand score = new ProbeCommand(-1);
        AtomicBoolean abort = new AtomicBoolean(false);

        StateMachine<Cycle> fsm = new StateMachine<>(Cycle.SCORE)
                .onEnter(Cycle.SCORE, raise)
                .state(Cycle.SCORE, score)
                .transitionFromAny(Cycle.IDLE, abort::get);

        fsm.initialize();
        abort.set(true);
        fsm.execute();

        assertEquals(Cycle.IDLE, fsm.getState());
        assertEquals(Boolean.TRUE, raise.lastInterrupted);
        assertEquals(0, score.initializeCalls);
    }

    @Test
    void terminalStateWaitsForEnterCommand() {
        StateMachine<Cycle> fsm = new StateMachine<>(Cycle.DONE)
                .onEnter(Cycle.DONE, new ProbeCommand(1))
                .terminal(Cycle.DONE);

        fsm.initialize();
        assertFalse(fsm.isFinished());

        fsm.execute();
        assertTrue(fsm.isFinished());
    }

    @Test
    void endingMachineGivesExitCommandOneCycle() {
        AtomicBoolean stopped = new AtomicBoolean(false);
        TestSubsystem intake = new TestSubsystem();
        ProbeCommand longExit = new ProbeCommand(-1);

        StateMachine<Cycle> fsm = new StateMachine<>(Cycle.INTAKE)
                .state(Cycle.INTAKE, new ProbeCommand(-1))
                .onExit(Cycle.INTAKE, intake.runOnce(() -> stopped.set(true)), longExit);

        fsm.initialize();
        fsm.end(true);

        assertTrue(stopped.get());
        assertEquals(1, longExit.initializeCalls);
        assertEquals(Boolean.TRUE, longExit.lastInterrupted);
    }

    @Test
    void endingMachineInterruptsUnfinishedExitCommand() {
        ProbeCommand longExit = new ProbeCommand(-1);

        StateMachine<Cycle> fsm = new StateMachine<>(Cycle.INTAKE)
                .onExit(Cycle.INTAKE, longExit);

        fsm.initialize();
        fsm.end(true);

        assertEquals(1, longExit.initializeCalls);
        assertEquals(Boolean.TRUE, longExit.lastInterrupted);
    }

    @Test
    void requirementsIncludeEnterAndExitCommands() {
        TestSubsystem drive = new TestSubsystem();
        TestSubsystem arm = new TestSubsystem();
        TestSubsystem intake = new TestSubsystem();

        StateMachine<Cycle> fsm = new StateMachine<>(Cycle.SCORE)
                .state(Cycle.SCORE, drive.run(() -> {}))
                .onEnter(Cycle.SCORE, arm.runOnce(() -> {}))
                .onExit(Cycle.INTAKE, intake.runOnce(() -> {}));

        assertEquals(Set.of(drive, arm, intake), fsm.getRequirements());
    }

    @Test
    void enterCommandRequirementsInterruptOtherCommandsAndDefaults() {
        CommandScheduler scheduler = CommandScheduler.getInstance();
        TestSubsystem arm = new TestSubsystem();
        Command armDefault = arm.run(() -> {});
        arm.setDefaultCommand(armDefault);
        scheduler.run();
        assertTrue(scheduler.isScheduled(armDefault));

        StateMachine<Cycle> fsm = new StateMachine<>(Cycle.SCORE)
                .onEnter(Cycle.SCORE, arm.runOnce(() -> {}));

        scheduler.schedule(fsm);
        assertFalse(scheduler.isScheduled(armDefault));
        assertEquals(fsm, scheduler.requiring(arm));

        scheduler.run();
        assertFalse(scheduler.isScheduled(armDefault));
    }

    @Test
    void lambdasAndMethodReferencesStillResolveToRunnable() {
        List<String> log = new ArrayList<>();
        Runnable clear = log::clear;

        StateMachine<Cycle> fsm = new StateMachine<>(Cycle.IDLE)
                .onEnter(Cycle.IDLE, () -> log.add("enter"))
                .onExit(Cycle.IDLE, clear);

        fsm.initialize();
        assertEquals(List.of("enter"), log);
        fsm.end(true);
        assertTrue(log.isEmpty());
    }
}

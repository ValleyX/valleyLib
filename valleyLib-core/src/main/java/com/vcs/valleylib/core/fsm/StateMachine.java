package com.vcs.valleylib.core.fsm;

import com.vcs.valleylib.core.command.Command;
import com.vcs.valleylib.core.subsystem.Subsystem;
import com.vcs.valleylib.core.time.RobotClock;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * A finite state machine that runs as a {@link Command}.
 * <p>
 * States are enum constants. Each state may run a command while active and
 * may have enter/exit actions, each given as a {@link Runnable} or a
 * {@link Command}. Transitions are evaluated once per scheduler cycle,
 * after the active command executes, in this order:
 * <ol>
 *   <li>global transitions ({@link #transitionFromAny}), in declaration order</li>
 *   <li>the current state's transitions, in declaration order</li>
 * </ol>
 * The first transition whose condition is true wins; at most one transition
 * happens per cycle. When a transition from A to B fires, the work runs
 * strictly in this order, each command finishing before the next starts:
 * <ol>
 *   <li>A's running command (if any) is interrupted with {@code end(true)}</li>
 *   <li>A's exit {@code Runnable}, then A's exit {@code Command}</li>
 *   <li>B's enter {@code Runnable}, then B's enter {@code Command}</li>
 *   <li>B's state command</li>
 * </ol>
 * {@link #getState()} reports B as soon as the transition fires. A command
 * started during a cycle first executes on the next cycle. If another
 * transition fires before this sequence completes, whatever is running is
 * interrupted and the sequence starts over from the new state.
 * <p>
 * <b>Requirements are strong.</b> {@link #getRequirements()} is the union of
 * every state, enter and exit command's requirements, so scheduling the
 * machine interrupts any other command using one of those subsystems (and
 * keeps their default commands off them) for as long as it runs. To give a
 * plain action requirements, pass it as a command, e.g.
 * {@code onEnter(SCORE, arm.runOnce(arm::raise))}.
 * <p>
 * The machine finishes when it is in a {@link #terminal} state and that
 * state's command (if any) has finished. It can be decorated, bound to
 * triggers, and nested inside other commands or state machines like any
 * other command. Re-scheduling it restarts from the initial state.
 * <p>
 * The hot path allocates nothing: state lookups use an {@link EnumMap} and
 * transition lists are walked by index.
 *
 * @param <S> the enum type naming the states
 */
public final class StateMachine<S extends Enum<S>> implements Command {

    /**
     * Observer for state transitions.
     */
    @FunctionalInterface
    public interface TransitionListener<S> {
        void onTransition(S from, S to);
    }

    private static final class Transition<S> {
        final S to;
        final BooleanSupplier condition;

        Transition(S to, BooleanSupplier condition) {
            this.to = to;
            this.condition = condition;
        }
    }

    private static final class StateSpec<S> {
        Command command;
        Runnable onEnter;
        Runnable onExit;
        Command enterCommand;
        Command exitCommand;
        final List<Transition<S>> transitions = new ArrayList<>();
    }

    private final S initialState;
    private final EnumMap<S, StateSpec<S>> specs;
    private final EnumSet<S> terminalStates;
    private final List<Transition<S>> globalTransitions = new ArrayList<>();
    private final List<TransitionListener<S>> listeners = new ArrayList<>();

    private S current;
    private S previous;
    private StateSpec<S> currentSpec;

    /** Which part of the current state's sequence {@link #active} belongs to. */
    private enum Phase { IDLE, EXIT, ENTER, STATE }

    private Phase phase = Phase.IDLE;
    private Command active;
    private boolean commandFinished;
    private long enterTimeNanos;

    /**
     * Creates a state machine that starts in {@code initialState} each time
     * it is initialized.
     */
    public StateMachine(S initialState) {
        this.initialState = Objects.requireNonNull(initialState, "initialState");
        Class<S> stateClass = initialState.getDeclaringClass();
        this.specs = new EnumMap<>(stateClass);
        this.terminalStates = EnumSet.noneOf(stateClass);
    }

    // ------------------------------------------------------------------
    // Configuration
    // ------------------------------------------------------------------

    /**
     * Sets the command that runs while the machine is in {@code state}.
     * The command is initialized on entry, executed every cycle, ended
     * naturally when it finishes, and interrupted if the state is left
     * while it is still running.
     */
    public StateMachine<S> state(S state, Command command) {
        spec(state).command = Objects.requireNonNull(command, "command");
        return this;
    }

    /**
     * Runs an action once each time {@code state} is entered, before its
     * enter command and state command start.
     */
    public StateMachine<S> onEnter(S state, Runnable action) {
        spec(state).onEnter = Objects.requireNonNull(action, "action");
        return this;
    }

    /**
     * Runs a command each time {@code state} is entered, after its enter
     * {@code Runnable}. The state's command starts only once this command
     * finishes. Several commands run one after another.
     * <p>
     * Its requirements are added to the machine's (see the class docs), so
     * it interrupts any other command using those subsystems.
     * <p>
     * A lambda or method reference still resolves to
     * {@link #onEnter(Enum, Runnable)}.
     */
    public StateMachine<S> onEnter(S state, Command command, Command... andThen) {
        spec(state).enterCommand = sequence(command, andThen);
        return this;
    }

    /**
     * Runs an action once each time {@code state} is left (including when
     * the machine ends while in that state), after its command is ended.
     */
    public StateMachine<S> onExit(S state, Runnable action) {
        spec(state).onExit = Objects.requireNonNull(action, "action");
        return this;
    }

    /**
     * Runs a command each time {@code state} is left, after its exit
     * {@code Runnable}. The next state's enter actions and command start only
     * once this command finishes. Several commands run one after another.
     * <p>
     * When the machine itself ends in {@code state}, nothing is left to
     * drive the command, so it gets a single cycle: it is initialized,
     * executed once, and ended (interrupted if not yet finished). Instant
     * commands such as {@code intake.runOnce(intake::stop)} therefore always
     * complete.
     * <p>
     * Its requirements are added to the machine's (see the class docs), so
     * it interrupts any other command using those subsystems.
     * <p>
     * A lambda or method reference still resolves to
     * {@link #onExit(Enum, Runnable)}.
     */
    public StateMachine<S> onExit(S state, Command command, Command... andThen) {
        spec(state).exitCommand = sequence(command, andThen);
        return this;
    }

    /**
     * Moves from {@code from} to {@code to} when {@code condition} is true.
     * A transition with {@code from == to} re-enters the state (exit, then
     * enter, restarting its command).
     */
    public StateMachine<S> transition(S from, S to, BooleanSupplier condition) {
        Objects.requireNonNull(to, "to");
        Objects.requireNonNull(condition, "condition");
        spec(from).transitions.add(new Transition<>(to, condition));
        return this;
    }

    /**
     * Moves from {@code from} to {@code to} once the {@code from} state's
     * enter command and state command have finished. A state with neither
     * counts as finished as soon as it is entered, which makes it a
     * pass-through state.
     */
    public StateMachine<S> transitionOnFinish(S from, S to) {
        return transition(from, to, () -> commandFinished);
    }

    /**
     * Moves from {@code from} to {@code to} after the machine has been in
     * {@code from} for at least {@code seconds}.
     */
    public StateMachine<S> transitionAfter(S from, double seconds, S to) {
        return transition(from, to, () -> getTimeInState() >= seconds);
    }

    /**
     * Moves from any state to {@code to} when {@code condition} is true.
     * Global transitions are evaluated before state-specific ones, so they
     * are the right tool for overrides and aborts. They never fire while
     * the machine is already in {@code to}.
     */
    public StateMachine<S> transitionFromAny(S to, BooleanSupplier condition) {
        Objects.requireNonNull(to, "to");
        Objects.requireNonNull(condition, "condition");
        globalTransitions.add(new Transition<>(to, condition));
        return this;
    }

    /**
     * Marks states in which the machine finishes (once that state's
     * enter command and command, if any, have finished).
     */
    @SafeVarargs
    public final StateMachine<S> terminal(S... states) {
        for (S state : states) {
            terminalStates.add(state);
        }
        return this;
    }

    /**
     * Adds a listener notified after every transition (not on the initial
     * entry). Useful for telemetry and match logs.
     */
    public StateMachine<S> onTransition(TransitionListener<S> listener) {
        listeners.add(Objects.requireNonNull(listener, "listener"));
        return this;
    }

    // ------------------------------------------------------------------
    // Runtime queries
    // ------------------------------------------------------------------

    /**
     * @return the active state, or null before the machine has started
     */
    public S getState() {
        return current;
    }

    /**
     * @return the state active before the most recent transition, or null
     */
    public S getPreviousState() {
        return previous;
    }

    /**
     * @return seconds since the active state was entered (0 if not started)
     */
    public double getTimeInState() {
        if (current == null) {
            return 0;
        }
        return (RobotClock.nanos() - enterTimeNanos) / 1e9;
    }

    /**
     * @return whether the machine is currently in {@code state}
     */
    public boolean isIn(S state) {
        return current == state;
    }

    /**
     * Returns a supplier that is true while the machine is in
     * {@code state}. Handy for building triggers and decorators, e.g.
     * {@code new Trigger(fsm.in(SCORE))}.
     */
    public BooleanSupplier in(S state) {
        return () -> current == state;
    }

    /**
     * @return whether the active state's enter command and state command
     * have both finished (true at once for a state with neither)
     */
    public boolean isStateCommandFinished() {
        return commandFinished;
    }

    /**
     * Forces an immediate transition to {@code state}, bypassing transition
     * conditions. The normal exit/enter sequence still runs and listeners
     * are notified. Intended for driver overrides and recovery.
     */
    public void forceState(S state) {
        Objects.requireNonNull(state, "state");
        if (current == null) {
            enter(state, null);
        } else {
            moveTo(state);
        }
    }

    // ------------------------------------------------------------------
    // Command lifecycle
    // ------------------------------------------------------------------

    @Override
    public void initialize() {
        previous = null;
        current = null;
        currentSpec = null;
        phase = Phase.IDLE;
        active = null;
        commandFinished = false;
        enter(initialState, null);
    }

    @Override
    public void execute() {
        if (current == null) {
            return;
        }

        driveActive();

        S next = findTransition();
        if (next != null) {
            moveTo(next);
        }
    }

    @Override
    public boolean isFinished() {
        return current != null && terminalStates.contains(current) && phase == Phase.IDLE;
    }

    @Override
    public void end(boolean interrupted) {
        if (current == null) {
            return;
        }
        interruptActive();
        if (currentSpec.onExit != null) {
            currentSpec.onExit.run();
        }
        if (currentSpec.exitCommand != null) {
            runSingleCycle(currentSpec.exitCommand);
        }
    }

    /**
     * @return "StateMachine[STATE]" with the active (or initial) state, so
     * command logs show where the machine is
     */
    @Override
    public String getName() {
        return "StateMachine[" + (current != null ? current : initialState) + "]";
    }

    /**
     * @return the union of every state, enter and exit command's
     * requirements, so the machine holds them all while it runs
     */
    @Override
    public Set<Subsystem> getRequirements() {
        Set<Subsystem> requirements = new LinkedHashSet<>();
        for (StateSpec<S> spec : specs.values()) {
            addRequirements(requirements, spec.command);
            addRequirements(requirements, spec.enterCommand);
            addRequirements(requirements, spec.exitCommand);
        }
        return requirements;
    }

    // ------------------------------------------------------------------
    // Internals
    // ------------------------------------------------------------------

    private StateSpec<S> spec(S state) {
        Objects.requireNonNull(state, "state");
        StateSpec<S> spec = specs.get(state);
        if (spec == null) {
            spec = new StateSpec<>();
            specs.put(state, spec);
        }
        return spec;
    }

    private static void addRequirements(Set<Subsystem> into, Command command) {
        if (command != null) {
            into.addAll(command.getRequirements());
        }
    }

    private static Command sequence(Command first, Command... rest) {
        Objects.requireNonNull(first, "command");
        Objects.requireNonNull(rest, "andThen");
        return rest.length == 0 ? first : first.andThen(rest);
    }

    private static void runSingleCycle(Command command) {
        command.initialize();
        command.execute();
        command.end(!command.isFinished());
    }

    private static final StateSpec<?> EMPTY_SPEC = new StateSpec<>();

    @SuppressWarnings("unchecked")
    private StateSpec<S> specOrEmpty(S state) {
        StateSpec<S> spec = specs.get(state);
        return spec != null ? spec : (StateSpec<S>) EMPTY_SPEC;
    }

    private S findTransition() {
        // Index loops rather than iterators keep the hot path allocation-free.
        for (int i = 0; i < globalTransitions.size(); i++) {
            Transition<S> transition = globalTransitions.get(i);
            if (transition.to != current && transition.condition.getAsBoolean()) {
                return transition.to;
            }
        }
        List<Transition<S>> local = currentSpec.transitions;
        for (int i = 0; i < local.size(); i++) {
            Transition<S> transition = local.get(i);
            if (transition.condition.getAsBoolean()) {
                return transition.to;
            }
        }
        return null;
    }

    private void moveTo(S next) {
        S from = current;
        Command pendingExit = exitCurrent();
        enter(next, pendingExit);
        for (int i = 0; i < listeners.size(); i++) {
            listeners.get(i).onTransition(from, next);
        }
    }

    /** Interrupts the outgoing state and returns its exit command, if any. */
    private Command exitCurrent() {
        interruptActive();
        if (currentSpec.onExit != null) {
            currentSpec.onExit.run();
        }
        previous = current;
        return currentSpec.exitCommand;
    }

    private void enter(S state, Command pendingExit) {
        current = state;
        currentSpec = specOrEmpty(state);
        enterTimeNanos = RobotClock.nanos();
        commandFinished = false;
        if (!start(Phase.EXIT, pendingExit)) {
            beginEnter();
        }
    }

    private void driveActive() {
        if (active == null) {
            return;
        }
        active.execute();
        if (active.isFinished()) {
            active.end(false);
            active = null;
            advance();
        }
    }

    private void advance() {
        switch (phase) {
            case EXIT:
                beginEnter();
                break;
            case ENTER:
                beginState();
                break;
            default:
                finishState();
                break;
        }
    }

    private void beginEnter() {
        if (currentSpec.onEnter != null) {
            currentSpec.onEnter.run();
        }
        if (!start(Phase.ENTER, currentSpec.enterCommand)) {
            beginState();
        }
    }

    private void beginState() {
        if (!start(Phase.STATE, currentSpec.command)) {
            finishState();
        }
    }

    private void finishState() {
        phase = Phase.IDLE;
        commandFinished = true;
    }

    /** Starts {@code command} as the active one; false if there is none. */
    private boolean start(Phase next, Command command) {
        if (command == null) {
            return false;
        }
        phase = next;
        active = command;
        command.initialize();
        return true;
    }

    private void interruptActive() {
        if (active != null) {
            active.end(true);
            active = null;
        }
        phase = Phase.IDLE;
    }
}

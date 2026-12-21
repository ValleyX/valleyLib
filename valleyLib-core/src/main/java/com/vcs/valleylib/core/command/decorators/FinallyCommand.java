package com.vcs.valleylib.core.command.decorators;

import com.vcs.valleylib.core.command.Command;
import com.vcs.valleylib.core.command.CommandWrapper;

public class FinallyCommand extends CommandWrapper {

    private final Runnable action;

    public FinallyCommand(Command inner, Runnable action) {
        super(inner);
        this.action = action;
    }

    /**
     * Ends the wrapped command, then runs the action. The action runs even
     * if the wrapped command's {@code end} throws; that exception is then
     * rethrown.
     */
    @Override
    protected void onEnd(boolean interrupted) {
        try {
            super.onEnd(interrupted);
        } finally {
            action.run();
        }
    }
}
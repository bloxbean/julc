package org.julclang.compiler.uplc.compact;

import org.julclang.core.Constant;
import org.julclang.core.Program;
import org.julclang.core.Term;
import org.julclang.vm.EvalOptions;
import org.julclang.vm.EvalResult;
import org.julclang.vm.ExBudget;
import org.julclang.vm.OptimizationCostProfiles;
import org.julclang.vm.java.CekFrame;
import org.julclang.vm.java.CekMachine;
import org.julclang.vm.java.CekValue;
import org.julclang.vm.java.JavaVmProvider;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;

/**
 * The effectful steps of one run, in order (ADR-079 I3, V2): every saturated builtin call with its arguments, and how the
 * run ended. Constant arguments are written whole, constructors by tag and fields, functions and thunks not at all: what
 * they do is {@link CompactObservation}'s to see.
 * <p>
 * It steps the Java VM's machine and reads its public state before each step, so the VM has nothing in it for this test.
 * The last call of a failing run is the one that failed, with its arguments, if a builtin failed. By I1 that fixes the line
 * the ledger logs for it, which the Java VM does not show.
 */
final class CompactEffects {

    /**
     * The steps, and the failure text if the run failed; {@code complete} is false if it ran out of steps or budget, and
     * {@code failedInCall} is true if the last of the steps is the call that failed.
     */
    record Log(List<String> steps, String failure, boolean complete, boolean failedInCall) {
        /** Whether nothing seen of the two runs differs, as far as both were seen. */
        boolean agrees(Log other) {
            if (complete && other.complete) return equals(other);
            int common = Math.min(steps.size(), other.steps.size());
            boolean prefix = steps.subList(0, common).equals(other.steps.subList(0, common));
            // A run that ended cannot have fewer effects than one that has not yet.
            return prefix && (!complete || steps.size() >= other.steps.size())
                    && (!other.complete || other.steps.size() >= steps.size());
        }

        /**
         * Whether {@code other} is this run without some calls that had succeeded before with the same arguments (I3, D7). A
         * trace is never such a call, and neither is one that failed.
         */
        boolean agreesUpToRepetition(Log other) {
            return agreesUpTo(other, true, false);
        }

        /**
         * Whether {@code other} is this run without some calls that D9 makes at compile time (I3): {@code mkNilData ()},
         * {@code mkNilPairData ()}, and {@code constrData} of a tag in {@code 0..2^31-1}; neither a call that failed.
         */
        boolean agreesUpToFolds(Log other) {
            return agreesUpTo(other, false, true);
        }

        /** {@link #agreesUpToRepetition} and {@link #agreesUpToFolds} both. */
        boolean agreesUpToRepetitionAndFolds(Log other) {
            return agreesUpTo(other, true, true);
        }

        private boolean agreesUpTo(Log other, boolean repetitions, boolean folds) {
            var made = new java.util.HashSet<String>();
            int next = 0;
            for (int i = 0; i < steps.size(); i++) {
                var step = steps.get(i);
                boolean last = failedInCall && i == steps.size() - 1;
                if (next < other.steps.size() && step.equals(other.steps.get(next))) {
                    next++;
                } else if (last || step.startsWith("Trace ")
                        || !(repetitions && made.contains(step)) && !(folds && folded(step))) {
                    return next == other.steps.size() && !other.complete;
                }
                made.add(step);
            }
            return next == other.steps.size() && (!complete || !other.complete || java.util.Objects.equals(failure, other.failure))
                    || !complete;
        }
    }

    /** A call that D9 folds when its arguments are constants: what it makes cannot fail. */
    static boolean folded(String step) {
        String unit = CompactObservation.constant(new Constant.UnitConst());
        if (step.equals("MkNilData " + unit) || step.equals("MkNilPairData " + unit)) return true;
        if (!step.startsWith("ConstrData ")) return false;
        // The tag, as the log writes a constant: its length, a colon, then "integer" and the value in hexadecimal.
        String rest = step.substring("ConstrData ".length());
        int colon = rest.indexOf(':');
        if (colon < 0) return false;
        try {
            int length = Integer.parseInt(rest.substring(0, colon));
            String tag = rest.substring(colon + 1, colon + 1 + length);
            if (!tag.startsWith("integer ")) return false;
            var value = new BigInteger(tag.substring("integer ".length()), 16);
            return value.signum() >= 0 && value.bitLength() <= 31;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static final ExBudget BUDGET = new ExBudget(500_000_000L, 5_000_000L);
    private static final int MAX_EFFECTS = 20_000;

    private CompactEffects() {
    }

    static Log of(Term program) {
        var profile = OptimizationCostProfiles.PLUTUS_V3_PV11_COSTS_V1;
        var vm = new JavaVmProvider();
        vm.setCostModelParams(profile.costModelParameters(), profile.target());
        var run = vm.startStepping(Program.plutusV3(program), profile.target(), List.of(), BUDGET, EvalOptions.DEFAULT);
        var steps = new ArrayList<String>();
        String effect = null;
        while (!run.isFinished() && steps.size() < MAX_EFFECTS) {
            effect = effect(run.machine());
            if (effect != null) steps.add(effect);
            run.step();
        }
        return new Log(List.copyOf(steps), run.result() instanceof EvalResult.Failure failure ? failure.error() : null,
                run.isFinished() && !(run.result() instanceof EvalResult.BudgetExhausted),
                effect != null && run.result() instanceof EvalResult.Failure);
    }

    /** The call the machine's next transition makes, or null. */
    private static String effect(CekMachine machine) {
        if (machine.isComputing() || machine.stackDepth() == 0) return null;
        return switch (machine.frames(1).getFirst()) {
            case CekFrame.ApplyArgFrame(CekValue.VBuiltin builtin) -> call(builtin, machine.currentValue());
            case CekFrame.ValueArgFrame(var argument) ->
                    machine.currentValue() instanceof CekValue.VBuiltin builtin ? call(builtin, argument) : null;
            default -> null;
        };
    }

    private static String call(CekValue.VBuiltin builtin, CekValue last) {
        if (builtin.forcesRemaining() != 0 || builtin.argsRemaining() != 1) return null;
        var text = new StringBuilder(builtin.fun().name());
        builtin.collectedArgs().forEach(argument -> text.append(' ').append(value(argument)));
        return text.append(' ').append(value(last)).toString();
    }

    private static String value(CekValue value) {
        return switch (value) {
            case CekValue.VCon(var constant) -> CompactObservation.constant(constant);
            case CekValue.VConstr(var tag, var fields) -> {
                var text = new StringBuilder("(constr ").append(Long.toUnsignedString(tag));
                fields.forEach(field -> text.append(' ').append(value(field)));
                yield text.append(')').toString();
            }
            case CekValue.VDelay _, CekValue.VLam _, CekValue.VBuiltin _ -> "opaque";
        };
    }
}

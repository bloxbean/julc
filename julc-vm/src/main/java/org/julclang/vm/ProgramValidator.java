package org.julclang.vm;

import org.julclang.core.DefaultFun;
import org.julclang.core.Program;
import org.julclang.core.Term;

import java.util.ArrayDeque;

/** Protocol-aware validation performed before CEK execution. */
public final class ProgramValidator {

    private ProgramValidator() {
    }

    public static void validate(Program program, ProtocolFeatureProfile profile) {
        profile.validateProgramVersion(program);
        checkTerms(program, profile, true);
    }

    /** Serialized-script checks. Availability of the program version and scope are evaluation checks. */
    public static void validateDecoded(Program program, ProtocolFeatureProfile profile) {
        checkTerms(program, profile, false);
    }

    private static void checkTerms(Program program, ProtocolFeatureProfile profile, boolean evaluating) {
        boolean dijkstra = profile.target().protocolVersion().major() >= 12;
        boolean fullScope = evaluating && dijkstra;
        // Legacy callers check availability separately from structural decoding. Preserve that
        // contract for the existing vocabulary, but never decode new batch 7 tags before PV12.
        boolean legacyDecode = !evaluating && !dijkstra;
        var programVersion = UplcVersion.from(program);
        record Scoped(Term term, int depth) {}
        var pending = new ArrayDeque<Scoped>();
        pending.push(new Scoped(program.term(), 0));

        while (!pending.isEmpty()) {
            var current = pending.pop();
            int depth = current.depth();
            switch (current.term()) {
                case Term.Var variable -> {
                    int index = variable.name().index();
                    if (fullScope && (index < 1 || index > depth))
                        throw new UnsupportedLedgerTargetException("Free variable at de Bruijn index " + index);
                }
                case Term.Const _, Term.Error _ -> {
                }
                case Term.Builtin builtin -> {
                    if ((!legacyDecode || builtin.fun().flatCode() >= DefaultFun.MultiIndexArray.flatCode())
                            && !profile.isBuiltinAvailable(builtin.fun())) {
                        throw new UnsupportedLedgerTargetException(
                                "Builtin " + builtin.fun() + " is not available for "
                                        + profile.target());
                    }
                }
                case Term.Lam lam -> pending.push(new Scoped(lam.body(), depth + 1));
                case Term.Apply apply -> {
                    pending.push(new Scoped(apply.argument(), depth));
                    pending.push(new Scoped(apply.function(), depth));
                }
                case Term.Force force -> pending.push(new Scoped(force.term(), depth));
                case Term.Delay delay -> pending.push(new Scoped(delay.term(), depth));
                case Term.Constr constr -> {
                    if (!legacyDecode) requireConstrAndCase(programVersion);
                    for (var field : constr.fields()) pending.push(new Scoped(field, depth));
                }
                case Term.Case caseTerm -> {
                    if (!legacyDecode) requireConstrAndCase(programVersion);
                    for (var branch : caseTerm.branches()) pending.push(new Scoped(branch, depth));
                    pending.push(new Scoped(caseTerm.scrutinee(), depth));
                }
            }
        }
    }

    private static void requireConstrAndCase(UplcVersion programVersion) {
        if (!programVersion.supportsConstrAndCase()) {
            throw new UnsupportedLedgerTargetException(
                    "Constr/Case terms require UPLC 1.1.0; program uses " + programVersion);
        }
    }
}

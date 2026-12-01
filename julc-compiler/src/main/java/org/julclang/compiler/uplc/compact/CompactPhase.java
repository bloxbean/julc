package org.julclang.compiler.uplc.compact;

import org.julclang.compiler.CompactReport;
import org.julclang.compiler.CompactReport.Emitted;
import org.julclang.compiler.CompactReport.Size;
import org.julclang.compiler.CompactReport.Step;
import org.julclang.compiler.CompilationContext;
import org.julclang.core.Program;
import org.julclang.core.Term;
import org.julclang.core.flat.UplcFlatEncoder;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Optional;

/**
 * The script-size rules of ADR-079 (D10), on the finished program of {@code PV11_SAFE}. None of the optimizer's passes runs
 * in it or after it: its constant folding and purity analysis know the PV11 operand limits only as far as their tables
 * do, and after inlining they would be asked about programs they have never seen (ADR-079 F4).
 * <p>
 * Each rule proves itself from the term alone, and is applied only to an {@linkplain LedgerEligibility eligible} program.
 * A program that is not, a source-map build, and a result that is not smaller stay as {@code PV11_SAFE} made them.
 */
public final class CompactPhase {

    /**
     * The rules of the compact level, which {@code CompilerOptions.disableOptimizationRule} accepts at that level only, in
     * the order they run.
     */
    public static final List<String> RULES = List.of();

    private CompactPhase() {
    }

    /** A rewritten program and what rewrote it. */
    private record Rewritten(Program program, List<Step> steps) {
    }

    /**
     * The program a compilation is to return whose {@code PV11_SAFE} result is {@code safe}: the smaller of that and what the
     * rules make of it (I6). Records the report. Where the rules do not apply, it does nothing.
     * <p>
     * The two differ in nothing but the UPLC, so they have one compilation, with its diagnostics, provenance and everything a
     * caller's lookup is asked. I6's fork into two is for a rule that lowers differently, and there is none yet (D3).
     */
    public static Program run(Program safe, CompilationContext context) {
        if (!context.compactRulesApply()) return safe;
        var ineligible = ineligible(safe, context);
        if (ineligible.isPresent()) {
            context.recordCompactReport(notRewritten(safe, ineligible.get()));
            return safe;
        }
        var rewritten = rewrite(safe, context);
        var report = compare(safe, rewritten.program(), rewritten.steps(), context);
        context.recordCompactReport(report);
        return report.emitted() == Emitted.COMPACT ? rewritten.program() : safe;
    }

    /** Why no rule may rewrite {@code program}, if none may. */
    private static Optional<String> ineligible(Program program, CompilationContext context) {
        return LedgerEligibility.problem(program, context);
    }

    /** The report of a program that no rule may rewrite. */
    private static CompactReport notRewritten(Program safe, String ineligible) {
        var size = measured(safe);
        return new CompactReport(Emitted.PV11_SAFE, ineligible, size, size, List.of());
    }

    /**
     * The report on two results of which the first is eligible. The compact one is to be returned if it is smaller, and
     * eligible in its turn.
     */
    static CompactReport compare(Program safe, Program compact, List<Step> steps, CompilationContext context) {
        var ineligible = ineligible(compact, context).orElse(null);
        var safeSize = size(safe);
        var compactSize = measured(compact);
        boolean emitted = ineligible == null && compactSize.flatBytes() < safeSize.flatBytes();
        return new CompactReport(emitted ? Emitted.COMPACT : Emitted.PV11_SAFE, ineligible, safeSize, compactSize, steps);
    }

    private static Rewritten rewrite(Program safe, CompilationContext context) {
        return new Rewritten(safe, List.of());
    }

    /** The size of a program, or null if a constant of it is nested too deeply, or too large, to be encoded. */
    private static Size measured(Program program) {
        return LedgerEligibility.measurable(program) ? size(program) : null;
    }

    static Size size(Program program) {
        return new Size(UplcFlatEncoder.encodeProgram(program).length, nodes(program.term()));
    }

    private static int nodes(Term root) {
        int nodes = 0;
        var pending = new ArrayDeque<Term>();
        pending.push(root);
        while (!pending.isEmpty()) {
            nodes++;
            switch (pending.pop()) {
                case Term.Lam(_, var body) -> pending.push(body);
                case Term.Apply(var function, var argument) -> {
                    pending.push(function);
                    pending.push(argument);
                }
                case Term.Force(var inner) -> pending.push(inner);
                case Term.Delay(var inner) -> pending.push(inner);
                case Term.Constr(_, var fields) -> fields.forEach(pending::push);
                case Term.Case(var scrutinee, var branches) -> {
                    pending.push(scrutinee);
                    branches.forEach(pending::push);
                }
                case Term.Var _, Term.Const _, Term.Builtin _, Term.Error _ -> { }
            }
        }
        return nodes;
    }
}

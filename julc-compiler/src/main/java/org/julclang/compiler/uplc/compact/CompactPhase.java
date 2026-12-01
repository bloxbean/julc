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
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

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
    public static final List<String> RULES = List.of(SingleUseInline.RULE, CaseSimplify.RULE);

    /**
     * The rounds of D10, at most. Every rule is sound alone, so stopping after any round is; a chain that needs more rounds
     * is left as it is. The number is fixed, so the output depends on the program only.
     */
    static final int ROUNDS = 12;

    private CompactPhase() {
    }

    /** A rewritten term and what rewrote it. */
    record Rewritten(Term term, List<Step> steps) {
    }

    /** Told each walk that changed the program, for the tests: what it read, where it applied, and what it made. */
    interface Observer {
        Observer NONE = (rule, walk, before, sites, after) -> { };

        void walked(String rule, String walk, Term before, List<Integer> sites, Term after);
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
        var rules = RULES.stream().filter(context::ruleEnabled).collect(Collectors.toUnmodifiableSet());
        var rewritten = rewrite(safe.term(), rules, Observer.NONE);
        var compact = new Program(safe.major(), safe.minor(), safe.patch(), rewritten.term());
        var report = compare(safe, compact, rewritten.steps(), context);
        context.recordCompactReport(report);
        return report.emitted() == Emitted.COMPACT ? compact : safe;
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

    /** {@code term}, which must be closed, after {@code rules}. */
    static Rewritten rewrite(Term term, Set<String> rules, Observer observer) {
        var steps = new ArrayList<Step>();
        Node program = Node.of(term);
        for (int round = 0; round < ROUNDS; round++) {
            int before = steps.size();
            if (rules.contains(SingleUseInline.RULE)) {
                for (var walk : SingleUseInline.Walk.values()) {
                    var result = SingleUseInline.run(walk, program);
                    program = walked(SingleUseInline.RULE, walk.name(), program, result, steps, observer);
                }
            }
            if (rules.contains(CaseSimplify.RULE)) {
                program = walked(CaseSimplify.RULE, "TABLE", program, CaseSimplify.run(program), steps, observer);
            }
            if (steps.size() == before) break;
        }
        return new Rewritten(steps.isEmpty() ? term : Node.term(program), steps);
    }

    /** The program after a walk, which is recorded if it changed anything. */
    private static Node walked(String rule, String walk, Node before, Walked result, List<Step> steps, Observer observer) {
        if (result.sites().isEmpty()) return before;
        Term after = Node.term(result.program());
        steps.add(new Step(rule, result.sites(), size(after)));
        if (observer != Observer.NONE) observer.walked(rule, walk, Node.term(before), result.sites(), after);
        return result.program();
    }

    /** A program after a walk, and where the walk applied, as pre-order node numbers of the program before it. */
    record Walked(Node program, List<Integer> sites) {
    }

    private static int size(Term term) {
        return UplcFlatEncoder.encodeProgram(Program.plutusV3(term)).length;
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

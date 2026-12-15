package org.julclang.compiler.uplc.compact;

import org.julclang.compiler.CompilationContext;
import org.julclang.compiler.CompilerOptions;
import org.julclang.compiler.OptimizationLevel;
import org.julclang.core.DefaultFun;
import org.julclang.core.Program;
import org.julclang.core.Term;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.HashSet;
import java.util.List;

import static org.julclang.compiler.uplc.compact.CompactPrograms.*;
import static org.julclang.compiler.uplc.compact.TestTerms.Z;
import static org.junit.jupiter.api.Assertions.*;

class CompactSelectionTest {
    private static final List<String> IDS = List.of(DirectRecursion.RULE, LeadingUnits.PREFIX_RULE,
            SingleUseInline.LOOP_INPUT_RULE);

    private static CompilationContext context(List<String> enabled) {
        var options = new CompilerOptions().setOptimizationLevel(OptimizationLevel.PV11_COMPACT);
        enabled.forEach(options::enableCompactExperiment);
        return CompilationContext.resolve(options);
    }

    // A branching step with many direct calls grows if each call becomes a self-application.
    // The separate field read still benefits from the alternative D7 traversal.
    private static Program mixed() {
        var x = Term.var(1);
        var recurse = call(Term.var(2), integer(0));
        var tree = new Term.Constr(0, Collections.nCopies(24, recurse));
        var step = Term.lam("self", Term.lam("n", Term.case_(x, data(0), tree)));
        // Keep the builder shared so D6 does not pull a literal builder's let out of the application.
        var lookup = let(trace("argument", integer(0)), call(Term.var(2), step, x));
        var read = call(Term.var(3), call(Term.var(2), call(Term.var(2), x)));
        var field = let(Term.force(Term.builtin(DefaultFun.HeadList)),
                let(Term.force(Term.builtin(DefaultFun.TailList)),
                        Term.lam("xs", new Term.Constr(0, List.of(read, read, read)))));
        return Program.plutusV3(let(Z, new Term.Constr(0, List.of(lookup, field, lookup))));
    }

    @Test
    void profitableSubsetWinsEvenWhenTheFullCombinationLoses() {
        var input = mixed();
        var ctx = context(IDS);
        var result = CompactPhase.run(input, ctx);
        assertEquals(result, CompactPhase.run(input, context(IDS.reversed())));
        assertTrue(CompactPhase.size(result).flatBytes() < CompactPhase.size(
                CompactPhase.run(input, context(List.of()))).flatBytes());
        var steps = ctx.compactReport().steps();
        assertTrue(steps.stream().noneMatch(s -> s.rule().equals(DirectRecursion.RULE)));
        assertTrue(steps.stream().anyMatch(s -> s.rule().equals(LeadingUnits.PREFIX_RULE)));
        assertTrue(steps.stream().anyMatch(s -> s.rule().equals(SingleUseInline.LOOP_INPUT_RULE)), steps::toString);
        CompactOracles.assertSameUpToRepetition(input.term(), result.term(), () -> "subset");
    }

    @Test
    void everySelectionReturnsASmallestEligibleResultAndHonorsDisables() {
        var input = mixed();
        for (int enabled = 0; enabled < 8; enabled++) {
            var options = new CompilerOptions().setOptimizationLevel(OptimizationLevel.PV11_COMPACT);
            for (int i = 0; i < 3; i++) {
                options.enableCompactExperiment(IDS.get(i));
                if ((enabled & (1 << i)) == 0) options.disableOptimizationRule(IDS.get(i));
            }
            int minimum = CompactPhase.size(input).flatBytes();
            for (int subset = 0; subset < 8; subset++) {
                if ((subset & enabled) != subset) continue;
                var rules = new HashSet<>(CompactPhase.RULES);
                for (int i = 0; i < 3; i++) if ((subset & (1 << i)) != 0) rules.add(IDS.get(i));
                var rewritten = CompactPhase.rewrite(input.term(), rules, CompactPhase.Observer.NONE);
                var trial = Program.plutusV3(rewritten.term());
                assertTrue(CompactPhase.eligible(trial, CompilationContext.resolve(options)));
                minimum = Math.min(minimum, CompactPhase.size(trial).flatBytes());
            }
            var ctx = CompilationContext.resolve(options);
            assertEquals(minimum, CompactPhase.size(CompactPhase.run(input, ctx)).flatBytes());
            assertTrue(ctx.compactReport().steps().stream().noneMatch(s -> options.getDisabledOptimizationRules().contains(s.rule())));
        }
    }

    @Test
    void ordinaryCompactWinsATie() {
        var term = call(Term.force(Term.builtin(DefaultFun.HeadList)), Term.var(1));
        var input = Program.plutusV3(Term.lam("xs", new Term.Constr(0, List.of(term, term, term))));
        var plain = context(List.of());
        var selected = context(IDS);
        assertEquals(CompactPhase.run(input, plain), CompactPhase.run(input, selected));
        assertEquals(plain.compactReport(), selected.compactReport());
        assertTrue(plain.compactReport().steps().stream().anyMatch(s -> s.rule().equals(LeadingUnits.RULE)));
    }
}

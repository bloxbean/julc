package org.julclang.compiler.uplc.compact;

import org.julclang.compiler.CompilationContext;
import org.julclang.compiler.CompilerOptions;
import org.julclang.compiler.OptimizationLevel;
import org.julclang.compiler.uplc.UplcOptimizer;
import org.julclang.core.DefaultFun;
import org.julclang.core.Program;
import org.julclang.core.Term;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.julclang.compiler.uplc.compact.CompactPrograms.*;
import static org.junit.jupiter.api.Assertions.*;

class ProjectionPrefixTest {
    private static final Term HEAD = Term.force(Term.builtin(DefaultFun.HeadList));
    private static final Term TAIL = Term.force(Term.builtin(DefaultFun.TailList));
    private static final Term X = Term.var(1);

    private static Term fields(Term... terms) {
        return new Term.Constr(0, List.of(terms));
    }

    private static Term read() {
        return call(HEAD, call(Term.var(2), call(Term.var(2), X)));
    }

    private static Term script(Term body) {
        return let(TAIL, Term.lam("xs", body));
    }

    private static Term rewrite(Term before) {
        return Node.term(LeadingUnits.run(Node.of(before), true).program());
    }

    @Test
    void longerReadPaysEvenWhenTheAliasAloneWouldNot() {
        var before = script(fields(read(), read(), read()));
        var after = rewrite(before);
        assertTrue(UplcOptimizer.alphaEquals(script(let(read(), fields(X, X, X))), after));
        var good = cons(data(3), cons(data(2), cons(data(1), nil())));
        for (var arg : List.of(good, nil(), cons(data(1), nil()), call(TAIL, good), integer(3))) {
            CompactOracles.assertSameUpToRepetition(call(before, arg), call(after, arg), () -> "field");
        }
        var old = CompactOracles.successBudget(call(before, good));
        var reduced = CompactOracles.successBudget(call(after, good));
        assertTrue(reduced.cpuSteps() < old.cpuSteps());
        assertTrue(reduced.memoryUnits() < old.memoryUnits());
    }

    @Test
    void compactKeepsTheSmallerTraversalAndHonorsBothSwitches() {
        // After an inner binding the remaining alias call is only three steps.
        Term aliased = call(Term.var(3), call(Term.var(2), call(Term.var(2), X)));
        var safe = Program.plutusV3(let(HEAD, script(fields(aliased, aliased, aliased))));
        var options = new CompilerOptions().setOptimizationLevel(OptimizationLevel.PV11_COMPACT);
        var normal = CompactPhase.run(safe, CompilationContext.resolve(options));
        var ctx = CompilationContext.resolve(options.enableCompactExperiment(LeadingUnits.PREFIX_RULE));
        var result = CompactPhase.run(safe, ctx);
        assertTrue(ctx.compactReport().steps().stream().anyMatch(s -> s.rule().equals(LeadingUnits.PREFIX_RULE)));
        assertTrue(CompactPhase.size(result).flatBytes() < CompactPhase.size(normal).flatBytes());
        options.disableOptimizationRule(LeadingUnits.PREFIX_RULE);
        assertEquals(normal, CompactPhase.run(safe, CompilationContext.resolve(options)));
        var noSharing = new CompilerOptions().setOptimizationLevel(OptimizationLevel.PV11_COMPACT)
                .disableOptimizationRule(LeadingUnits.RULE);
        var disabled = CompactPhase.run(safe, CompilationContext.resolve(noSharing));
        assertEquals(disabled, CompactPhase.run(safe, CompilationContext.resolve(
                noSharing.enableCompactExperiment(LeadingUnits.PREFIX_RULE))));
    }

    @Test
    void noMovementAcrossEffectsOrBetweenDifferentBindings() {
        var bad = call(Term.force(HEAD), X);
        for (var term : List.of(script(fields(trace("first", integer(1)), read(), read())),
                script(fields(Term.error(), read(), read())), script(fields(bad, bad)),
                script(fields(read(), Term.lam("xs", call(HEAD, call(Term.var(3), call(Term.var(3), X)))))),
                script(Term.case_(bool(true), read(), read())))) {
            assertTrue(LeadingUnits.run(Node.of(term), true).sites().isEmpty());
            CompactOracles.assertSame(call(term, nil()), call(rewrite(term), nil()), () -> "guard");
        }
    }

    @Test
    void sharingTheWholeReadCanLoseAnInnerBinding() {
        var tail = call(TAIL, X);
        var read = call(HEAD, tail);
        var original = Term.lam("xs", fields(read, read, read, tail));
        var ordinary = Node.term(LeadingUnits.run(Node.of(original), false).program());
        var prefix = rewrite(original);
        var good = cons(data(2), cons(data(1), nil()));
        for (var xs : List.of(good, nil(), cons(data(1), nil()))) {
            CompactOracles.assertSameUpToRepetition(call(original, xs), call(ordinary, xs), () -> "ordinary");
            CompactOracles.assertSameUpToRepetition(call(original, xs), call(prefix, xs), () -> "lost tail");
        }
        var before = CompactOracles.successBudget(call(ordinary, good));
        var after = CompactOracles.successBudget(call(prefix, good));
        assertTrue(after.cpuSteps() > before.cpuSteps() + 48_000, before + " -> " + after);
        assertTrue(after.memoryUnits() > before.memoryUnits(), before + " -> " + after);
    }

    @Test
    void oneReachedSitePaysAtMostTheExistingThreeSteps() {
        var guard = call(DefaultFun.EqualsData, read(), data(1));
        var before = script(Term.case_(guard, read(), data(7)));
        var good = cons(data(3), cons(data(2), cons(data(1), nil())));
        var old = CompactOracles.successBudget(call(before, good));
        var now = CompactOracles.successBudget(call(rewrite(before), good));
        assertEquals(old.cpuSteps() + 48_000, now.cpuSteps());
        assertEquals(old.memoryUnits() + 300, now.memoryUnits());
    }

    @Test
    void expandingEveryBindingRecoversTheProgramAndItsEffects() {
        int changes = 0;
        for (var program : CompactOracles.programs(15_000_000, 1_000)) {
            var rewritten = LeadingUnits.run(Node.of(program), true);
            if (rewritten.sites().isEmpty()) continue;
            changes++;
            var result = Node.term(rewritten.program());
            var undo = new CompactReplay.Units();
            var expanded = undo.expand(result, List.of());
            assertEquals(rewritten.sites().size(), undo.count);
            assertTrue(UplcOptimizer.alphaEquals(CompactReplay.withoutAliases(program), CompactReplay.withoutAliases(expanded)));
            CompactOracles.assertSameUpToRepetition(program, result, () -> "prefix");
        }
        assertTrue(changes > 20);
    }
}

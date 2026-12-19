package org.julclang.compiler.uplc.compact;

import org.julclang.compiler.CompilationContext;
import org.julclang.compiler.CompilerOptions;
import org.julclang.compiler.uplc.UplcOptimizer;
import org.julclang.core.DefaultFun;
import org.julclang.core.Program;
import org.julclang.core.Term;
import org.julclang.core.flat.UplcFlatDecoder;
import org.julclang.core.flat.UplcFlatEncoder;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.julclang.compiler.uplc.compact.CompactPrograms.*;
import static org.julclang.compiler.uplc.compact.TestTerms.Z;
import static org.junit.jupiter.api.Assertions.*;

class DirectRecursionTest {
    private static final Term X = Term.var(1);
    private static final Term SELF = Term.var(2);

    private static Term step(Term body) {
        // Deliberately give both parameters the same display name.
        return Term.lam("x", Term.lam("x", body));
    }

    private static Term countdown(Term base) {
        return step(Term.case_(call(DefaultFun.EqualsInteger, X, integer(0)),
                call(SELF, trace("next", call(DefaultFun.SubtractInteger, X, integer(1)))), base));
    }

    private static Term changed(Term before) {
        var result = DirectRecursion.run(Node.of(before));
        assertEquals(1, result.sites().size());
        var after = Node.term(result.program());
        assertTrue(UplcOptimizer.alphaEquals(CompactReplay.direct(before, result.sites()), after));
        CompactOracles.assertSame(before, after, () -> "fixed point");
        return after;
    }

    @Test
    void replayRejectsAnIncorrectSiteAnEscapeAndAMissingSelfApplication() {
        var input = call(Z, countdown(X));
        assertThrows(AssertionError.class, () -> CompactReplay.direct(input, List.of(2)));
        assertThrows(AssertionError.class, () -> CompactReplay.direct(call(Z, step(SELF)), List.of(1)));
        assertThrows(AssertionError.class, () -> CompactReplay.direct(call(Z, effectfulStep(SELF)), List.of(1)));
        var broken = call(Term.lam("f", call(X, X)), countdown(X));
        assertFalse(UplcOptimizer.alphaEquals(broken, CompactReplay.direct(input, List.of(1))));
    }

    @Test
    void recursionPreservesTracesStrictArgumentsAndFailures() {
        for (int n = 0; n < 20; n++) {
            var before = call(Z, countdown(trace("stop", X)), trace("initial", integer(n)));
            var after = changed(before);
            assertTrue(CompactOracles.successBudget(after).cpuSteps() < CompactOracles.successBudget(before).cpuSteps());
        }
        changed(call(Z, countdown(Term.error()), integer(3)));
        changed(call(Z, countdown(X), call(DefaultFun.UnBData, integer(3))));
        changed(call(Z, countdown(X), let(trace("before", integer(9)), Term.error())));
        changed(call(Z, countdown(Term.delay(trace("delayed", X))), integer(2)));
        changed(call(Z, countdown(Term.lam("x", trace("partial", X))), integer(1)));
    }

    @Test
    void sharedCombinatorRequiresEveryUseToQualify() {
        var left = call(X, countdown(integer(4)), integer(3));
        var right = call(X, countdown(integer(5)), integer(1));
        changed(let(Z, call(DefaultFun.AddInteger, left, right)));
        for (var other : List.of(X, call(X, integer(42)), call(X, step(SELF)), call(X, step(call(X, SELF))))) {
            var term = let(Z, call(DefaultFun.AddInteger, left, other));
            assertTrue(DirectRecursion.run(Node.of(term)).sites().isEmpty());
        }
    }

    @Test
    void neitherAnEscapeNorANearMissIsAProof() {
        var good = ((Term.Apply) ((Term.Lam) Z).body()).function();
        var bad = Term.lam("x", call(SELF, Term.lam("x", call(SELF, X, X))));
        for (var wrong : List.of(Term.lam("f", call(bad, good)), Term.lam("f", call(good, bad)),
                Term.lam("f", call(good, Term.delay(good))))) {
            assertTrue(DirectRecursion.run(Node.of(call(wrong, countdown(X)))).sites().isEmpty());
        }
        for (var arg : List.of(Term.lam("x", call(X, integer(1))), step(SELF), step(call(X, SELF)),
                step(Term.case_(X, call(SELF, X), SELF)), step(call(X, X)))) {
            assertTrue(DirectRecursion.run(Node.of(call(Z, arg))).sites().isEmpty());
        }
    }

    @Test
    void anEffectBeforeTheSecondLambdaWouldMoveAheadOfTheArgument() {
        var before = call(Z, effectfulStep(SELF), integer(1));
        assertTrue(DirectRecursion.run(Node.of(before)).sites().isEmpty());
        // Mutant: specialize despite the trace between the two lambdas.
        var twice = Term.lam("f", call(X, X));
        var unsafe = call(twice, effectfulStep(call(SELF, SELF)), integer(1));
        assertEquals(List.of("build", "argument", "build"), CompactObservation.of(before).traces());
        assertEquals(List.of("build", "build", "argument"), CompactObservation.of(unsafe).traces());
        assertThrows(AssertionError.class, () -> CompactOracles.assertSame(before, unsafe, () -> "unguarded step"));
    }

    private static Term effectfulStep(Term recur) {
        var body = Term.case_(call(DefaultFun.EqualsInteger, X, integer(0)),
                call(recur, trace("argument", integer(0))), X);
        return Term.lam("self", trace("build", Term.lam("x", body)));
    }

    @Test
    void generatedRecursiveProgramsPreserveEffectsAcrossCompactCombinations() {
        // Generate once and test every subset of the four ordinary UPLC rules.
        int exercised = 0;
        for (int seed = 86_000; seed < 87_000; seed++) {
            var source = CompactPrograms.program(seed);
            var direct = DirectRecursion.run(Node.of(source));
            if (direct.sites().isEmpty()) continue;
            String label = "seed " + seed;
            var after = Node.term(direct.program());
            assertTrue(UplcOptimizer.alphaEquals(CompactReplay.direct(source, direct.sites()), after), label);
            CompactOracles.assertSame(source, after, () -> label);
            var input = Program.plutusV3(source);
            boolean eligible = CompactPhase.eligible(input, CompilationContext.resolve(new CompilerOptions()));
            for (int mask = 0; mask < 1 << CompactPhase.RULES.size(); mask++) {
                var options = new CompilerOptions();
                for (int i = 0; i < CompactPhase.RULES.size(); i++) {
                    if ((mask & (1 << i)) == 0) options.disableOptimizationRule(CompactPhase.RULES.get(i));
                }
                var context = CompilationContext.resolve(options);
                var current = CompactPhase.run(input, context);
                var previous = CompactPhase.run(input, CompilationContext.resolve(
                        options.disableOptimizationRule(DirectRecursion.RULE)));
                // The generator also produces ill-typed list constants. Neither trial may
                // rewrite these, even when a recursive call elsewhere is easy to simplify.
                if (!eligible) {
                    assertSame(input, current, label);
                    assertSame(input, previous, label);
                    assertNotNull(context.compactReport().ineligible(), label);
                    assertTrue(context.compactReport().steps().isEmpty(), label);
                    continue;
                }
                var bytes = UplcFlatEncoder.encodeProgram(current);
                var old = UplcFlatEncoder.encodeProgram(previous);
                String path = label + " mask " + mask;
                if (context.compactReport().steps().stream().anyMatch(s -> s.rule().equals(DirectRecursion.RULE))) {
                    assertTrue(bytes.length < old.length, path);
                    exercised++;
                } else {
                    assertArrayEquals(old, bytes, path);
                }
                var decoded = UplcFlatDecoder.decodeProgram(bytes);
                assertTrue(TestTerms.closed(decoded.term()), path);
                assertEquals(CompactObservation.Verdict.SAME,
                        CompactObservation.compare(previous.term(), decoded.term()), path);
            }
        }
        assertTrue(exercised > 100, "direct recursion must actually win in generated programs");
    }

    @Test
    void nestedRecursionKeepsBothSelfReferencesAndOuterArgument() {
        // The inner base calls the outer step with the decremented outer argument.
        // Same display names, four binders. A swapped self reference changes the answer.
        var outerCall = call(Term.var(4), call(DefaultFun.SubtractInteger, Term.var(3), integer(1)));
        var both = step(Term.case_(call(DefaultFun.EqualsInteger, X, integer(0)),
                call(Z, countdown(trace("outer", outerCall)), integer(2)), integer(42)));
        var source = call(Z, both, integer(3));
        var direct = DirectRecursion.run(Node.of(source));
        assertEquals(2, direct.sites().size());
        var output = Node.term(direct.program());
        assertTrue(UplcOptimizer.alphaEquals(CompactReplay.direct(source, direct.sites()), output));
        CompactOracles.assertSame(source, output, () -> "nested");
        assertEquals(CompactObservation.Verdict.SAME, CompactObservation.compare(source, output));
        // Strict trace evaluates the outer call first, so the three outer traces unwind last.
        assertEquals(List.of("next", "next", "next", "next", "next", "next", "outer", "outer", "outer"),
                CompactObservation.of(output).traces());
    }

    @Test
    void deepProgramHasNoRecursiveJavaWalk() {
        Term term = call(Z, countdown(X), integer(1));
        for (int i = 0; i < 20_000; i++) term = Term.delay(term);
        var result = DirectRecursion.run(Node.of(term));
        assertEquals(List.of(20_002), result.sites());
        assertDoesNotThrow(() -> Node.term(result.program()));
    }
}

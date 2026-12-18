package org.julclang.compiler.uplc.compact;

import org.julclang.core.DefaultFun;
import org.julclang.core.Term;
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
        CompactOracles.assertSame(before, after, () -> "fixed point");
        return after;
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
    void deepProgramHasNoRecursiveJavaWalk() {
        Term term = call(Z, countdown(X), integer(1));
        for (int i = 0; i < 20_000; i++) term = Term.delay(term);
        var result = DirectRecursion.run(Node.of(term));
        assertEquals(List.of(20_002), result.sites());
        assertDoesNotThrow(() -> Node.term(result.program()));
    }
}

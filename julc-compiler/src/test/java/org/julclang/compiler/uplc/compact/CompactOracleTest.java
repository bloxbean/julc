package org.julclang.compiler.uplc.compact;

import org.julclang.compiler.uplc.UplcOptimizer;
import org.julclang.core.Constant;
import org.julclang.core.DefaultFun;
import org.julclang.core.DefaultUni;
import org.julclang.core.Term;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.function.UnaryOperator;

import static org.julclang.compiler.uplc.compact.CompactPrograms.add;
import static org.julclang.compiler.uplc.compact.CompactPrograms.bool;
import static org.julclang.compiler.uplc.compact.CompactPrograms.call;
import static org.julclang.compiler.uplc.compact.CompactPrograms.constant;
import static org.julclang.compiler.uplc.compact.CompactPrograms.integer;
import static org.julclang.compiler.uplc.compact.CompactPrograms.let;
import static org.julclang.compiler.uplc.compact.CompactPrograms.trace;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * ADR-079's oracles, each shown to fail before any rule rests on it (M0): the observation (I1) and the effect log (I3, V2)
 * tell programs apart that differ, and random programs (V5), with no help from the directed ones, catch rewrites that each
 * break one side condition of a rule.
 */
class CompactOracleTest {

    /** Random programs tried against each unsound rewrite; every one is caught well before. */
    private static final int PROGRAMS = 6_000;

    private static final Term UNIT = constant(Constant.unit());

    @Test
    void theObservationTellsDifferentResultsApart() {
        var pairs = List.of(
                pair(integer(1), integer(2)),
                pair(constant(Constant.string("1")), integer(1)),
                pair(new Term.Constr(2, List.of(integer(5))), new Term.Constr(3, List.of(integer(5)))),
                pair(new Term.Constr(0, List.of()), new Term.Constr(1L << 32, List.of())),
                pair(new Term.Constr(64, List.of(integer(1))), new Term.Constr(64, List.of(integer(2)))),
                pair(new Term.Constr(1_500, List.of(integer(1))), new Term.Constr(1_500, List.of(integer(2)))),
                pair(new Term.Constr(1L << 40, List.of(Term.delay(integer(1)))), new Term.Constr(1L << 40, List.of(Term.delay(integer(2))))),
                pair(Term.lam("x", call(DefaultFun.LessThanInteger, Term.var(1), integer(5))),
                        Term.lam("x", call(DefaultFun.LessThanInteger, Term.var(1), integer(3)))),
                pair(Term.lam("x", call(DefaultFun.AppendByteString, Term.var(1), constant(Constant.byteString(new byte[] {1})))),
                        Term.lam("x", call(DefaultFun.AppendByteString, Term.var(1), constant(Constant.byteString(new byte[] {2}))))),
                pair(Term.lam("x", new Term.Case(Term.var(1), List.of(Term.lam("f", integer(1))))),
                        Term.lam("x", new Term.Case(Term.var(1), List.of(Term.lam("f", integer(2)))))),
                pair(Term.lam("x", call(DefaultFun.AddInteger, Term.var(1), integer(0))), Term.lam("x", Term.var(1))),
                pair(new Term.Constr(0, List.of(integer(5))), new Term.Constr(0, List.of(integer(6)))),
                pair(new Term.Constr(0, List.of(integer(5), integer(6))), new Term.Constr(0, List.of(integer(6), integer(5)))),
                pair(new Term.Constr(3, List.of(integer(5), Term.delay(integer(6)))),
                        new Term.Constr(3, List.of(integer(5), Term.delay(integer(7))))),
                pair(Term.delay(integer(0)), Term.delay(Term.error())),
                pair(Term.delay(Term.delay(UNIT)), Term.delay(Term.delay(Term.error()))),
                pair(Term.delay(integer(0)), Term.lam("x", integer(0))),
                pair(Term.lam("x", Term.lam("y", Term.var(1))), Term.lam("x", Term.lam("y", Term.var(2)))),
                pair(Term.lam("x", trace("a, b", UNIT)), Term.lam("x", trace("b", trace("a", UNIT)))),
                pair(Term.lam("x", trace("a", trace("b", UNIT))), Term.lam("x", trace("b", trace("a", UNIT)))),
                pair(trace("a", UNIT), UNIT),
                pair(after("a", after("b", Term.error())), after("a", Term.error())),
                pair(Term.error(), UNIT),
                pair(Term.builtin(DefaultFun.AddInteger), Term.builtin(DefaultFun.SubtractInteger)),
                pair(strings("a", "b"), strings("a], StringConst[value=b")),
                pair(constant(new Constant.ArrayConst(DefaultUni.INTEGER, List.of(Constant.integer(1), Constant.integer(2)))),
                        constant(new Constant.ArrayConst(DefaultUni.INTEGER, List.of(Constant.integer(1))))),
                pair(constant(new Constant.ListConst(DefaultUni.INTEGER, List.of())),
                        constant(new Constant.ListConst(DefaultUni.BOOL, List.of()))),
                pair(constant(CompactPrograms.value(28, BigInteger.ONE)), constant(CompactPrograms.value(28, BigInteger.TWO))),
                pair(constant(CompactPrograms.value(28, BigInteger.ONE)), constant(CompactPrograms.value(29, BigInteger.ONE))));
        for (var pair : pairs) {
            assertEquals(CompactObservation.Verdict.DIFFERENT, CompactObservation.compare(pair.get(0), pair.get(1)), pair.toString());
            for (var same : pair) {
                // A probe may end for lack of budget, where the VM charges for an operand before it looks at its type.
                assertNotEquals(CompactObservation.Verdict.DIFFERENT, CompactObservation.compare(same, let(UNIT, same)), same.toString());
            }
        }
    }

    /** Wherever a difference is in a result, the observation finds it there, to its whole depth. */
    @Test
    void theObservationLooksInsideResults() {
        var wraps = List.<UnaryOperator<Term>>of(Term::delay, t -> Term.lam("x", t),
                t -> new Term.Constr(0, List.of(UNIT, t)), t -> new Term.Constr(5, List.of(t)));
        for (var outer : wraps) {
            for (var inner : wraps) {
                var one = outer.apply(inner.apply(integer(1)));
                var other = outer.apply(inner.apply(integer(2)));
                assertEquals(CompactObservation.Verdict.DIFFERENT, CompactObservation.compare(one, other), one.toString());
            }
        }
    }

    @Test
    void theObservationOfAnEndlessRunComparesItsTraces() {
        // What the shadow campaign asks of two runs of which one did not end.
        assertTrue(!CompactObservation.couldContinueAlike(List.of("a"), true, List.of(), false));
        assertTrue(!CompactObservation.couldContinueAlike(List.of(), false, List.of("a"), true));
        assertTrue(CompactObservation.couldContinueAlike(List.of(), true, List.of("a"), false));
        assertTrue(CompactObservation.couldContinueAlike(List.of("a"), true, List.of("a", "b"), true));
        assertTrue(!CompactObservation.couldContinueAlike(List.of("b"), true, List.of("a", "b"), true));
        Term loop = Term.apply(Term.lam("x", Term.apply(Term.var(1), Term.var(1))), Term.lam("x", Term.apply(Term.var(1), Term.var(1))));
        assertEquals(CompactObservation.Verdict.INCONCLUSIVE, CompactObservation.compare(loop, UNIT));
        assertEquals(CompactObservation.Verdict.DIFFERENT, CompactObservation.compare(after("a", loop), after("b", UNIT)));
        assertEquals(CompactObservation.Verdict.INCONCLUSIVE, CompactObservation.compare(Term.delay(loop), Term.delay(UNIT)));
        // What has traced more than a run that ended cannot come to the same.
        assertEquals(CompactObservation.Verdict.DIFFERENT, CompactObservation.compare(after("a", after("b", loop)), after("a", UNIT)));
        // A probe that does not end hides nothing that another one shows.
        assertEquals(CompactObservation.Verdict.DIFFERENT, CompactObservation.compare(
                new Term.Constr(0, List.of(Term.delay(loop), integer(1))), new Term.Constr(0, List.of(Term.delay(loop), integer(2)))));
    }

    /** The effects differ where the observation cannot: what a call was given, whether it ran, in which order, which one failed. */
    @Test
    void theEffectLogTellsDifferentRunsApart() {
        Term head = Term.force(Term.builtin(DefaultFun.HeadList));
        var pairs = List.of(
                pair(add(integer(1), integer(2)), integer(3)),
                pair(add(integer(1), integer(2)), add(integer(2), integer(1))),
                pair(let(add(integer(1), integer(2)), UNIT), UNIT),
                pair(add(add(integer(1), integer(2)), call(DefaultFun.SubtractInteger, integer(4), integer(1))),
                        add(integer(3), integer(3))),
                pair(let(add(integer(1), integer(1)), let(add(integer(2), integer(2)), UNIT)),
                        let(add(integer(2), integer(2)), let(add(integer(1), integer(1)), UNIT))),
                pair(call(head, CompactPrograms.nil()), Term.error()),
                // The Java VM has one text for both failures; the calls that failed are two.
                pair(call(head, CompactPrograms.nil()), call(Term.force(Term.builtin(DefaultFun.TailList)), CompactPrograms.nil())),
                pair(call(head, constant(new Constant.ListConst(DefaultUni.DATA, List.of()))),
                        call(head, constant(new Constant.ListConst(DefaultUni.INTEGER, List.of())))));
        for (var pair : pairs) {
            var one = CompactEffects.of(pair.get(0));
            var other = CompactEffects.of(pair.get(1));
            assertTrue(one.complete() && other.complete());
            assertTrue(!one.agrees(other) && !other.agrees(one), pair + ": " + one + " " + other);
            assertTrue(one.agrees(CompactEffects.of(let(UNIT, pair.get(0)))), pair.toString());
        }
    }

    /** A call that succeeds and whose result is dropped, so that nothing but the effects shows it. */
    private static final Term CALLS = let(add(integer(1), integer(2)), UNIT);

    /** Nor does what a returned thunk or function calls stay unseen: the Java VM's text is one for both failures. */
    @Test
    void theOraclesLookAtWhatAResultCalls() {
        Term head = Term.force(Term.builtin(DefaultFun.HeadList));
        Term ofIntegers = call(head, constant(new Constant.ListConst(DefaultUni.INTEGER, List.of())));
        Term ofBools = call(head, constant(new Constant.ListConst(DefaultUni.BOOL, List.of())));
        for (var pair : List.of(pair(Term.delay(ofIntegers), Term.delay(ofBools)), pair(Term.lam("x", ofIntegers), Term.lam("x", ofBools)),
                pair(new Term.Constr(1, List.of(UNIT, Term.delay(ofIntegers))), new Term.Constr(1, List.of(UNIT, Term.delay(ofBools)))),
                pair(Term.delay(let(add(integer(1), integer(2)), UNIT)), Term.delay(UNIT)),
                // As deep in a result as the observation looks, whatever is on the way, and where a tag is not a small one.
                pair(Term.delay(Term.delay(CALLS)), Term.delay(Term.delay(UNIT))),
                pair(Term.delay(Term.delay(Term.delay(CALLS))), Term.delay(Term.delay(Term.delay(UNIT)))),
                pair(Term.lam("x", Term.delay(CALLS)), Term.lam("x", Term.delay(UNIT))),
                pair(Term.delay(Term.lam("x", CALLS)), Term.delay(Term.lam("x", UNIT))),
                pair(new Term.Constr(0, List.of(Term.lam("x", CALLS))), new Term.Constr(0, List.of(Term.lam("x", UNIT)))),
                pair(new Term.Constr(0, List.of(Term.delay(Term.delay(CALLS)))), new Term.Constr(0, List.of(Term.delay(Term.delay(UNIT))))),
                pair(new Term.Constr(64, List.of(Term.delay(CALLS))), new Term.Constr(64, List.of(Term.delay(UNIT)))),
                pair(new Term.Constr(2_000, List.of(Term.delay(CALLS))), new Term.Constr(2_000, List.of(Term.delay(UNIT)))))) {
            assertEquals(CompactObservation.Verdict.SAME, CompactObservation.compare(pair.get(0), pair.get(1)), pair.toString());
            assertThrows(AssertionError.class, () -> CompactOracles.assertSame(pair.get(0), pair.get(1), () -> "a seeded change"),
                    pair.toString());
        }
    }

    /** Case branches are applied to fields by another frame than arguments; a builtin there is a call too. */
    @Test
    void theEffectLogSeesACallACaseMakes() {
        Term call = new Term.Case(new Term.Constr(0, List.of(integer(1), integer(2))), List.of(Term.builtin(DefaultFun.AddInteger)));
        assertEquals(CompactEffects.of(add(integer(1), integer(2))).steps(), CompactEffects.of(call).steps());
        assertEquals(1, CompactEffects.of(call).steps().size());
    }

    @Test
    void anUnfinishedRunAgreesOnlyWithWhatContinuesIt() {
        var whole = new CompactEffects.Log(List.of("a", "b"), null, true, false);
        assertTrue(new CompactEffects.Log(List.of("a"), null, false, false).agrees(whole));
        assertTrue(whole.agrees(new CompactEffects.Log(List.of("a", "b"), null, false, false)));
        assertTrue(!new CompactEffects.Log(List.of("b"), null, false, false).agrees(whole));
        assertTrue(!whole.agrees(new CompactEffects.Log(List.of("a", "b", "c"), null, false, false)));
        assertTrue(!whole.agrees(new CompactEffects.Log(List.of("a", "b"), "failed", true, true)));
    }

    /** What random programs reach, so that a generator that stops reaching it is noticed. */
    @Test
    void randomProgramsEndInEveryWay() {
        int returned = 0;
        int failed = 0;
        int traced = 0;
        int functions = 0;
        int exhausted = 0;
        for (long seed = 0; seed < 2_000; seed++) {
            var run = CompactObservation.of(CompactPrograms.program(seed), 1);
            if (!run.traces().isEmpty()) traced++;
            switch (run.ending()) {
                case RETURNED -> {
                    returned++;
                    if (run.value().startsWith("a function")) functions++;
                }
                case FAILED -> failed++;
                case EXHAUSTED -> exhausted++;
            }
        }
        var reached = "returned " + returned + ", of which functions " + functions + ", failed " + failed + ", traced " + traced
                + ", exhausted " + exhausted;
        assertTrue(returned > 300 && failed > 300 && traced > 300 && functions > 60 && exhausted < 100, reached);
    }

    @Test
    void theSameSeedGivesTheSameProgram() {
        for (long seed = 0; seed < 200; seed++) assertEquals(CompactPrograms.program(seed), CompactPrograms.program(seed));
    }

    /** Each rewrite breaks one side condition; the observation, the effects or both must show it on a random program. */
    @Test
    void randomProgramsCatchUnsoundRewrites() {
        var survivors = new ArrayList<String>();
        for (var rewrite : CompactUnsoundRewrite.values()) {
            if (caughtAt(rewrite) < 0) survivors.add(rewrite.name());
        }
        assertEquals(List.of(), survivors);
    }

    /** The control: a rewrite that is sound is caught by neither oracle, on random or directed programs. */
    @Test
    void theOraclesAcceptSoundRewrites() {
        var programs = new ArrayList<>(CompactPrograms.directed());
        for (long seed = 0; seed < 1_500; seed++) programs.add(CompactPrograms.program(seed));
        programs.removeIf(program -> CompactPrograms.undecodable().contains(program));
        for (var program : programs) {
            var identity = let(UNIT, TestTerms.shift(program, 1));
            if (CompactObservation.compare(program, identity) == CompactObservation.Verdict.DIFFERENT) fail(program.toString());
            if (!CompactEffects.of(program).agrees(CompactEffects.of(identity))) fail(program.toString());
        }
    }

    /** The seed of the first random program on which {@code rewrite} shows, or -1. */
    private static long caughtAt(CompactUnsoundRewrite rewrite) {
        for (long seed = 0; seed < PROGRAMS; seed++) {
            var program = CompactPrograms.program(seed);
            var rewritten = rewrite.apply(program);
            if (UplcOptimizer.alphaEquals(program, rewritten)) continue;
            if (CompactObservation.compare(program, rewritten) == CompactObservation.Verdict.DIFFERENT) return seed;
            if (EFFECT_ONLY.contains(rewrite) && !CompactEffects.of(program).agrees(CompactEffects.of(rewritten))) return seed;
        }
        return -1;
    }

    /** Rewrites that keep every result and trace, and change only which builtins run. */
    private static final EnumSet<CompactUnsoundRewrite> EFFECT_ONLY = EnumSet.of(CompactUnsoundRewrite.FOLD_AN_ADDITION,
            CompactUnsoundRewrite.SWAP_AN_ADDITION);

    /** {@code term}, evaluated after the trace {@code message}: {@code trace} itself evaluates its result first. */
    private static Term after(String message, Term term) {
        return let(trace(message, UNIT), TestTerms.shift(term, 1));
    }

    private static List<Term> pair(Term one, Term other) {
        return List.of(one, other);
    }

    private static Term strings(String... values) {
        return constant(new Constant.ListConst(DefaultUni.STRING,
                java.util.Arrays.stream(values).map(value -> (Constant) Constant.string(value)).toList()));
    }
}

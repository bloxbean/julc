package org.julclang.compiler.uplc.compact;

import org.julclang.compiler.uplc.UplcOptimizer;
import org.julclang.core.Constant;
import org.julclang.core.DefaultFun;
import org.julclang.core.Term;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.julclang.compiler.uplc.compact.CompactPrograms.add;
import static org.julclang.compiler.uplc.compact.CompactPrograms.bool;
import static org.julclang.compiler.uplc.compact.CompactPrograms.call;
import static org.julclang.compiler.uplc.compact.CompactPrograms.constant;
import static org.julclang.compiler.uplc.compact.CompactPrograms.integer;
import static org.julclang.compiler.uplc.compact.CompactPrograms.let;
import static org.julclang.compiler.uplc.compact.CompactPrograms.nil;
import static org.julclang.compiler.uplc.compact.CompactPrograms.trace;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ADR-079 D6, row by row of its table: what it rewrites, and what it must not. */
class CaseSimplifyTest {

    private static final Term UNIT = constant(Constant.unit());
    private static final Term YES = bool(true);
    private static final Term NO = bool(false);
    private static final Term A = integer(10);
    private static final Term B = add(integer(1), integer(20));
    private static final Term ERROR = Term.error();
    /** Proven Boolean, though not a constant: a call, written out, forced and through an alias. */
    private static final Term LESS = call(DefaultFun.LessThanInteger, integer(1), integer(2));
    private static final Term NULL = call(Term.force(Term.builtin(DefaultFun.NullList)), nil());
    /** What proves nothing: each could be a list, or fail otherwise than the case on it. */
    private static final List<Term> UNPROVEN = List.of(nil(), call(Term.force(Term.builtin(DefaultFun.HeadList)), nil()),
            call(DefaultFun.LessThanInteger, integer(1)), call(Term.builtin(DefaultFun.NullList), nil()),
            call(Term.force(Term.force(Term.builtin(DefaultFun.NullList))), nil()), new Term.Constr(0, List.of()), integer(1), UNIT,
            call(Term.force(Term.builtin(DefaultFun.IfThenElse)), YES, NO, YES),
            new Term.Case(LESS, List.of(UNIT, UNIT)), new Term.Case(LESS, List.of(YES)), new Term.Case(LESS, List.of(NULL, UNIT)),
            new Term.Case(LESS, List.of(UNIT, NULL)), new Term.Case(LESS, List.of(NULL, ERROR)), new Term.Case(LESS, List.of(ERROR, NULL)),
            new Term.Case(LESS, List.of(YES, NO, YES)), call(DefaultFun.LessThanInteger, integer(1), integer(2), integer(3)),
            Term.force(LESS), trace("t", YES));

    // --- case True A B; case False A B ---

    @Test
    void aLiteralChoosesItsBranch() {
        rewritten(cases(YES, A, B), B);
        rewritten(cases(NO, A, B), A);
        rewritten(cases(YES, ERROR, B), B);
        kept(new Term.Case(YES, List.of(A)));
        kept(new Term.Case(YES, List.of(A, B, A)));
        for (var other : List.of(integer(1), UNIT, constant(Constant.string("True")))) kept(cases(other, A, B));
    }

    // --- case c False True ---

    @Test
    void aBooleanChosenBetweenItsValuesIsItself() {
        for (var condition : List.of(LESS, NULL, cases(LESS, NULL, cases(NULL, YES, LESS)))) {
            rewritten(cases(condition, NO, YES), condition);
            kept(cases(condition, NO, NO));
            kept(new Term.Case(condition, List.of(NO, YES, YES)));
        }
        // A list chooses a branch too, and applies it.
        for (var condition : UNPROVEN) kept(cases(condition, NO, YES));
        kept(Term.lam("c", cases(Term.var(1), NO, YES)));
    }

    /** {@code nullList} through a root binder is proven; through a lambda's variable it is not, nor over- or under-forced. */
    @Test
    void aliasesProveWhatTheirBuiltinDoes() {
        Term root = Term.force(Term.builtin(DefaultFun.NullList));
        rewritten(let(root, cases(call(Term.var(1), nil()), NO, YES)), let(root, call(Term.var(1), nil())));
        rewritten(let(Term.builtin(DefaultFun.NullList), cases(call(Term.force(Term.var(1)), nil()), NO, YES)),
                let(Term.builtin(DefaultFun.NullList), call(Term.force(Term.var(1)), nil())));
        kept(let(root, cases(call(Term.force(Term.var(1)), nil()), NO, YES)));
        kept(let(Term.builtin(DefaultFun.NullList), cases(call(Term.var(1), nil()), NO, YES)));
        kept(Term.lam("n", cases(call(Term.var(1), nil()), NO, YES)));
        kept(let(root, let(Term.var(1), cases(call(Term.var(1), nil()), NO, YES))));
        // A value with bindings of its own is no forced builtin, whatever is inside them.
        kept(let(let(B, Term.builtin(DefaultFun.NullList)), cases(call(Term.force(Term.var(1)), nil()), NO, YES)));
    }

    // --- case (case c X Y) A B ---

    @Test
    void aChoiceOfTwoLiteralsIsItsConditions() {
        rewritten(cases(cases(LESS, NO, YES), A, B), cases(LESS, A, B));
        rewritten(cases(cases(LESS, YES, NO), A, B), cases(LESS, B, A));
        for (var condition : UNPROVEN) {
            kept(cases(cases(condition, NO, YES), A, B));
            kept(cases(cases(condition, YES, NO), A, B));
        }
    }

    // --- case (case c X M) A B ---

    @Test
    void aLiteralBranchIsTakenOutOfTheCondition() {
        for (var small : List.of(ERROR, YES, NO)) {
            rewritten(cases(cases(LESS, NO, NULL), small, B), cases(LESS, small, cases(NULL, small, B)));
            rewritten(cases(cases(LESS, YES, NULL), A, small), cases(LESS, small, cases(NULL, A, small)));
            rewritten(cases(cases(LESS, NULL, NO), small, B), cases(LESS, cases(NULL, small, B), small));
            rewritten(cases(cases(LESS, NULL, YES), A, small), cases(LESS, cases(NULL, A, small), small));
        }
        // Its own bindings stay in the middle until the next round.
        var bindings = cases(cases(LESS, NO, let(B, YES)), ERROR, B);
        var once = Node.term(CaseSimplify.run(Node.of(bindings)).program());
        assertTrue(UplcOptimizer.alphaEquals(cases(LESS, ERROR, cases(let(B, YES), ERROR, B)), once), once::toString);
        rewritten(once, cases(LESS, ERROR, let(B, B)));
        // The middle needs no proof: what it is, it is in the same case.
        for (var middle : UNPROVEN) {
            rewritten(cases(cases(LESS, NO, middle), ERROR, B), cases(LESS, ERROR, cases(middle, ERROR, B)));
        }
    }

    @Test
    void onlyAFailureOrALiteralIsCopied() {
        for (var large : List.of(A, B, UNIT, Term.lam("x", Term.var(1)), Term.delay(UNIT), cases(LESS, YES, NO), let(B, YES))) {
            kept(cases(cases(LESS, NO, NULL), large, ERROR));
            kept(cases(cases(LESS, YES, NULL), ERROR, large));
            kept(cases(cases(LESS, NULL, NO), large, ERROR));
            kept(cases(cases(LESS, NULL, YES), ERROR, large));
        }
        kept(Term.lam("p", cases(cases(LESS, NO, NULL), Term.var(1), ERROR)));
        kept(Term.lam("p", cases(cases(LESS, YES, NULL), ERROR, Term.var(1))));
        for (var condition : UNPROVEN) kept(cases(cases(condition, NO, NULL), ERROR, B));
    }

    // --- Bindings that move out ---

    @Test
    void aBindingMovesOutOfAScrutineeAndAFunction() {
        rewritten(cases(let(B, call(DefaultFun.LessThanInteger, Term.var(1), Term.var(1))), A, B),
                let(B, cases(call(DefaultFun.LessThanInteger, Term.var(1), Term.var(1)), A, B)));
        rewritten(new Term.Case(let(B, Term.var(1)), List.of(A)), let(B, new Term.Case(Term.var(1), List.of(A))));
        rewritten(call(let(B, call(DefaultFun.AddInteger, Term.var(1))), A), let(B, add(Term.var(1), A)));
        // The branches and the argument are under the binder now, so their own variables shift.
        rewritten(Term.lam("p", cases(let(B, Term.var(1)), Term.var(1), Term.lam("q", Term.var(2)))),
                Term.lam("p", let(B, cases(Term.var(1), Term.var(2), Term.lam("q", Term.var(3))))));
        rewritten(Term.lam("p", call(let(B, Term.var(1)), Term.var(1))), Term.lam("p", let(B, call(Term.var(1), Term.var(2)))));
        // A chain moves whole, and its order is kept.
        rewritten(cases(let(trace("a", A), let(trace("b", A), call(DefaultFun.LessThanInteger, Term.var(1), Term.var(2)))), A, B),
                let(trace("a", A), let(trace("b", A), cases(call(DefaultFun.LessThanInteger, Term.var(1), Term.var(2)), A, B))));
    }

    @Test
    void aBindingStaysWhereItIsEvaluatedLater() {
        for (var term : List.of(call(Term.builtin(DefaultFun.AddInteger), let(B, Term.var(1)), A), new Term.Constr(0, List.of(let(B, Term.var(1)))),
                Term.force(let(B, Term.delay(Term.var(1)))), Term.delay(let(B, Term.var(1))), Term.lam("x", let(B, Term.var(1))),
                new Term.Case(LESS, List.of(let(B, Term.var(1)), UNIT)), let(let(B, Term.var(1)), Term.var(1)))) {
            kept(term);
        }
    }

    // --- Failures ---

    @Test
    void whatCertainlyFailsFirstIsTheFailure() {
        for (var term : List.of(call(ERROR, B), new Term.Case(ERROR, List.of()), cases(ERROR, A, B), Term.force(ERROR),
                call(Term.lam("x", B), ERROR), call(DefaultFun.AddInteger, ERROR), call(Term.builtin(DefaultFun.HeadList), ERROR),
                call(call(DefaultFun.AddInteger, UNIT), ERROR), call(Term.delay(UNIT), ERROR), call(UNIT, ERROR),
                call(new Term.Constr(0, List.of(UNIT)), ERROR))) {
            rewritten(term, ERROR);
        }
    }

    /** What is evaluated before the failure can fail otherwise, trace, or run forever. */
    @Test
    void aFailureAfterAnEffectStays() {
        for (var function : List.of(trace("f", Term.lam("x", UNIT)), call(Term.force(Term.builtin(DefaultFun.HeadList)), nil()), B,
                Term.force(UNIT), Term.force(Term.force(Term.builtin(DefaultFun.HeadList))), call(DefaultFun.AddInteger, B),
                call(DefaultFun.AddInteger, UNIT, UNIT), cases(LESS, UNIT, UNIT), new Term.Constr(0, List.of(B)))) {
            kept(call(function, ERROR));
        }
        // Too few forces for an argument, also where the builtin takes more arguments than the one.
        kept(call(call(Term.builtin(DefaultFun.MkCons), UNIT), ERROR));
        kept(call(Term.force(call(Term.builtin(DefaultFun.HeadList), UNIT)), ERROR));
        // A variable bound to a partial application is no alias.
        kept(let(call(Term.force(Term.builtin(DefaultFun.IfThenElse)), YES), call(call(Term.var(1), UNIT), ERROR)));
        kept(call(new Term.Constr(0, List.of(let(B, Term.var(1)))), ERROR));
        kept(new Term.Constr(0, List.of(B, ERROR)));
        kept(new Term.Constr(0, List.of(ERROR)));
        kept(cases(LESS, ERROR, ERROR));
        kept(Term.delay(ERROR));
        kept(Term.lam("x", ERROR));
        kept(let(B, ERROR));
    }

    @Test
    void aForcedDelayIsItsTerm() {
        for (var inner : List.of(A, B, ERROR, Term.lam("x", Term.var(1)), let(B, Term.var(1)), Term.delay(A))) {
            rewritten(Term.force(Term.delay(inner)), inner);
        }
        // A delay that turns up under a force is the next round's.
        var twice = Term.force(Term.force(Term.delay(Term.delay(B))));
        var once = Node.term(CaseSimplify.run(Node.of(twice)).program());
        assertTrue(UplcOptimizer.alphaEquals(Term.force(Term.delay(B)), once), once::toString);
        rewritten(once, B);
        kept(Term.force(Term.force(Term.builtin(DefaultFun.FstPair))));
        kept(Term.force(Term.lam("x", A)));
    }

    /** {@code force (ifThenElse c (delay a) (delay b))} stays: turning it into a case is O2's decision. */
    @Test
    void aForcedIfThenElseStays() {
        kept(Term.force(call(Term.force(Term.builtin(DefaultFun.IfThenElse)), LESS, Term.delay(A), Term.delay(B))));
    }

    // --- Meaning ---

    @Test
    void oneWalkKeepsWhatAProgramDoes() {
        int changed = 0;
        for (var program : CompactOracles.programs(6_000_000, 4_000)) {
            var result = Node.term(CaseSimplify.run(Node.of(program)).program());
            if (UplcOptimizer.alphaEquals(program, result)) continue;
            changed++;
            CompactOracles.assertSame(program, result, () -> "D6");
        }
        assertTrue(changed > 1_000, changed + " changed");
    }

    /** A walk that reports no site changed nothing, and one that reports a site did. */
    @Test
    void theSitesAreWhatChanged() {
        for (var program : CompactOracles.programs(7_000_000, 2_000)) {
            var result = CaseSimplify.run(Node.of(program));
            assertEquals(result.sites().isEmpty(), UplcOptimizer.alphaEquals(program, Node.term(result.program())), program::toString);
        }
    }

    /** The sites are pre-order numbers of the program that was read, also where an earlier rule left a leaf in two places. */
    @Test
    void theSitesAreThoseOfTheProgramThatWasRead() {
        var program = Term.lam("d", let(Term.var(1), new Term.Constr(0, List.of(Term.var(1), Term.var(1), Term.var(1),
                Term.force(Term.delay(integer(1)))))));
        var seen = new ArrayList<List<Integer>>();
        CompactPhase.rewrite(program, Set.copyOf(CompactPhase.RULES), (rule, walk, before, sites, after) -> {
            if (rule.equals(CaseSimplify.RULE)) {
                seen.add(sites);
                assertEquals(CaseSimplify.run(Node.of(before)).sites(), sites);
            }
        });
        assertEquals(List.of(List.of(5)), seen);
    }

    /** I5: D6 never adds a step, in a run that succeeds or in one that fails. */
    @Test
    void aRunCostsNoMore() {
        for (var program : CompactOracles.programs(8_000_000, 2_000)) {
            var result = Node.term(CaseSimplify.run(Node.of(program)).program());
            var before = CompactOracles.budget(program);
            var after = CompactOracles.budget(result);
            if (before == null || after == null) continue;
            assertTrue(after.cpuSteps() <= before.cpuSteps() && after.memoryUnits() <= before.memoryUnits(),
                    () -> after + " instead of " + before + " for " + program);
        }
    }

    @Test
    void longProgramsNeedNoStackAndLinearTime() throws InterruptedException {
        int length = 60_000;
        Term scrutinees = LESS;
        Term branches = UNIT;
        Term functions = Term.builtin(DefaultFun.AddInteger);
        Term lets = Term.var(1);
        Term forces = UNIT;
        Term conditions = LESS;
        Term forcedLets = integer(1);
        Term manyLets = integer(0);
        for (int i = 0; i < 4_000; i++) manyLets = let(UNIT, manyLets);
        Term overLets = cases(LESS, NO, manyLets);
        for (int i = 0; i < 4_000; i++) overLets = cases(overLets, NO, integer(0));
        for (int i = 0; i < length; i++) {
            scrutinees = cases(scrutinees, NO, LESS);
            branches = cases(LESS, branches, ERROR);
            functions = call(let(UNIT, functions), UNIT); // closed, so no shift
            lets = cases(let(B, Term.var(1)), lets, UNIT);
            forces = Term.force(Term.delay(forces));
            conditions = cases(conditions, ERROR, YES);
            forcedLets = Term.force(Term.delay(let(call(DefaultFun.UnIData, integer(1)), forcedLets)));
        }
        var failure = new Throwable[1];
        var programs = new ArrayList<>(List.of(scrutinees, branches, functions, Term.lam("p", lets), forces, conditions, forcedLets, overLets));
        var thread = new Thread(null, () -> {
            try {
                for (var program : programs) CompactPhase.rewrite(program, Set.of(CaseSimplify.RULE), CompactPhase.Observer.NONE);
            } catch (Throwable e) {
                failure[0] = e;
            }
        }, "small stack", 256 << 10);
        thread.start();
        thread.join(120_000);
        assertTrue(!thread.isAlive(), "not linear");
        if (failure[0] != null) throw new AssertionError(failure[0]);
    }

    private static Term cases(Term condition, Term zero, Term one) {
        return new Term.Case(condition, List.of(zero, one));
    }

    private static void rewritten(Term term, Term expected) {
        var result = Node.term(CaseSimplify.run(Node.of(term)).program());
        assertTrue(UplcOptimizer.alphaEquals(expected, result), () -> result + " instead of " + expected + " from " + term);
        CompactOracles.assertSame(term, result, () -> "D6");
    }

    private static void kept(Term term) {
        var result = CaseSimplify.run(Node.of(term));
        assertTrue(result.sites().isEmpty(), () -> Node.term(result.program()) + " from " + term);
    }
}

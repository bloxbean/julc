package org.julclang.compiler.uplc.compact;

import org.julclang.compiler.uplc.UplcOptimizer;
import org.julclang.compiler.uplc.compact.SingleUseInline.Walk;
import org.julclang.core.Constant;
import org.julclang.core.DefaultFun;
import org.julclang.core.Program;
import org.julclang.core.Term;
import org.julclang.core.flat.UplcFlatEncoder;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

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

/** ADR-079 D5, walk by walk: what it inlines, what it must not, and that it inlines exactly what the ADR's definitions say. */
class SingleUseInlineTest {

    private static final Term UNIT = constant(Constant.unit());
    private static final Term X = Term.var(1);
    private static final Term HEAD = Term.force(Term.builtin(DefaultFun.HeadList));
    /** A term that is not trivial, and neither fails nor traces. */
    private static final Term WORK = add(integer(1), integer(2));

    // --- D5a ---

    @Test
    void aFunctionOrThunkReadOnceIsInlinedAnywhere() {
        for (var value : List.of(Term.lam("y", Term.var(1)), Term.delay(WORK))) {
            for (var body : List.of(X, Term.lam("z", Term.var(2)), Term.delay(X), new Term.Constr(0, List.of(WORK, X)),
                    new Term.Case(WORK, List.of(X)), let(WORK, Term.var(2)), call(WORK, X))) {
                inlined(Walk.FUNCTION, value, body);
            }
        }
    }

    @Test
    void aFunctionReadTwiceOrNotAtAllStays() {
        for (var value : List.of(Term.lam("y", Term.var(1)), Term.delay(WORK))) {
            kept(Walk.FUNCTION, value, call(X, X));
            kept(Walk.FUNCTION, value, UNIT);
        }
    }

    @Test
    void whatIsNotAFunctionOrThunkStaysInItsWalk() {
        for (var value : List.of(WORK, integer(1), HEAD, Term.builtin(DefaultFun.AddInteger), call(DefaultFun.AddInteger, integer(1)),
                new Term.Constr(0, List.of()), Term.force(Term.delay(UNIT)), Term.error())) {
            kept(Walk.FUNCTION, value, Term.lam("z", Term.var(2)));
        }
    }

    // --- D5c ---

    @Test
    void aVariableIsInlinedHoweverOftenItIsRead() {
        for (var body : List.of(UNIT, X, call(X, X), Term.lam("z", call(Term.var(2), Term.var(2), Term.var(1))), Term.delay(X))) {
            var term = Term.lam("p", let(Term.var(1), body));
            var expected = Term.lam("p", TestTerms.substitute(body, Term.var(1)));
            assertSame(expected, run(Walk.VARIABLE, term), term);
        }
    }

    /** A chain of renamings ends at what the first renames, in one walk. */
    @Test
    void aVariableOfAVariableIsInlined() {
        var term = Term.lam("p", let(Term.var(1), let(X, let(X, add(Term.var(1), add(Term.var(2), Term.var(4)))))));
        assertSame(Term.lam("p", add(X, add(X, X))), run(Walk.VARIABLE, term), term);
    }

    @Test
    void aConstantOrUnforcedBuiltinReadOnceIsInlinedAnywhere() {
        for (var value : List.of(integer(7), UNIT, Term.builtin(DefaultFun.HeadList))) {
            inlined(Walk.CONSTANT, value, Term.lam("z", Term.var(2)));
            inlined(Walk.CONSTANT, value, call(WORK, X));
            kept(Walk.CONSTANT, value, call(X, X));
            kept(Walk.CONSTANT, value, UNIT);
        }
    }

    /** O17's shared {@code force (builtin b)} must not move to where it runs more often; nor may a partial application. */
    @Test
    void aForcedBuiltinOrPartialApplicationIsNotMovedUnderALambda() {
        for (var value : List.of(HEAD, call(DefaultFun.AddInteger, integer(1)), call(HEAD))) {
            for (var walk : Walk.values()) kept(walk, value, Term.lam("z", call(Term.var(2), Term.var(1))));
            for (var walk : Walk.values()) kept(walk, value, Term.delay(X));
            for (var walk : Walk.values()) kept(walk, value, call(X, X));
        }
    }

    // --- D5b ---

    @Test
    void whatIsEvaluatedNextIsInlined() {
        for (var value : List.of(WORK, trace("v", UNIT), Term.error(), call(HEAD, nil()), new Term.Case(WORK, List.of()))) {
            for (var body : List.of(X, Term.force(X), new Term.Case(X, List.of(WORK)), call(X, WORK), add(X, WORK),
                    call(Term.lam("z", WORK), X), call(Term.force(Term.builtin(DefaultFun.Trace)), X, WORK),
                    new Term.Constr(0, List.of(UNIT, X, WORK)), new Term.Constr(0, List.of(call(HEAD, X))),
                    let(Term.lam("z", WORK), Term.var(2)), let(new Term.Constr(0, List.of(UNIT)), Term.force(Term.var(2))),
                    call(DefaultFun.AddInteger, integer(1), X),
                    // Too few forces fail where the argument is applied, after it is evaluated.
                    call(Term.builtin(DefaultFun.HeadList), X))) {
                inlined(Walk.LEADING, value, body);
            }
        }
    }

    @Test
    void whatIsEvaluatedLaterOrPerhapsNeverStays() {
        for (var value : List.of(WORK, trace("v", UNIT), Term.error(), call(HEAD, nil()))) {
            for (var body : List.of(Term.lam("z", Term.var(2)), Term.delay(X), add(WORK, X), call(WORK, X),
                    new Term.Case(WORK, List.of(X)), new Term.Case(UNIT, List.of(X)), new Term.Constr(0, List.of(WORK, X)),
                    let(WORK, Term.var(2)), let(call(HEAD, nil()), Term.var(2)), call(Term.lam("z", Term.var(2)), WORK),
                    call(Term.force(HEAD), X), call(integer(1), WORK, X),
                    call(DefaultFun.AddInteger, integer(1), integer(2), X), Term.force(Term.delay(X)), call(Term.force(UNIT), X),
                    call(Term.force(Term.builtin(DefaultFun.AddInteger)), X), call(Term.error(), X),
                    let(new Term.Constr(0, List.of(WORK)), Term.var(2)), UNIT,
                    new Term.Constr(0, List.of(WORK, UNIT, X)), new Term.Constr(0, List.of(WORK, HEAD, UNIT, X)),
                    call(Term.builtin(DefaultFun.MkCons), UNIT, X))) {
                kept(Walk.LEADING, value, body);
            }
            kept(Walk.LEADING, value, call(X, X));
            kept(Walk.LEADING, value, call(X, Term.lam("z", Term.var(2))));
        }
    }

    /** A variable forced as it stands is an alias's builtin, whose forces add up; a lambda's variable is none. */
    @Test
    void aliasesAreResolvedByDeclaration() {
        var fst = Term.force(Term.builtin(DefaultFun.FstPair));
        // let f = force fstPair in let x = WORK in [(force f) x]: force f is fully forced, so x leads.
        assertTrue(chosen(2, let(fst, let(WORK, call(Term.force(Term.var(2)), Term.var(1))))));
        // [f x] is under-forced, and (force (force f)) over-forced: they fail before x is read.
        assertTrue(!chosen(2, let(fst, let(WORK, call(Term.var(2), UNIT, Term.var(1))))));
        assertTrue(!chosen(2, let(fst, let(WORK, call(Term.force(Term.force(Term.var(2))), Term.var(1))))));
        // The same under a lambda's variable, which can hold anything.
        assertTrue(!chosen(1, Term.lam("f", let(WORK, call(Term.force(Term.var(2)), Term.var(1))))));
        // And under a variable bound to the alias, which the definition does not follow.
        assertTrue(!chosen(4, let(fst, let(Term.var(1), let(WORK, call(Term.force(Term.var(2)), Term.var(1)))))));
    }

    /** A variable bound to a force of an alias is no alias either: the definition is of the builtin written out. */
    @Test
    void aForceOfAnAliasIsNoAlias() {
        var program = let(Term.builtin(DefaultFun.FstPair), let(Term.force(Term.var(1)),
                let(WORK, call(Term.force(Term.var(2)), Term.var(1)))));
        assertTrue(!chosen(4, program), program.toString());
        assertTrue(chosen(2, let(Term.builtin(DefaultFun.FstPair), let(WORK, call(Term.force(Term.force(Term.var(2))), Term.var(1))))));
    }

    /** A variable bound to a partial application is no alias, so what is applied to it is not known to be trivial. */
    @Test
    void aPartialApplicationIsNoAlias() {
        var branch = call(Term.force(Term.builtin(DefaultFun.IfThenElse)), UNIT);
        var program = let(branch, let(call(X, UNIT), UNIT));
        assertTrue(!SingleUseInline.run(Walk.UNUSED, Node.of(program)).sites().contains(2), program.toString());
    }

    // --- Unused ---

    @Test
    void anUnusedTrivialValueGoes() {
        for (var value : List.of(UNIT, Term.lam("z", Term.error()), Term.delay(Term.error()), Term.builtin(DefaultFun.HeadList), HEAD,
                Term.force(Term.builtin(DefaultFun.FstPair)), Term.force(Term.force(Term.builtin(DefaultFun.FstPair))),
                call(DefaultFun.AddInteger, UNIT), call(Term.force(Term.builtin(DefaultFun.MkCons)), UNIT),
                new Term.Constr(7, List.of(UNIT, HEAD)), new Term.Constr(0, List.of()))) {
            inlined(Walk.UNUSED, value, UNIT);
            kept(Walk.UNUSED, value, X);
        }
        var variable = Term.lam("p", let(Term.var(1), UNIT));
        assertSame(Term.lam("p", UNIT), run(Walk.UNUSED, variable), variable);
    }

    @Test
    void anUnusedValueThatDoesAnythingStays() {
        for (var value : List.of(Term.error(), WORK, trace("v", UNIT), call(HEAD, nil()), Term.force(HEAD), Term.force(UNIT),
                Term.force(Term.builtin(DefaultFun.AddInteger)), call(Term.builtin(DefaultFun.HeadList), nil()),
                call(Term.force(Term.builtin(DefaultFun.FstPair)), UNIT), call(DefaultFun.AddInteger, WORK),
                // Too few forces for an argument, of a builtin that takes more arguments than the one.
                call(Term.builtin(DefaultFun.MkCons), UNIT), call(Term.builtin(DefaultFun.IfThenElse), UNIT, UNIT),
                Term.force(call(DefaultFun.AddInteger, UNIT)), Term.force(call(Term.force(Term.builtin(DefaultFun.MkCons)), UNIT)),
                call(DefaultFun.AddInteger, Term.error()), new Term.Constr(0, List.of(UNIT, WORK)), new Term.Constr(0, List.of(Term.error())),
                new Term.Case(UNIT, List.of(UNIT)), Term.force(Term.delay(UNIT)), call(Term.lam("z", UNIT), UNIT), call(UNIT, UNIT),
                call(DefaultFun.AddInteger, UNIT, UNIT), nil(), call(DefaultFun.MkNilData, UNIT),
                call(DefaultFun.EqualsByteString, constant(Constant.byteString(new byte[1])), constant(Constant.byteString(new byte[1]))))) {
            kept(Walk.UNUSED, value, UNIT);
            kept(Walk.UNUSED, value, WORK);
        }
    }

    // --- Counts ---

    /** Each walk counts anew: after one has inlined a variable, its target may be read more often, and may not be inlined. */
    @Test
    void countsAreTakenAfterTheWalkBefore() {
        // let t = trace m 1 in let z = t in z + z: once the variable z is inlined, t is read twice.
        var program = let(trace("m", integer(1)), let(X, add(X, X)));
        var result = CompactPhase.rewrite(program, Set.of(SingleUseInline.RULE), CompactPhase.Observer.NONE).term();
        assertEquals(CompactObservation.Verdict.SAME, CompactObservation.compare(program, result));
        assertEquals(List.of("m"), CompactObservation.of(result).traces());
    }

    // --- The definitions, on random programs (V1) ---

    /**
     * On each random program, and on each program the rounds make of it, a walk replaces exactly the bindings the ADR's
     * definitions allow, and the result is their textbook substitution. The sites the walk reports are all the test has, so
     * a report that leaves one out is found too.
     */
    @Test
    void everyWalkDoesExactlyWhatTheDefinitionsSay() {
        var replaced = new EnumMap<Walk, Integer>(Walk.class);
        for (var program : programs(7_000)) {
            CompactPhase.rewrite(program, Set.of(SingleUseInline.RULE), (rule, walk, before, sites, after) -> {
                assertEquals(SingleUseInline.RULE, rule);
                var which = Walk.valueOf(walk);
                assertEquals(allowed(which, before), sites, () -> which + " of " + before);
                assertSame(CompactReplay.inline(before, new TreeSet<>(sites)), after, before);
                replaced.merge(which, sites.size(), Integer::sum);
            });
        }
        for (var walk : Walk.values()) assertTrue(replaced.getOrDefault(walk, 0) > 150, walk + ": " + replaced);
    }

    /** The bindings of {@code program} that the definitions allow {@code walk} to replace, as pre-order numbers. */
    private static List<Integer> allowed(Walk walk, Term program) {
        var allowed = new ArrayList<Integer>();
        collect(walk, program, List.of(), new int[1], allowed);
        return allowed;
    }

    private static void collect(Walk walk, Term term, List<CompactDefinitions.Alias> scope, int[] number, List<Integer> allowed) {
        int here = number[0]++;
        if (term instanceof Term.Apply(Term.Lam(_, var body), var value)) {
            int uses = TestTerms.uses(body);
            var inner = CompactDefinitions.push(scope, CompactDefinitions.alias(value));
            boolean allows = switch (walk) {
                case FUNCTION -> uses == 1 && (value instanceof Term.Lam || value instanceof Term.Delay);
                case VARIABLE -> value instanceof Term.Var;
                case CONSTANT -> uses == 1 && (value instanceof Term.Const || value instanceof Term.Builtin);
                case LEADING -> uses == 1 && CompactDefinitions.leads(1, body, inner);
                case UNUSED -> uses == 0 && CompactDefinitions.trivial(value, scope);
            };
            if (allows) allowed.add(here);
            number[0]++; // the lambda
            collect(walk, body, inner, number, allowed);
            collect(walk, value, scope, number, allowed);
            return;
        }
        for (var child : TestTerms.children(term)) {
            collect(walk, child, term instanceof Term.Lam ? CompactDefinitions.push(scope, null) : scope, number, allowed);
        }
    }

    // --- Meaning (V2, V5) ---

    /** Each walk alone, on a program as it comes, keeps the observation and every effect, and never grows the script. */
    @Test
    void eachWalkAloneKeepsWhatAProgramDoes() {
        for (var program : programs(2_500)) {
            for (var walk : Walk.values()) {
                var result = run(walk, program);
                if (UplcOptimizer.alphaEquals(program, result)) continue;
                CompactOracles.assertSame(program, result, walk::name);
                assertTrue(size(result) <= size(program) || walk == Walk.VARIABLE, () -> walk + " grows " + program);
            }
        }
    }

    // --- Budget (I5) ---

    /** A run that succeeds costs no more: three steps less for each binding whose value is evaluated where it was read. */
    @Test
    void aRunThatSucceedsCostsNoMore() {
        int successes = 0;
        int cheaper = 0;
        for (var program : programs(2_500)) {
            var result = CompactPhase.rewrite(program, Set.of(SingleUseInline.RULE), CompactPhase.Observer.NONE).term();
            var before = CompactOracles.successBudget(program);
            if (before == null) continue;
            var after = CompactOracles.successBudget(result);
            successes++;
            assertTrue(after.cpuSteps() <= before.cpuSteps() && after.memoryUnits() <= before.memoryUnits(),
                    () -> after + " instead of " + before + " for " + program);
            if (after.cpuSteps() < before.cpuSteps()) cheaper++;
        }
        assertTrue(successes > 400 && cheaper > 200, successes + " successes, " + cheaper + " cheaper");
    }

    // --- Scale (I11) ---

    /** A deep spine of each kind on a small stack, in time that grows with its length. */
    @Test
    void longProgramsNeedNoStackAndLinearTime() throws InterruptedException {
        int length = 60_000;
        var programs = new ArrayList<Term>();
        Term functions = UNIT;
        Term variables = Term.var(1);
        Term leading = X;
        Term unused = UNIT;
        Term forces = Term.force(UNIT);
        Term fields = UNIT;
        Term nested = X;
        for (int i = 0; i < length; i++) {
            functions = let(Term.lam("y", Term.var(1)), call(X, functions));
            variables = let(X, variables);
            leading = let(X, leading);
            unused = let(HEAD, unused);
            forces = Term.force(forces);
            fields = new Term.Constr(0, List.of(fields));
            nested = Term.apply(Term.lam("x", X), nested);
        }
        programs.addAll(List.of(functions, Term.lam("p", variables), Term.lam("p", leading), unused, forces, fields, Term.lam("p", nested)));
        var failure = new Throwable[1];
        var thread = new Thread(null, () -> {
            try {
                for (var program : programs) {
                    CompactPhase.rewrite(program, Set.of(SingleUseInline.RULE), CompactPhase.Observer.NONE);
                }
            } catch (Throwable e) {
                failure[0] = e;
            }
        }, "small stack", 256 << 10);
        thread.start();
        thread.join(120_000);
        assertTrue(!thread.isAlive(), "not linear");
        if (failure[0] != null) throw new AssertionError(failure[0]);
    }

    @Test
    void theSameProgramGivesTheSameResult() {
        for (var program : programs(100)) {
            var one = CompactPhase.rewrite(program, Set.of(SingleUseInline.RULE), CompactPhase.Observer.NONE);
            var other = CompactPhase.rewrite(program, Set.of(SingleUseInline.RULE), CompactPhase.Observer.NONE);
            assertEquals(one, other);
        }
    }

    // --- Helpers ---

    /** The directed programs the ledger decodes, and {@code count} random ones. */
    private static List<Term> programs(int count) {
        return CompactOracles.programs(0, count);
    }

    private static Term run(Walk walk, Term term) {
        return Node.term(SingleUseInline.run(walk, Node.of(term)).program());
    }

    /** Whether the binding with the pre-order number {@code site} is inlined because its variable leads. */
    private static boolean chosen(int site, Term term) {
        return SingleUseInline.run(Walk.LEADING, Node.of(term)).sites().contains(site);
    }

    private static void inlined(Walk walk, Term value, Term body) {
        var term = let(value, body);
        assertSame(TestTerms.substitute(body, value), run(walk, term), term);
    }

    /** The binding stays, whatever the walk does inside it. */
    private static void kept(Walk walk, Term value, Term body) {
        var sites = SingleUseInline.run(walk, Node.of(let(value, body))).sites();
        assertTrue(!sites.contains(0), () -> walk + " inlines " + value + " into " + body);
    }

    private static void assertSame(Term expected, Term actual, Term of) {
        assertTrue(UplcOptimizer.alphaEquals(expected, actual), () -> actual + " instead of " + expected + " from " + of);
    }

    private static int size(Term term) {
        return UplcFlatEncoder.encodeProgram(Program.plutusV3(term)).length;
    }
}

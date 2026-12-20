package org.julclang.compiler.uplc.compact;

import org.julclang.compiler.CompilationContext;
import org.julclang.compiler.uplc.UplcOptimizer;
import org.julclang.core.Constant;
import org.julclang.core.DefaultFun;
import org.julclang.core.DefaultUni;
import org.julclang.core.Program;
import org.julclang.core.Term;
import org.junit.jupiter.api.Test;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import static org.julclang.compiler.uplc.compact.CompactPrograms.add;
import static org.julclang.compiler.uplc.compact.CompactPrograms.call;
import static org.julclang.compiler.uplc.compact.CompactPrograms.constant;
import static org.julclang.compiler.uplc.compact.CompactPrograms.integer;
import static org.julclang.compiler.uplc.compact.CompactPrograms.let;
import static org.julclang.compiler.uplc.compact.CompactPrograms.trace;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ADR-079 D7: which calls are bound, where, and that each is made when it was and as often as it was, or once. */
class LeadingUnitsTest {

    private static final Term UNIT = constant(Constant.unit());
    private static final Term HEAD = Term.force(Term.builtin(DefaultFun.HeadList));
    private static final Term TAIL = Term.force(Term.builtin(DefaultFun.TailList));
    private static final Term X = Term.var(1);

    private static Term head(int variable) {
        return call(HEAD, Term.var(variable));
    }

    private static Term fields(Term... fields) {
        return new Term.Constr(0, List.of(fields));
    }

    // --- What is bound ---

    @Test
    void aCallThatLeadsAndIsRepeatedIsBound() {
        // \xs. (head xs, head xs, head xs) becomes \xs. let u = head xs in (u, u, u)
        rewritten(Term.lam("xs", fields(head(1), head(1), head(1))), Term.lam("xs", let(head(1), fields(X, X, X))));
        rewritten(Term.lam("xs", add(head(1), add(head(1), head(1)))), Term.lam("xs", let(head(1), add(X, add(X, X)))));
        rewritten(Term.lam("xs", new Term.Case(head(1), List.of(call(head(1), head(1)), UNIT))),
                Term.lam("xs", let(head(1), new Term.Case(X, List.of(call(X, X), UNIT)))));
        // Behind a trivial let, under a function and a thunk, in a branch: an occurrence may be anywhere in the scope.
        rewritten(Term.lam("xs", let(UNIT, fields(head(2), Term.lam("y", head(3)), Term.delay(head(2))))),
                Term.lam("xs", let(head(1), let(UNIT, fields(Term.var(2), Term.lam("y", Term.var(3)), Term.delay(Term.var(2)))))));
    }

    @Test
    void scopesAreBodiesThunksBranchesAndLets() {
        var twice = fields(head(1), head(1), head(1));
        var bound = let(head(1), fields(X, X, X));
        rewritten(Term.lam("xs", Term.delay(twice)), Term.lam("xs", Term.delay(bound)));
        rewritten(Term.lam("xs", new Term.Case(call(DefaultFun.MkNilData, UNIT), List.of(twice, UNIT))),
                Term.lam("xs", new Term.Case(call(DefaultFun.MkNilData, UNIT), List.of(bound, UNIT))));
        rewritten(Term.lam("xs", let(trace("t", UNIT), fields(head(2), head(2), head(2)))),
                Term.lam("xs", let(trace("t", UNIT), let(head(2), fields(X, X, X)))));
        // What a let binds is read inside it only.
        rewritten(let(call(DefaultFun.MkNilData, UNIT), twice), let(call(DefaultFun.MkNilData, UNIT), bound));
    }

    /** The tails of a record's field walk: each is bound after the one it is made of. */
    @Test
    void nestedCallsAreBoundInsideOut() {
        Term tail = call(TAIL, X);
        Term second = call(HEAD, call(TAIL, tail));
        Term program = Term.lam("xs", fields(second, second, second, call(HEAD, tail), tail));
        // let t = tail xs in let s = head (tail t) in (s, s, s, head t, t), but for tail t, which is bound too and then read once.
        var result = run(program);
        assertTrue(result instanceof Term.Lam(_, Term.Apply(Term.Lam _, var value)) && UplcOptimizer.alphaEquals(value, tail), result::toString);
        CompactOracles.assertSameUpToRepetition(program, result, () -> "D7");
        assertTrue(CompactEffects.of(call(result, list(3))).steps().size() < CompactEffects.of(call(program, list(3))).steps().size());
        var firstTail = CompactEffects.of(call(TAIL, list(3))).steps().getFirst();
        assertEquals(1, CompactEffects.of(call(result, list(3))).steps().stream().filter(firstTail::equals).count());
    }

    private static Term list(int length) {
        return constant(new Constant.ListConst(DefaultUni.INTEGER, java.util.Collections.nCopies(length, Constant.integer(5))));
    }

    @Test
    void aliasesAreTheirBuiltins() {
        // let h = force headList in \xs. (h xs, (force headList) xs): the same unit, and the leading one is kept as it is.
        rewritten(let(HEAD, Term.lam("xs", fields(call(Term.var(2), X), head(1), head(1)))),
                let(HEAD, Term.lam("xs", let(call(Term.var(2), X), fields(X, X, X)))));
        rewritten(let(Term.builtin(DefaultFun.HeadList), Term.lam("xs", fields(call(Term.force(Term.var(2)), X), head(1), head(1)))),
                let(Term.builtin(DefaultFun.HeadList), Term.lam("xs", let(call(Term.force(Term.var(2)), X), fields(X, X, X)))));
    }

    // --- What is not ---

    @Test
    void aCallThatDoesNotLeadStays() {
        for (var before : List.of(trace("first", UNIT), call(DefaultFun.DivideInteger, integer(1), integer(0)), Term.force(UNIT),
                call(UNIT, UNIT), new Term.Case(UNIT, List.of(UNIT)), Term.force(HEAD), let(UNIT, UNIT))) {
            keptIn(Term.lam("xs", fields(before, head(1), head(1))));
            keptIn(Term.lam("xs", call(Term.lam("a", Term.lam("b", UNIT)), before, fields(head(1), head(1)))));
        }
        keptIn(Term.lam("xs", Term.lam("y", fields(Term.lam("z", head(3)), UNIT))));
        // In a thunk and beside it: neither occurrence leads a scope that holds both.
        keptIn(Term.lam("xs", fields(Term.delay(head(1)), Term.delay(head(1)))));
        keptIn(Term.lam("xs", new Term.Case(call(DefaultFun.MkNilData, UNIT), List.of(head(1), head(1)))));
        // Under-forced and over-forced functions fail before their argument is used.
        keptIn(Term.lam("xs", call(Term.force(HEAD), fields(head(1), head(1)))));
    }

    @Test
    void whatIsNotAUnitStays() {
        for (var repeated : List.of(trace("t", UNIT), call(Term.force(HEAD), X), call(Term.builtin(DefaultFun.HeadList), X), X, UNIT, HEAD,
                call(DefaultFun.AddInteger, X), call(X, X), Term.force(X),
                call(HEAD, call(X, X)), call(HEAD, trace("t", X)), call(HEAD, Term.lam("y", X)), fields(X, X), Term.error())) {
            keptIn(Term.lam("xs", fields(repeated, repeated, repeated, repeated)));
        }
        // Applied to more than it takes, the call inside is the unit, and what is applied to its result is none.
        var over = call(DefaultFun.AddInteger, X, X, X);
        assertEquals(1, LeadingUnits.run(Node.of(Term.lam("xs", fields(over, over, over, over)))).sites().size());
        // What only looks like a builtin: a variable of an alias, a partial application, and a force of one.
        var forced = call(Term.force(call(Term.builtin(DefaultFun.HeadList), UNIT)), X);
        keptIn(Term.lam("xs", fields(forced, forced, forced, forced)));
        var read = call(Term.var(2), X);
        keptIn(let(HEAD, let(X, Term.lam("xs", fields(read, read, read, read)))));
        keptIn(let(call(Term.force(Term.builtin(DefaultFun.MkCons)), UNIT), Term.lam("xs", fields(read, read, read, read))));
    }

    /** Forces, the builtin, the order of arguments, constants' types and values, and the declarations of variables decide. */
    @Test
    void unitsThatDifferAreNotOne() {
        var lists = List.of(new Constant.ListConst(DefaultUni.DATA, List.of()), new Constant.ListConst(DefaultUni.INTEGER, List.of()));
        keptIn(fields(call(HEAD, constant(lists.get(0))), call(HEAD, constant(lists.get(1)))));
        keptIn(fields(call(DefaultFun.SubtractInteger, integer(1), integer(2)), call(DefaultFun.SubtractInteger, integer(2), integer(1))));
        keptIn(fields(call(DefaultFun.AddInteger, integer(1), integer(2)), call(DefaultFun.SubtractInteger, integer(1), integer(2))));
        keptIn(fields(call(DefaultFun.LengthOfByteString, constant(Constant.byteString(new byte[1]))),
                call(DefaultFun.LengthOfByteString, constant(Constant.byteString(new byte[2])))));
        Term two = call(Term.force(Term.builtin(DefaultFun.IfThenElse)), Term.var(3), Term.var(2), Term.var(1));
        Term swapped = call(Term.force(Term.builtin(DefaultFun.IfThenElse)), Term.var(3), Term.var(1), Term.var(2));
        keptIn(Term.lam("c", Term.lam("f", Term.lam("g", fields(two, swapped)))));
        // Constants whose display texts are one.
        keptIn(fields(call(DefaultFun.AppendString, text("a"), text("b], StringConst[value=c")),
                call(DefaultFun.AppendString, text("a], StringConst[value=b"), text("c"))));
        keptIn(Term.lam("xs", Term.lam("ys", fields(head(1), head(2)))));
        // The same index and name, under two binders.
        keptIn(fields(Term.lam("x", head(1)), Term.lam("x", head(1))));
        keptIn(Term.lam("x", fields(let(UNIT, call(HEAD, X)), let(UNIT, call(HEAD, X)))));
        keptIn(Term.lam("xs", fields(head(1), call(TAIL, X))));
    }

    /** Equal constants are one unit however they are held: bytes, Data and lists compare by content. */
    @Test
    void unitsOfEqualConstantsAreOne() {
        Term one = call(DefaultFun.EqualsByteString, bytes(1, 2, 3), bytes(1, 2, 3));
        Term other = call(DefaultFun.EqualsByteString, bytes(1, 2, 3), bytes(1, 2, 3));
        rewritten(fields(one, other, one), let(one, fields(X, X, X)));
    }

    /** A binding that saves no bits is not made: of a call used twice it needs more than 4 bytes. */
    @Test
    void aBindingThatDoesNotPayIsNotMade() {
        keptIn(Term.lam("xs", fields(head(1), UNIT)));
        for (int uses = 2; uses < 6; uses++) {
            var occurrences = new Term[uses];
            java.util.Arrays.fill(occurrences, head(1));
            var program = Term.lam("xs", fields(occurrences));
            // 31 bits a use less 12 for the variable, against 31 and 8 for the binding.
            assertEquals(uses * (31 - 12) > 39, !UplcOptimizer.alphaEquals(run(program), program), uses + " uses");
        }
    }

    /**
     * I5: where another occurrence is reached too, a run costs no more. The binding takes an application, a lambda and two
     * variables there, so that occurrence takes four steps or more; a call of three, such as one through an alias, stays.
     */
    @Test
    void aCallOfThreeStepsIsNotBound() {
        Term bytes = call(DefaultFun.BData, bytes(11, 12, 13, 14));
        keptIn(Term.lam("x", new Term.Case(call(DefaultFun.EqualsData, bytes, bytes), List.of(Term.error(), UNIT))));
        Term alias = call(Term.var(1), Term.var(2));
        keptIn(Term.lam("xs", let(HEAD, fields(alias, alias, alias, alias, alias, alias))));
        keptIn(fields(call(DefaultFun.MkNilData, UNIT), call(DefaultFun.MkNilData, UNIT), call(DefaultFun.MkNilData, UNIT),
                call(DefaultFun.MkNilData, UNIT)));
        // The leading one may be, since it is evaluated once either way; not another.
        rewritten(Term.lam("xs", let(HEAD, fields(alias, head(2), head(2)))), Term.lam("xs", let(HEAD, let(alias, fields(X, X, X)))));
        keptIn(Term.lam("xs", let(HEAD, fields(head(2), alias, head(2), head(2), head(2)))));
        // A call in it that is read from a binding is one step of it: what is left of the outer call is what it saves.
        Term inner = call(HEAD, X);
        Term outer = call(DefaultFun.UnIData, inner);
        var result = run(Term.lam("xs", fields(inner, inner, inner, outer, outer, outer)));
        assertTrue(UplcOptimizer.alphaEquals(result, Term.lam("xs", let(inner, fields(X, X, X, call(DefaultFun.UnIData, X),
                call(DefaultFun.UnIData, X), call(DefaultFun.UnIData, X))))), result::toString);
    }

    private static Term bytes(int... values) {
        var bytes = new byte[values.length];
        for (int i = 0; i < bytes.length; i++) bytes[i] = (byte) values[i];
        return constant(Constant.byteString(bytes));
    }

    @Test
    void aUnitThatReadsWhatTheScopeBindsIsBoundInside() {
        // \xs. let t = tail xs in (head t, head t): head t reads t, so it is bound in the let, not around it.
        var program = Term.lam("xs", let(call(TAIL, X), fields(head(1), head(1), head(1))));
        rewritten(program, Term.lam("xs", let(call(TAIL, X), let(head(1), fields(X, X, X)))));
    }

    /** What is bound later in the order of evaluation is not bound before what comes first, though its scope allows it. */
    @Test
    void theOrderOfBoundCallsIsKept() {
        // let y = \. in (head of y's list twice, head xs twice): the first reads the let, the second does not.
        var program = Term.lam("xs", let(constant(new Constant.ListConst(DefaultUni.DATA, List.of())),
                fields(head(1), head(1), head(1), head(2), head(2), head(2))));
        var result = run(program);
        CompactOracles.assertSameUpToRepetition(program, result, () -> "D7");
        assertEquals(CompactEffects.of(call(program, constant(new Constant.ListConst(DefaultUni.DATA, List.of())))).steps(),
                CompactEffects.of(call(result, constant(new Constant.ListConst(DefaultUni.DATA, List.of())))).steps());
    }

    /** {@code [[mkCons (head xs)] (tail xs)]}, the head through its alias, bound outside {@code \xs}. */
    private static Term cell() {
        return call(Term.force(Term.builtin(DefaultFun.MkCons)), call(Term.var(3), X), call(TAIL, X));
    }

    private static List<Integer> sites(Term... fields) {
        var program = let(HEAD, let(TAIL, Term.lam("xs", fields(fields))));
        CompactOracles.assertSameUpToRepetition(program, run(program), () -> "D7");
        return LeadingUnits.run(Node.of(program)).sites();
    }

    /** What is bound is trivial where it is read, so what comes after it leads. */
    @Test
    void whatFollowsABoundCallLeads() {
        Term second = call(TAIL, X);
        assertEquals(2, sites(head(1), head(1), head(1), second, second, second).size());
    }

    /** A call whose arguments do not pay is bound with them in it, and what comes after it leads. */
    @Test
    void whatFollowsACallThatWasBoundWhole() {
        Term third = call(DefaultFun.EqualsByteString, bytes(1, 2, 3), bytes(1, 2, 3));
        // head xs stands in both cells only, and does not pay; the cell does, and so does what follows it.
        assertEquals(2, sites(cell(), cell(), third, third).size());
    }

    /** The calls inside a cell that is read from its binding are gone: tail xs stands once more, and is no repetition. */
    @Test
    void whatIsInsideABoundCallIsNotCounted() {
        assertEquals(1, sites(cell(), cell(), call(TAIL, X)).size());
        assertEquals(2, sites(cell(), cell(), call(TAIL, X), call(TAIL, X), call(TAIL, X)).size());
    }

    // --- The logging builtins ---

    /** Each builtin is decided: one that can log when it succeeds is never a unit. Read from Plutus at f92b7d7d. */
    @Test
    void everyBuiltinIsLoggingOrNot() {
        assertEquals(EnumSet.of(DefaultFun.Trace), LeadingUnits.LOGGING);
        // The VM also knows PV12. D7 may only run on scripts accepted by the PV11 compiler target.
        var context = CompilationContext.pv11Defaults();
        var eligible = EnumSet.allOf(DefaultFun.class);
        eligible.removeIf(fun -> !CompactPhase.eligible(Program.plutusV3(Term.builtin(fun)), context));
        assertEquals(101, eligible.size(), "review successful logging before changing the PV11 builtin set");
        assertEquals(EnumSet.of(DefaultFun.MultiIndexArray, DefaultFun.Policies, DefaultFun.AssetCount,
                DefaultFun.KeepPolicies, DefaultFun.DropPolicies), EnumSet.complementOf(eligible));
    }

    // --- The definitions, on random programs (V1) ---

    /**
     * Undoing what the rule did gives what it read: each of its bindings, found by the number of them it reports, substituted
     * back gives the input, up to aliases. And each is of a unit, read at least twice, whose variable leads its body.
     */
    @Test
    void undoingTheBindingsGivesTheProgram() {
        int bound = 0;
        for (var program : CompactOracles.programs(9_000_000, 4_000)) {
            var node = LeadingUnits.run(Node.of(program));
            if (node.sites().isEmpty()) {
                assertTrue(UplcOptimizer.alphaEquals(program, Node.term(node.program())), program::toString);
                continue;
            }
            var result = Node.term(node.program());
            for (int site : node.sites()) {
                assertTrue(unitAt(program, site, List.of(), new int[1]), () -> "no unit at " + site + " of " + program);
            }
            var undone = new CompactReplay.Units();
            var expanded = undone.expand(result, List.of());
            assertEquals(node.sites().size(), undone.count, program::toString);
            bound += undone.count;
            assertTrue(UplcOptimizer.alphaEquals(CompactReplay.withoutAliases(program), CompactReplay.withoutAliases(expanded)),
                    () -> expanded + " instead of " + program);
        }
        assertTrue(bound > 300, bound + " bound");
    }

    /** Whether the node of {@code term} with the pre-order number {@code site} is a unit by the definition. */
    private static boolean unitAt(Term term, int site, List<CompactDefinitions.Alias> scope, int[] number) {
        if (number[0]++ == site) return CompactDefinitions.unit(term, scope);
        if (term instanceof Term.Apply(Term.Lam(_, var body), var value)) {
            number[0]++; // the lambda
            return unitAt(body, site, CompactDefinitions.push(scope, CompactDefinitions.alias(value)), number)
                    || unitAt(value, site, scope, number);
        }
        var inner = term instanceof Term.Lam ? CompactDefinitions.push(scope, null) : scope;
        return TestTerms.children(term).stream().anyMatch(child -> unitAt(child, site, inner, number));
    }

    /** What a read through an alias saves is what it takes, not what the leading one does written out. */
    @Test
    void occurrencesAreCountedAsTheyAreWritten() {
        Term fst = Term.force(Term.force(Term.builtin(DefaultFun.FstPair)));
        keptIn(let(fst, Term.lam("p", fields(call(fst, X), call(Term.var(2), X)))));
        // A force of an alias is none, so what is applied to it is no unit.
        var read = call(Term.force(Term.var(2)), X);
        keptIn(let(Term.builtin(DefaultFun.FstPair), let(Term.force(Term.var(1)), Term.lam("x", fields(read, read, read)))));
    }

    // --- Meaning and budget ---

    @Test
    void theRuleKeepsWhatAProgramDoes() {
        int changed = 0;
        for (var program : CompactOracles.programs(10_000_000, 4_000)) {
            var result = run(program);
            if (UplcOptimizer.alphaEquals(program, result)) continue;
            changed++;
            CompactOracles.assertSameUpToRepetition(program, result, () -> "D7");
        }
        assertTrue(changed > 250, changed + " changed");
    }

    /** I5: three steps a binding at most; here each scope is evaluated once, so three for each binding that runs. */
    @Test
    void aBindingCostsThreeStepsWhereOnlyTheLeadingCallRuns() {
        var program = Term.lam("xs", new Term.Case(head(1), List.of(UNIT, head(1), head(1), head(1))));
        var list = constant(new Constant.ListConst(DefaultUni.INTEGER, List.of(Constant.integer(0))));
        var before = CompactOracles.successBudget(call(program, list));
        var after = CompactOracles.successBudget(call(run(program), list));
        assertEquals(before.cpuSteps() + 3 * 16_000, after.cpuSteps());
        assertEquals(before.memoryUnits() + 3 * 100, after.memoryUnits());
    }

    /**
     * I5, on random programs: three steps at most for each time a binding is evaluated and read once, and none where it is
     * read again. A read past the first saves a call of four steps and takes one, so {@code n} evaluations with {@code r}
     * reads cost {@code 6n - 3r} steps at most. Traces in a copy of the program count both, as they happen.
     */
    @Test
    void aRunCostsAtMostWhatI5Allows() {
        int evaluations = 0;
        int again = 0;
        for (var program : CompactOracles.programs(11_000_000, 60_000)) {
            var result = run(program);
            if (UplcOptimizer.alphaEquals(program, result)) continue;
            var before = CompactOracles.successBudget(program);
            if (before == null) continue;
            var after = CompactOracles.successBudget(result);
            var run = CompactObservation.of(counted(result, List.of()), 0);
            // Only a run that came to its end has counted everything; the traces cost more than the run has.
            if (run.ending() == CompactObservation.Run.Ending.EXHAUSTED) continue;
            assertEquals(CompactObservation.Run.Ending.RETURNED, run.ending(), program::toString);
            var traces = run.traces();
            long evaluated = traces.stream().filter("#unit"::equals).count();
            long read = traces.stream().filter("#read"::equals).count();
            evaluations += (int) evaluated;
            again += (int) (read - evaluated);
            long steps = 6 * evaluated - 3 * read;
            assertTrue(after.cpuSteps() <= before.cpuSteps() + 16_000 * steps && after.memoryUnits() <= before.memoryUnits() + 100 * steps,
                    () -> after + " instead of " + before + " with " + evaluated + " evaluated and " + read + " read, of " + program);
        }
        assertTrue(evaluations > 100 && again > 60, evaluations + " evaluated, " + again + " read again");
    }

    /** A copy that traces each time a unit's binding is evaluated and each time it is read; {@code scope} tells the units. */
    private static Term counted(Term term, List<Boolean> scope) {
        return switch (term) {
            case Term.Var(var name) -> scope.get(scope.size() - name.index()) ? trace("#read", term) : term;
            case Term.Apply(Term.Lam(var name, var body), var value) when name.equals("#unit") ->
                    Term.apply(Term.lam(name, counted(body, with(scope, true))), trace("#unit", counted(value, scope)));
            case Term.Lam(var name, var body) -> Term.lam(name, counted(body, with(scope, false)));
            default -> TestTerms.mapChildren(term, child -> counted(child, scope));
        };
    }

    private static List<Boolean> with(List<Boolean> scope, boolean unit) {
        var inner = new java.util.ArrayList<>(scope);
        inner.add(unit);
        return inner;
    }

    /** A binding moves every variable past it one lambda away, and index 128 takes a byte more than 127. */
    @Test
    void aScriptThatWouldGrowIsLeftAsItIs() {
        var fields = new java.util.ArrayList<Term>(List.of(call(TAIL, call(TAIL, X)), call(TAIL, call(TAIL, X))));
        for (int i = 0; i < 200; i++) fields.add(Term.var(127));
        Term program = new Term.Constr(0, fields);
        for (int i = 0; i < 127; i++) program = Term.lam("x", program);
        assertTrue(!UplcOptimizer.alphaEquals(program, run(program)), "the rule binds here");
        var rewritten = CompactPhase.rewrite(program, Set.copyOf(CompactPhase.RULES), CompactPhase.Observer.NONE);
        assertTrue(UplcOptimizer.alphaEquals(program, rewritten.term()), rewritten::toString);
        assertEquals(List.of(), rewritten.steps());
    }

    /**
     * Every occurrence is counted, also the ones that take more as a variable: 12 bits are 20 from 128 lambdas on and 28 from
     * 16,384, and this unit takes 27. A program that is smaller as a whole for another reason would hide such a binding.
     */
    @Test
    void anOccurrenceFarFromTheBindingCountsForWhatItTakesThere() {
        Term unit = call(Term.force(Term.builtin(DefaultFun.NullList)), UNIT);
        keptIn(fields(unit, lambdas(127, fields(unit, unit))));
        rewritten(fields(unit, lambdas(120, fields(unit, unit))),
                let(unit, fields(Term.var(1), lambdas(120, fields(Term.var(121), Term.var(121))))));
        // Three near ones would pay for the binding, and twelve far ones cost more than the three save.
        var far = new Term.Constr(0, java.util.Collections.nCopies(12, unit));
        var inside = new Term.Constr(0, java.util.Collections.nCopies(12, Term.var(1)));
        // Only the program: a result this deep is more than the VM can write down on this stack.
        assertTrue(UplcOptimizer.alphaEquals(fields(unit, unit, unit, lambdas(16_383, let(unit, inside))),
                run(fields(unit, unit, unit, lambdas(16_383, far)))));
    }

    private static Term lambdas(int count, Term body) {
        for (int i = 0; i < count; i++) body = Term.lam("x", body);
        return body;
    }

    /** What a program needs is far from the bound on what is looked at: the rule does not become another one for its size. */
    @Test
    void theBoundOnWhatIsLookedAtIsFarAway() {
        for (int count : new int[] {10, 100, 1_000, 5_000}) {
            Term program = UNIT;
            for (int i = 0; i < count; i++) {
                program = Term.lam("x", fields(call(TAIL, X), call(TAIL, X), call(TAIL, X), program));
            }
            assertEquals(count, LeadingUnits.run(Node.of(program)).sites().size());
        }
    }

    @Test
    void longProgramsNeedNoStackAndLinearTime() throws InterruptedException {
        int length = 60_000;
        Term tails = X;
        Term lets = fields(call(HEAD, Term.var(length + 1)), call(HEAD, Term.var(length + 1)));
        Term thunks = UNIT;
        Term branches = UNIT;
        Term over = Term.builtin(DefaultFun.AddInteger);
        // One unit in each of these scopes, which pays in none of the outer ones; the innermost has units inside each other.
        // None of these programs uses up what LeadingUnits may look at: the most any uses is about 7% of it.
        Term chain = Term.var(length + 1);
        for (int i = 0; i < length; i++) chain = call(TAIL, chain);
        Term unpaid = fields(chain, chain);
        for (int i = 0; i < length; i++) {
            over = call(over, X);
            unpaid = let(call(DefaultFun.MkNilData, UNIT), unpaid);
            tails = call(TAIL, tails);
            lets = let(UNIT, lets);
            thunks = Term.delay(fields(call(DefaultFun.AddInteger, integer(i % 50), integer(1)), thunks));
            branches = new Term.Case(call(DefaultFun.AddInteger, integer(1), integer(i % 50)), List.of(branches, UNIT));
        }
        var programs = List.of(Term.lam("xs", fields(tails, tails)), Term.lam("xs", lets), thunks, branches, Term.lam("xs", over), Term.lam("xs", unpaid));
        var failure = new Throwable[1];
        var thread = new Thread(null, () -> {
            try {
                for (var program : programs) CompactPhase.rewrite(program, Set.of(LeadingUnits.RULE), CompactPhase.Observer.NONE);
            } catch (Throwable e) {
                failure[0] = e;
            }
        }, "small stack", 256 << 10);
        thread.start();
        thread.join(120_000);
        assertTrue(!thread.isAlive(), "not linear");
        if (failure[0] != null) throw new AssertionError(failure[0]);
    }

    private static Term text(String value) {
        return constant(Constant.string(value));
    }

    private static Term run(Term term) {
        return Node.term(LeadingUnits.run(Node.of(term)).program());
    }

    private static void rewritten(Term term, Term expected) {
        var result = run(term);
        assertTrue(UplcOptimizer.alphaEquals(expected, result), () -> result + " instead of " + expected);
        CompactOracles.assertSameUpToRepetition(term, result, () -> "D7");
    }

    private static void keptIn(Term term) {
        var result = LeadingUnits.run(Node.of(term));
        assertTrue(result.sites().isEmpty(), () -> Node.term(result.program()) + " from " + term);
    }
}

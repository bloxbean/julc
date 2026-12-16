package org.julclang.compiler.uplc.compact;

import org.julclang.compiler.CompactReport;
import org.julclang.compiler.CompilationContext;
import org.julclang.compiler.CompilerOptions;
import org.julclang.compiler.OptimizationLevel;
import org.julclang.compiler.uplc.UplcOptimizer;
import org.julclang.core.Constant;
import org.julclang.core.DefaultFun;
import org.julclang.core.Program;
import org.julclang.core.Term;
import org.julclang.core.flat.UplcFlatEncoder;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ADR-079 D10: the rules together, in every combination, and what the phase may touch (V5). */
class CompactPhaseTest {

    @Test
    void indexingRejectsEscapedUnknownAndRepeatedDeclarations() {
        var x = new Node.Binder("x");
        var y = new Node.Binder("x");
        var identity = new Node.Lam(x, new Node.Var(x));
        var escaped = new Node.Lam(y, new Node.Var(x));
        assertThrows(IllegalStateException.class, () -> Node.term(new Node.Apply(identity, escaped)));
        assertThrows(IllegalStateException.class, () -> Node.term(escaped));
        assertThrows(IllegalStateException.class, () -> Node.term(new Node.Apply(identity, identity)));
    }

    /** Every combination of rules, each of them alone and all of them included, keeps what a program does. */
    @Test
    void everyCombinationOfRulesKeepsWhatAProgramDoes() {
        int changed = 0;
        for (var rules : combinations()) {
            for (var program : CompactOracles.programs(1_000_000, 3_000)) {
                // D9's walks, with the sites they report: a fold is I3's exception only where D9 says it folded.
                var walks = new ArrayList<CompactOracles.Walk>();
                var result = CompactPhase.rewrite(program, rules, (rule, walk, before, sites, after) -> {
                    if (rule.equals(ClosedConstants.RULE)) {
                        // A walk of D9's is evidence only where D9 is one of the rules: without it, it is a defect.
                        assertTrue(rules.contains(ClosedConstants.RULE), () -> "D9's " + walk + " without D9 in " + rules);
                        walks.add(new CompactOracles.Walk(walk, before, sites, after));
                    }
                }).term();
                if (UplcOptimizer.alphaEquals(program, result)) continue;
                changed++;
                assertTrue(TestTerms.closed(result), () -> "open: " + result);
                CompactOracles.assertSameRun(rules, program, result, walks, rules::toString);
            }
        }
        assertTrue(changed > 2_000, changed + " programs changed");
    }

    /**
     * The oracle of the combinations grants a fold's exception to a reported site only (Codex's pair): D9 leaves
     * {@code mkNilPairData ()}, whose constant is longer than the call, so a program that lost that call is another program,
     * whether D9 reports nothing or reports a fold there.
     */
    @Test
    void aCallThatD9LeavesIsNoFold() {
        Term unit = Term.const_(Constant.unit());
        Term call = Term.apply(Term.builtin(DefaultFun.MkNilPairData), unit);
        Term before = Term.apply(Term.lam("_", unit), call);
        var all = Set.copyOf(CompactPhase.RULES);
        var d9 = Set.of(ClosedConstants.RULE);
        // D9 does leave it, alone and with every rule.
        assertTrue(UplcOptimizer.alphaEquals(before, CompactPhase.rewrite(before, d9, CompactPhase.Observer.NONE).term()));
        for (var rules : List.of(d9, all)) {
            assertThrows(AssertionError.class, () -> CompactOracles.assertSameRun(rules, before, unit, List.of(), () -> "no walk"));
            // A walk that claims the fold: site 3 is the call, which D9 does not fold; and no site at all.
            for (var sites : List.of(List.of(3), List.<Integer>of())) {
                var claimed = new CompactOracles.Walk("FOLD", before, sites, unit);
                assertThrows(AssertionError.class, () -> CompactOracles.assertSameRun(rules, before, unit, List.of(claimed), () -> "claimed"));
            }
        }
        // The control of the control: a call that D9 folds, and reports, is accepted, and is refused without its report.
        Term nil = Term.apply(Term.builtin(DefaultFun.MkNilData), unit);
        var walks = new ArrayList<CompactOracles.Walk>();
        var folded = CompactPhase.rewrite(nil, d9, (rule, walk, from, sites, after) -> walks.add(new CompactOracles.Walk(walk, from, sites, after))).term();
        assertTrue(folded instanceof Term.Const, folded::toString);
        CompactOracles.assertSameRun(d9, nil, folded, walks, () -> "a fold");
        assertThrows(AssertionError.class, () -> CompactOracles.assertSameRun(d9, nil, folded, List.of(), () -> "a fold without its report"));
    }

    /**
     * A FOLD report is evidence only where D9 is one of the rules (Codex's case): with D5 alone, {@code mkNilData ()}
     * against the list it makes, and a report of a fold at site 0, is a call that went missing.
     */
    @Test
    void aFoldReportedWithoutD9IsNoException() {
        Term nil = Term.apply(Term.builtin(DefaultFun.MkNilData), Term.const_(Constant.unit()));
        Term folded = Term.const_(ClosedConstants.folded(nil));
        var claimed = new CompactOracles.Walk("FOLD", nil, List.of(0), folded);
        for (var rules : List.of(Set.of(SingleUseInline.RULE), Set.of(SingleUseInline.RULE, CaseSimplify.RULE, LeadingUnits.RULE))) {
            assertThrows(AssertionError.class, () -> CompactOracles.assertSameRun(rules, nil, folded, List.of(claimed), rules::toString));
            assertThrows(AssertionError.class, () -> CompactOracles.assertSameRun(rules, nil, folded, List.of(), rules::toString));
        }
        // With D9 the same report is the exception it claims.
        CompactOracles.assertSameRun(Set.of(SingleUseInline.RULE, ClosedConstants.RULE), nil, folded, List.of(claimed), () -> "with D9");
    }

    /**
     * The ends are compared directly, beside the walks (Codex's case). The program is 1. A walk is claimed that starts
     * from 2 under thousands of identities and 8,192 functions that make an empty list and return their argument: it runs out
     * of budget, so it cannot be told from 1, nor from what FOLD makes of it, which has budget enough and returns 2.
     * Two steps that say nothing do not make 1 the same as 2.
     */
    @Test
    void stepsThatCannotBeToldApartDoNotMakeTheEndsTheSame() throws InterruptedException {
        var failure = new Throwable[1];
        var thread = new Thread(null, () -> {
            try {
                Term unit = Term.const_(Constant.unit());
                Term keep = Term.lam("a", Term.apply(Term.lam("_", Term.var(2)), Term.apply(Term.builtin(DefaultFun.MkNilData), unit)));
                // As many identities as take the run just past the budget of an observation, which the folds bring back
                // under it: what a run costs is linear in them.
                long none = CompactOracles.budget(between(0, keep)).cpuSteps();
                long each = (CompactOracles.budget(between(1_000, keep)).cpuSteps() - none) / 1_000;
                long over = 2_000_000_000L + 50_000_000L;
                Term between = between((int) ((over - none) / each), keep);
                var fold = ClosedConstants.fold(Node.of(between));
                assertEquals(8_192, fold.sites().size());
                Term folded = Node.term(fold.program());
                // The premise: the walk's two programs cannot be told apart, and its result is not the original.
                assertEquals(CompactObservation.Verdict.INCONCLUSIVE, CompactObservation.compare(CompactObservation.of(between), CompactObservation.of(folded)));
                Term one = Term.const_(Constant.integer(1));
                assertEquals(CompactObservation.Verdict.DIFFERENT, CompactObservation.compare(CompactObservation.of(one), CompactObservation.of(folded)));
                var walk = new CompactOracles.Walk("FOLD", between, fold.sites(), folded);
                var d9 = Set.of(ClosedConstants.RULE);
                try {
                    CompactOracles.assertSameRun(d9, one, folded, List.of(walk), () -> "1 against 2");
                } catch (AssertionError expected) {
                    return;
                }
                throw new AssertionError("the oracle took 1 for 2");
            } catch (Throwable e) {
                failure[0] = e;
            }
        }, "deep terms", 1L << 30);
        thread.start();
        thread.join(600_000);
        assertTrue(!thread.isAlive(), "not done");
        if (failure[0] != null) throw new AssertionError(failure[0]);
    }

    /** 2 under {@code identities} identities and then 8,192 applications of {@code keep}. */
    private static Term between(int identities, Term keep) {
        Term between = Term.const_(Constant.integer(2));
        for (int i = 0; i < identities; i++) between = Term.apply(Term.lam("x", Term.var(1)), between);
        for (int i = 0; i < 8_192; i++) between = Term.apply(keep, between);
        return between;
    }

    /** Each walk of a run keeps it too, so a walk that another undoes cannot hide. */
    @Test
    void everyStepOfTheRoundsKeepsWhatAProgramDoes() {
        for (var program : CompactOracles.programs(2_000_000, 1_200)) {
            CompactPhase.rewrite(program, Set.copyOf(CompactPhase.RULES), (rule, walk, before, sites, after) ->
                    CompactOracles.assertSameWalk(rule, walk, before, sites, after, () -> rule + " " + walk));
        }
    }

    /** A script that the ledger cannot deserialize fails, whatever a rule would drop from it, so it is not touched. */
    @Test
    void aProgramTheLedgerRefusesIsNotTouched() {
        for (var term : CompactPrograms.undecodable()) {
            var safe = Program.plutusV3(term);
            var context = context();
            assertSame(safe, CompactPhase.run(safe, context), term::toString);
            assertEquals(CompactReport.Emitted.PV11_SAFE, context.compactReport().emitted());
            assertTrue(context.compactReport().ineligible() != null && context.compactReport().steps().isEmpty());
        }
    }

    /** The chosen program is eligible, smaller than PV11_SAFE's, and what the report says. */
    @Test
    void theChosenProgramIsTheSmaller() {
        int chosen = 0;
        for (var term : CompactOracles.programs(3_000_000, 1_500)) {
            var safe = Program.plutusV3(term);
            var context = context();
            var result = CompactPhase.run(safe, context);
            var report = context.compactReport();
            int size = UplcFlatEncoder.encodeProgram(result).length;
            if (report.emitted() == CompactReport.Emitted.COMPACT) {
                chosen++;
                assertTrue(size < report.safe().flatBytes());
                assertEquals(report.compact().flatBytes(), size);
                assertTrue(LedgerEligibility.problem(result, context).isEmpty());
            } else {
                assertSame(safe, result);
            }
        }
        assertTrue(chosen > 500, chosen + " chosen");
    }

    /** I9: no rule reads a name. */
    @Test
    void renamingEveryBinderChangesNoByte() {
        for (var term : CompactOracles.programs(4_000_000, 1_000)) {
            assertArrayEquals(flat(term), flat(renamed(term, new int[1])), term::toString);
        }
    }

    private static byte[] flat(Term term) {
        return UplcFlatEncoder.encodeProgram(Program.plutusV3(CompactPhase.rewrite(term, Set.copyOf(CompactPhase.RULES),
                CompactPhase.Observer.NONE).term()));
    }

    private static Term renamed(Term term, int[] next) {
        return term instanceof Term.Lam(_, var body) ? Term.lam("n" + next[0]++ % 3, renamed(body, next))
                : TestTerms.mapChildren(term, child -> renamed(child, next));
    }

    /** A term is the same after its variables are resolved and indexed again. */
    @Test
    void namingATermAndBackIsTheIdentity() {
        for (var term : CompactOracles.programs(5_000_000, 1_000)) {
            assertTrue(UplcOptimizer.alphaEquals(term, Node.term(Node.of(term))), term::toString);
        }
    }

    private static List<Set<String>> combinations() {
        var combinations = new ArrayList<Set<String>>();
        for (int mask = 1; mask < 1 << CompactPhase.RULES.size(); mask++) {
            var rules = new HashSet<String>();
            for (int i = 0; i < CompactPhase.RULES.size(); i++) {
                if ((mask >> i & 1) == 1) rules.add(CompactPhase.RULES.get(i));
            }
            combinations.add(rules);
        }
        return combinations;
    }

    private static CompilationContext context() {
        return CompilationContext.resolve(new CompilerOptions().setOptimizationLevel(OptimizationLevel.PV11_COMPACT));
    }
}

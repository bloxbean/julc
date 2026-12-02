package org.julclang.compiler.uplc.compact;

import org.julclang.compiler.CompactReport;
import org.julclang.compiler.CompilationContext;
import org.julclang.compiler.CompilerOptions;
import org.julclang.compiler.OptimizationLevel;
import org.julclang.compiler.uplc.UplcOptimizer;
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
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ADR-079 D10: the rules together, in every combination, and what the phase may touch (V5). */
class CompactPhaseTest {

    /** Every combination of rules, each of them alone and all of them included, keeps what a program does. */
    @Test
    void everyCombinationOfRulesKeepsWhatAProgramDoes() {
        int changed = 0;
        for (var rules : combinations()) {
            for (var program : CompactOracles.programs(1_000_000, 3_000)) {
                var result = CompactPhase.rewrite(program, rules, CompactPhase.Observer.NONE).term();
                if (UplcOptimizer.alphaEquals(program, result)) continue;
                changed++;
                assertTrue(TestTerms.closed(result), () -> "open: " + result);
                CompactOracles.assertSame(rules, program, result, rules::toString);
            }
        }
        assertTrue(changed > 2_000, changed + " programs changed");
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

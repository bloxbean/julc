package org.julclang.compiler.backend;

import org.julclang.compiler.CompilationContext;
import org.julclang.compiler.CompilerOptions;
import org.julclang.compiler.OptimizationLevel;
import org.julclang.compiler.uplc.UplcOptimizer;
import org.julclang.compiler.uplc.compact.CompactPhase;
import org.julclang.core.DefaultFun;
import org.julclang.core.Term;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ADR-079 I5, as I6's fork checks it on what O16 and O17 report at their own stage: D3's program shares what the first's
 * did, O17 exactly what of it its census of D3's program found.
 */
class BoundaryForkSelectionTest {

    private static final String O16 = UplcOptimizer.SHARED_HANDLER_BINDINGS_RULE;
    private static final String O17 = UplcOptimizer.SHARED_CLOSED_VALUES_RULE;

    @Test
    void theSameSelectionPasses() {
        var selection = Map.of(O17, List.of("#headList"), O16, List.of("A.m"));
        assertTrue(BoundaryFork.sharesAsTheFirst(selection, selection, Map.of(O17, List.of("#headList"))));
    }

    @Test
    void aValueTheCensusDidNotFindMayGoUnshared() {
        assertTrue(BoundaryFork.sharesAsTheFirst(Map.of(O17, List.of("#headList", "#tailList")), Map.of(O17, List.of("#headList")),
                Map.of(O17, List.of("#headList"))));
        assertTrue(BoundaryFork.sharesAsTheFirst(Map.of(O17, List.of("#z")), Map.of(O17, List.of()), Map.of(O17, List.of())),
                "what a later rule makes of the program is not what O17 saw");
    }

    @Test
    void aValueTheCensusFoundMayNotGoUnshared() {
        assertFalse(BoundaryFork.sharesAsTheFirst(Map.of(O17, List.of("#headList")), Map.of(O17, List.of()),
                Map.of(O17, List.of("#headList"))));
    }

    @Test
    void noValueMoreIsShared() {
        assertFalse(BoundaryFork.sharesAsTheFirst(Map.of(O17, List.of("#headList")), Map.of(O17, List.of("#chooseUnit", "#headList")),
                Map.of(O17, List.of("#chooseUnit", "#headList"))));
        assertFalse(BoundaryFork.sharesAsTheFirst(Map.of(), Map.of(O17, List.of("#chooseUnit")), Map.of(O17, List.of("#chooseUnit"))));
    }

    @Test
    void withoutTheCensusTheFirstIsKept() {
        assertFalse(BoundaryFork.sharesAsTheFirst(Map.of(O17, List.of("#headList")), Map.of(O17, List.of()), Map.of()));
        assertFalse(BoundaryFork.sharesAsTheFirst(Map.of(O17, List.of()), Map.of(), Map.of(O17, List.of())));
    }

    @Test
    void o16SharesTheSame() {
        assertFalse(BoundaryFork.sharesAsTheFirst(Map.of(O16, List.of("A.a")), Map.of(O16, List.of("A.a", "A.b")), Map.of()));
        assertFalse(BoundaryFork.sharesAsTheFirst(Map.of(O16, List.of("A.a", "A.b")), Map.of(O16, List.of("A.a")), Map.of()));
        assertFalse(BoundaryFork.sharesAsTheFirst(Map.of(O16, List.of("A.a")), Map.of(), Map.of()));
        assertTrue(BoundaryFork.sharesAsTheFirst(Map.of(O16, List.of("A.a")), Map.of(O16, List.of("A.a")), Map.of()));
    }

    /**
     * Only D3's candidate of the compact fork is given what to share (CX-R9, CX-R18): a compilation's own context chooses for
     * itself, and so does a candidate at a level where the fork does not run, whose optimizer is then {@code PV11_SAFE}'s.
     */
    @Test
    void onlyACandidateOfTheCompactForkIsGivenASelection() {
        var given = Map.of(O17, List.of("#headList"));
        var safe = CompilationContext.resolve(new CompilerOptions().setOptimizationLevel(OptimizationLevel.PV11_SAFE));
        assertThrows(IllegalStateException.class, () -> safe.giveSharedSelections(given));
        assertThrows(IllegalStateException.class, () -> safe.candidate().giveSharedSelections(given), "a historical level");
        var compact = CompilationContext.resolve(new CompilerOptions().setOptimizationLevel(OptimizationLevel.PV11_COMPACT));
        assertThrows(IllegalStateException.class, () -> compact.giveSharedSelections(given));
        assertDoesNotThrow(() -> compact.candidate().giveSharedSelections(given));
        var withoutD3 = CompilationContext.resolve(new CompilerOptions().setOptimizationLevel(OptimizationLevel.PV11_COMPACT)
                .disableOptimizationRule(CompactPhase.BOUNDARY_FUNCTIONS_RULE));
        assertThrows(IllegalStateException.class, () -> withoutD3.candidate().giveSharedSelections(given), "no fork without D3");
        var sourceMap = CompilationContext.resolve(new CompilerOptions().setOptimizationLevel(OptimizationLevel.PV11_COMPACT)
                .setSourceMapEnabled(true));
        assertThrows(IllegalStateException.class, () -> sourceMap.candidate().giveSharedSelections(given), "a source-map build");
        // Codex's case: one occurrence of a closed value at PV11_SAFE is left as it is.
        var one = Term.force(Term.builtin(DefaultFun.HeadList));
        assertEquals(one, new UplcOptimizer(safe.candidate()).optimize(one));
    }
}

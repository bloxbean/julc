package org.julclang.compiler.backend;

import org.julclang.compiler.CompilationContext;
import org.julclang.compiler.CompilerOptions;
import org.julclang.compiler.OptimizationLevel;
import org.julclang.compiler.uplc.UplcOptimizer;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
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

    /** Only a candidate of the fork is given what to share: a compilation's own context chooses for itself (CX-R9). */
    @Test
    void onlyACandidateIsGivenASelection() {
        var context = CompilationContext.resolve(new CompilerOptions().setOptimizationLevel(OptimizationLevel.PV11_SAFE));
        assertThrows(IllegalStateException.class, () -> context.giveSharedSelections(Map.of(O17, List.of("#headList"))));
        assertDoesNotThrow(() -> context.candidate().giveSharedSelections(Map.of(O17, List.of("#headList"))));
    }
}

package org.julclang.e2e;

import org.julclang.compiler.CompactReport;
import org.julclang.compiler.OptimizationLevel;
import org.julclang.core.flat.UplcFlatDecoder;
import org.julclang.core.flat.UplcFlatEncoder;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/** Offline: the V11 fixture is one on which every rule of ADR-079 that is implemented applies, so the node sees them. */
@Tag("onchain-harness")
@Tag("compact-onchain")
class CompactGateFixtureTest {

    @Test
    void everyRuleAppliesAndTheCompactProgramIsSmaller() {
        var safe = CompactGateFixture.compile(OptimizationLevel.PV11_SAFE);
        var compact = CompactGateFixture.compile(OptimizationLevel.PV11_COMPACT);
        assertTrue(CompactGateFixture.compactEmitted(compact), String.valueOf(compact.compactReport()));
        var rules = compact.compactReport().steps().stream().map(CompactReport.Step::rule).collect(Collectors.toSet());
        System.out.println("COMPACT_GATE_FIXTURE safe=" + UplcFlatEncoder.encodeProgram(safe.program()).length
                + " compact=" + UplcFlatEncoder.encodeProgram(compact.program()).length + " rules=" + rules);
        assertEquals(java.util.Set.of("pv11.o20.single-use-inline", "pv11.o21.case-simplify", "pv11.o22.leading-unit-sharing"), rules);
        byte[] flat = UplcFlatEncoder.encodeProgram(compact.program());
        assertTrue(flat.length < UplcFlatEncoder.encodeProgram(safe.program()).length);
        assertArrayEquals(flat, UplcFlatEncoder.encodeProgram(UplcFlatDecoder.decodeProgram(flat)));
    }
}

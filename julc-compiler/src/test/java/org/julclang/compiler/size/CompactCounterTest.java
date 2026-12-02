package org.julclang.compiler.size;

import org.julclang.compiler.CompilerOptions;
import org.julclang.compiler.CompilerTestVm;
import org.julclang.compiler.OptimizationLevel;
import org.julclang.compiler.codegen.SharedBindings;
import org.julclang.compiler.uplc.UplcOptimizer;
import org.julclang.vm.JulcVm;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ADR-079's cost gate on {@link CounterBenchmarkTest}'s transactions, accepted and rejected: each costs no more at the compact
 * level than at {@code PV11_SAFE}, with O16 and O17 on and off, and has the same outcome, failure text and traces.
 */
class CompactCounterTest {

    @Test
    void everyTransactionDoesTheSameForNoMore() throws IOException {
        String source = CounterBenchmarkTest.resource("/size/PlainCounter.java.txt");
        JulcVm vm = CompilerTestVm.pv11();
        for (var off : List.<List<String>>of(List.of(), List.of(SharedBindings.RULE), List.of(UplcOptimizer.SHARED_CLOSED_VALUES_RULE),
                List.of(SharedBindings.RULE, UplcOptimizer.SHARED_CLOSED_VALUES_RULE))) {
            var safe = CounterBenchmarkTest.julc("PV11_SAFE", source, options(OptimizationLevel.PV11_SAFE, off));
            var compact = CounterBenchmarkTest.julc("PV11_COMPACT", source, options(OptimizationLevel.PV11_COMPACT, off));
            System.out.printf("%nPlainCounter without %s: %d -> %d FLAT bytes%n", off, safe.flatSize(), compact.flatSize());
            assertTrue(compact.flatSize() < safe.flatSize(), off.toString());
            for (var scenario : CounterBenchmarkTest.SCENARIOS) {
                // Each script has its own hash, so its own context; nothing in it changes a budget but the script.
                var before = CounterBenchmarkTest.Run.of(vm.evaluateWithArgs(safe.program(), List.of(scenario.context().apply(safe))));
                var after = CounterBenchmarkTest.Run.of(vm.evaluateWithArgs(compact.program(), List.of(scenario.context().apply(compact))));
                assertEquals(scenario.accepts(), after.accepted(), scenario.name());
                assertEquals(before.accepted(), after.accepted(), scenario.name());
                assertEquals(before.error(), after.error(), scenario.name());
                assertEquals(before.traces(), after.traces(), scenario.name());
                assertTrue(after.budget().cpuSteps() <= before.budget().cpuSteps()
                        && after.budget().memoryUnits() <= before.budget().memoryUnits(), scenario.name() + " " + off + ": "
                        + after.budget() + " instead of " + before.budget());
                System.out.printf("  %-30s cpu %11d -> %11d  mem %8d -> %8d%n", scenario.name(), before.budget().cpuSteps(),
                        after.budget().cpuSteps(), before.budget().memoryUnits(), after.budget().memoryUnits());
            }
        }
    }

    private static CompilerOptions options(OptimizationLevel level, List<String> off) {
        var options = new CompilerOptions().setOptimizationLevel(level);
        off.forEach(options::disableOptimizationRule);
        return options;
    }
}

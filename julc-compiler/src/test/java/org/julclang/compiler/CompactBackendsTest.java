package org.julclang.compiler;

import org.julclang.compiler.uplc.UplcOptimizer;
import org.julclang.core.PlutusData;
import org.julclang.core.Program;
import org.julclang.core.flat.UplcFlatDecoder;
import org.julclang.core.flat.UplcFlatEncoder;
import org.julclang.stdlib.StdlibRegistry;
import org.julclang.vm.EvalResult;
import org.julclang.vm.ExBudget;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ADR-079 V11 and the cost gate, on the fixtures of every optimizer rule and their inputs: the compact level's program does
 * what {@code PV11_SAFE}'s does on the Java VM, Truffle and Scalus, Java and Truffle agree on its exact budget, and a run
 * that succeeds costs no more. Each program is also read back from its FLAT encoding, as a node reads it.
 */
@Tag("pair-case-backends")
class CompactBackendsTest {

    @Test
    void everyBackendDoesWhatItDoesAtPv11Safe() {
        int runs = 0;
        int successes = 0;
        int compacted = 0;
        var problems = new ArrayList<String>();
        for (var entry : Adr060Corpus.entries()) {
            if (entry.inputs() == null || entry.inputs().isEmpty()) continue;
            var safe = compile(entry, OptimizationLevel.PV11_SAFE).program();
            var result = compile(entry, OptimizationLevel.PV11_COMPACT);
            var compact = UplcFlatDecoder.decodeProgram(UplcFlatEncoder.encodeProgram(result.program()));
            if (result.compactReport().emitted() == CompactReport.Emitted.COMPACT) compacted++;
            for (int i = 0; i < entry.inputs().size(); i++) {
                var args = entry.inputs().get(i);
                runs++;
                ExBudget javaBudget = null;
                for (var vm : List.of("Java", "Truffle", "Scalus")) {
                    var label = entry.id() + " input " + i + " on " + vm;
                    var before = run(vm, safe, args);
                    var after = run(vm, compact, args);
                    if (!same(before, after, vm)) problems.add(label + ": " + after + " instead of " + before);
                    if (after instanceof EvalResult.Success) {
                        if (vm.equals("Java")) successes++;
                        var was = before.budgetConsumed();
                        var is = after.budgetConsumed();
                        if (is.cpuSteps() > was.cpuSteps() || is.memoryUnits() > was.memoryUnits()) {
                            problems.add(label + ": " + is + " costs more than " + was);
                        }
                    }
                    if (vm.equals("Java")) javaBudget = after.budgetConsumed();
                    if (vm.equals("Truffle") && !after.budgetConsumed().equals(javaBudget)) {
                        problems.add(label + ": " + after.budgetConsumed() + ", but Java " + javaBudget);
                    }
                }
            }
        }
        assertEquals(List.of(), problems);
        assertTrue(runs > 150 && successes > 100, runs + " runs, " + successes + " successes");
        System.out.println("ADR-079 V11: " + runs + " runs, " + successes + " successes, " + compacted + " compacted programs");
    }

    private static EvalResult run(String vm, Program program, List<PlutusData> args) {
        return CompilerTestVm.pv11(vm).evaluateWithArgs(program, args);
    }

    /**
     * The same outcome, result and traces; every result here is a constant or a constructor of them, which compare
     * structurally. Scalus prints terms in its failures, and the rewritten term is another (ADR-079 I4).
     */
    private static boolean same(EvalResult before, EvalResult after, String vm) {
        if (before instanceof EvalResult.Success was && after instanceof EvalResult.Success is) {
            return UplcOptimizer.alphaEquals(was.resultTerm(), is.resultTerm()) && was.traces().equals(is.traces());
        }
        if (before instanceof EvalResult.Failure was && after instanceof EvalResult.Failure is) {
            return (vm.equals("Scalus") || was.error().equals(is.error())) && was.traces().equals(is.traces());
        }
        return false;
    }

    private static CompileResult compile(Adr060Corpus.Entry entry, OptimizationLevel level) {
        var compiler = new JulcCompiler(StdlibRegistry.defaultRegistry(), new CompilerOptions().setOptimizationLevel(level));
        return entry.validator() ? compiler.compile(entry.source()) : compiler.compileMethod(entry.source(), entry.method());
    }
}

package org.julclang.difftest;

import org.julclang.compiler.CompilerOptions;
import org.julclang.compiler.JulcCompiler;
import org.julclang.compiler.OptimizationLevel;
import org.julclang.compiler.corpus.CorpusRecorder;
import org.julclang.compiler.corpus.FileCorpusRecorder;
import org.julclang.core.PlutusData;
import org.julclang.core.flat.UplcFlatDecoder;
import org.julclang.core.flat.UplcFlatEncoder;
import org.julclang.stdlib.StdlibRegistry;
import org.julclang.vm.EvalResult;
import org.julclang.vm.JulcVm;
import org.julclang.vm.OptimizationCostProfiles;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** ADR-082. Run the emitted experiment on the exact inputs used by the standard JVM/UPLC matrix. */
class DirectRecursionDifferentialTest {
    private static final String RULE = "pv11.direct-recursion.v1";
    private static final DiffConfig COMPACT = new DiffConfig(OptimizationLevel.PV11_COMPACT, "Java");
    private static final String SOURCE = """
            import java.math.BigInteger;
            import org.julclang.stdlib.Builtins;

            public class Walk {
                static long mark(String label, long x) {
                    return Builtins.unIData(Builtins.trace(label, Builtins.iData(x))).longValue();
                }

                public static BigInteger loop(long limit, long failAt) {
                    long i = 0;
                    long acc = 7;
                    while (i < limit) {
                        acc = mark("step", acc + i);
                        if (i == failAt) {
                            acc = Builtins.unIData(Builtins.error()).longValue();
                        }
                        i = i + 1;
                    }
                    return BigInteger.valueOf(mark("done", acc));
                }

                static long next(long n, long failAt) {
                    long value = mark("argument", n - 1);
                    if (n == failAt) return Builtins.unIData(Builtins.error()).longValue();
                    return value;
                }

                static long sum(long n, long failAt) {
                    if (n <= 0) return mark("base", 0);
                    return mark("return", n + sum(next(n, failAt), failAt));
                }

                public static BigInteger recursive(long limit, long failAt) {
                    return BigInteger.valueOf(sum(limit, failAt));
                }
            }
            """;

    @Test
    void loopWithCapturedFailurePosition() {
        compare("loop");
    }

    @Test
    void recursionWithWorkAfterTheCall() {
        compare("recursive");
    }

    @Test
    void recordedExperimentAndItsOverrideReplayOnlyAtCompact(@TempDir Path dir) throws IOException {
        var recorder = new FileCorpusRecorder(dir.toString());
        var source = new CorpusRecorder.Source(SOURCE, "Walk.java");
        for (boolean disable : List.of(false, true)) {
            var options = new CompilerOptions().setOptimizationLevel(COMPACT.level()).enableCompactExperiment(RULE);
            if (disable) options.disableOptimizationRule(RULE);
            recorder.record("compileMethod", "recursive", source, List.of(), StdlibRegistry.defaultRegistry(),
                    CorpusRecorder.Options.of(options));
        }
        var corpus = new Adr068Corpus(dir);
        corpus.addRecorded(dir, "recorded");
        assertEquals(2, corpus.sorted().size());
        for (var entry : corpus.sorted()) {
            var replay = entry.rootAlone();
            assertEquals(List.of(RULE), replay.compactExperiments);
            for (var level : OptimizationLevel.values()) {
                var restored = Adr068Ledger.options(replay, level, false);
                var result = Adr068Ledger.invoke(replay, restored);
                assertFalse(result.hasErrors(), () -> result.diagnostics().toString());
                if (level == COMPACT.level()) {
                    assertEquals(!entry.disabledRules.contains(RULE),
                            result.compactReport().steps().stream().anyMatch(step -> RULE.equals(step.rule())));
                } else {
                    assertTrue(restored.getCompactExperiments().isEmpty());
                    assertTrue(restored.getDisabledOptimizationRules().isEmpty());
                }
            }
        }
    }

    private static void compare(String method) {
        var runner = DiffRunner.standard();
        var vm = JulcVm.create("Java");
        var costs = OptimizationCostProfiles.PLUTUS_V3_PV11_COSTS_V1;
        vm.setCostModelParams(costs.costModelParameters(), costs.target());
        var options = new CompilerOptions().setOptimizationLevel(COMPACT.level()).enableCompactExperiment(RULE);
        var result = new JulcCompiler(StdlibRegistry.defaultRegistry(), options).compileMethod(SOURCE, method);
        assertTrue(result.compactReport().steps().stream().anyMatch(step -> RULE.equals(step.rule())),
                () -> method + " never exercised " + RULE + ": " + result.compactReport());
        var flat = UplcFlatEncoder.encodeProgram(result.program());
        var program = UplcFlatDecoder.decodeProgram(flat);
        // Sweep every reachable failure and both sides of the loop bounds.
        for (int limit : List.of(-1, 0, 1, 2, 5, 16, 64)) {
            for (int failAt = -1; failAt <= limit + 1; failAt++) {
                var input = new DiffCase(method + "(" + limit + ", " + failAt + ")", SOURCE, "Walk", method,
                        List.of(PlutusData.integer(limit), PlutusData.integer(failAt)));
                var report = runner.run(input);
                assertTrue(report.all(Verdict.Kind.AGREE), report::describe);
                boolean fails = method.equals("loop") ? 0 <= failAt && failAt < limit : 0 < failAt && failAt <= limit;
                assertEquals(fails, report.jvm() instanceof Observation.Failure, report::describe);
                var ordinary = report.results().get(COMPACT);
                var actual = vm.evaluateWithArgs(program, input.args(), UplcExecutor.BUDGET);
                Observation observed = switch (actual) {
                    case EvalResult.Success s -> new Observation.Value(
                            ValueMapping.fromTerm(s.resultTerm(), ValueMapping.Representation.INTEGER), s.traces());
                    case EvalResult.Failure f -> new Observation.Failure(f.error(), f.traces());
                    case EvalResult.BudgetExhausted b -> fail("Exhausted budget for " + input.name());
                };
                var verdict = Verdict.compare(report.jvm(), observed);
                assertEquals(Verdict.Kind.AGREE, verdict.kind(), () -> report.describe() + "\n" + RULE + ": " + verdict);
                assertEquals(ordinary.uplc(), observed, input.name());
                assertTrue(flat.length < ordinary.measurement().scriptBytes(), input.name());
                assertTrue(actual.budgetConsumed().cpuSteps() <= ordinary.measurement().cpu(), input.name());
                assertTrue(actual.budgetConsumed().memoryUnits() <= ordinary.measurement().memory(), input.name());
            }
        }
    }
}

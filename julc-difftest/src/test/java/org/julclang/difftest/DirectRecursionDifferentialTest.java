package org.julclang.difftest;

import org.julclang.compiler.CompilerOptions;
import org.julclang.compiler.JulcCompiler;
import org.julclang.compiler.OptimizationLevel;
import org.julclang.compiler.corpus.CorpusRecorder;
import org.julclang.compiler.corpus.FileCorpusRecorder;
import org.julclang.core.PlutusData;
import org.julclang.core.Program;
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

/** ADR-086. Run the previous compact trial on the exact inputs used by the standard JVM/UPLC matrix. */
class DirectRecursionDifferentialTest {
    private static final String RULE = "pv11.direct-recursion.v1";
    private static final DiffConfig COMPACT = new DiffConfig(OptimizationLevel.COMPACT, "Java");
    private static final String SOURCE = """
            import java.math.BigInteger;
            import org.julclang.core.types.JulcList;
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

                public static BigInteger indexed(JulcList<BigInteger> values, long stop) {
                    BigInteger total = BigInteger.ZERO;
                    long i = 0;
                    while (i < stop) {
                        total = total.add(values.get(mark("index", i)));
                        i = i + 1;
                    }
                    return total;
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
    void promotedArrayReadsKeepTraceAndFirstInvalidIndex() {
        var runner = DiffRunner.standard();
        var comparison = compilePair("indexed", true);
        for (var values : List.of(new PlutusData.ListData(List.of()),
                new PlutusData.ListData(List.of(PlutusData.integer(-1))),
                new PlutusData.ListData(List.of(PlutusData.integer(2), PlutusData.integer(0), PlutusData.integer(42))))) {
            for (long stop = -1; stop <= 5; stop++) {
                var input = new DiffCase("indexed/" + values + "/" + stop, SOURCE, "Walk", "indexed",
                        List.of(values, PlutusData.integer(stop)));
                var report = runner.run(input);
                assertTrue(report.all(Verdict.Kind.AGREE), report::describe);
                assertEquals(stop > values.items().size(), report.jvm() instanceof Observation.Failure, report::describe);
                comparison.check(input, report.results().get(new DiffConfig(OptimizationLevel.COMPACT, "Java", true)).uplc());
            }
        }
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

    private static Pair compilePair(String method, boolean listPromotion) {
        var options = new CompilerOptions().setListToArrayPromotion(listPromotion);
        var current = new JulcCompiler(StdlibRegistry.defaultRegistry(), options).compileMethod(SOURCE, method);
        assertTrue(current.compactReport().steps().stream().anyMatch(step -> RULE.equals(step.rule())),
                () -> method + " never exercised " + RULE + ": " + current.compactReport());
        assertEquals(listPromotion, current.optimizationReport().appliedRules().contains("pv11.o9.list-to-array"));
        var previous = new JulcCompiler(StdlibRegistry.defaultRegistry(), options.disableOptimizationRule(RULE))
                .compileMethod(SOURCE, method);
        assertTrue(previous.compactReport().steps().stream().noneMatch(step -> RULE.equals(step.rule())));
        assertEquals(previous.optimizationReport().appliedRules(), current.optimizationReport().appliedRules());
        var before = UplcFlatEncoder.encodeProgram(previous.program());
        var after = UplcFlatEncoder.encodeProgram(current.program());
        assertTrue(after.length < before.length, method);
        var vm = JulcVm.create("Java");
        var costs = OptimizationCostProfiles.PLUTUS_V3_PV11_COSTS_V1;
        vm.setCostModelParams(costs.costModelParameters(), costs.target());
        return new Pair(vm, UplcFlatDecoder.decodeProgram(before), UplcFlatDecoder.decodeProgram(after));
    }

    private record Pair(JulcVm vm, Program before, Program after) {
        void check(DiffCase input, Observation expected) {
            var previous = vm.evaluateWithArgs(before, input.args(), UplcExecutor.BUDGET);
            var current = vm.evaluateWithArgs(after, input.args(), UplcExecutor.BUDGET);
            for (var run : List.of(previous, current)) {
                Observation observed = switch (run) {
                    case EvalResult.Success s -> new Observation.Value(
                            ValueMapping.fromTerm(s.resultTerm(), ValueMapping.Representation.INTEGER), s.traces());
                    case EvalResult.Failure f -> new Observation.Failure(f.error(), f.traces());
                    case EvalResult.BudgetExhausted b -> fail("Exhausted budget for " + input.name());
                };
                assertEquals(expected, observed, input.name());
            }
            assertTrue(current.budgetConsumed().cpuSteps() <= previous.budgetConsumed().cpuSteps(), input.name());
            assertTrue(current.budgetConsumed().memoryUnits() <= previous.budgetConsumed().memoryUnits(), input.name());
        }
    }

    private static void compare(String method) {
        var runner = DiffRunner.standard();
        var comparison = compilePair(method, false);
        // Sweep every reachable failure and both sides of the loop bounds.
        for (int limit : List.of(-1, 0, 1, 2, 5, 16, 64)) {
            for (int failAt = -1; failAt <= limit + 1; failAt++) {
                var input = new DiffCase(method + "(" + limit + ", " + failAt + ")", SOURCE, "Walk", method,
                        List.of(PlutusData.integer(limit), PlutusData.integer(failAt)));
                var report = runner.run(input);
                assertTrue(report.all(Verdict.Kind.AGREE), report::describe);
                boolean fails = method.equals("loop") ? 0 <= failAt && failAt < limit : 0 < failAt && failAt <= limit;
                assertEquals(fails, report.jvm() instanceof Observation.Failure, report::describe);
                comparison.check(input, report.results().get(COMPACT).uplc());
            }
        }
    }
}

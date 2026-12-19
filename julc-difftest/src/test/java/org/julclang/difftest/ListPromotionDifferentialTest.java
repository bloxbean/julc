package org.julclang.difftest;

import org.julclang.compiler.OptimizationLevel;
import org.julclang.core.PlutusData;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/** ADR-084. Exercise the same source and inputs across both flag settings in one compiler cache. */
class ListPromotionDifferentialTest {
    private static final String SOURCE = """
            import java.math.BigInteger;
            import org.julclang.core.types.JulcList;
            import org.julclang.stdlib.Builtins;

            public class Reads {
                public static BigInteger read(JulcList<BigInteger> xs, long i, long j) {
                    var first = xs.get(i);
                    var second = xs.get(Builtins.unIData(Builtins.trace("second", Builtins.iData(
                            BigInteger.valueOf(j)))).longValue());
                    return first.add(second);
                }

                public static BigInteger loop(JulcList<BigInteger> xs, long start, long stop) {
                    long i = start;
                    BigInteger total = BigInteger.ZERO;
                    while (i < stop) {
                        total = total.add(xs.get(i));
                        i = i + 1;
                    }
                    return total;
                }
            }
            """;

    @Test
    void promotionPreservesJvmValuesFailuresAndOrderedTraces() {
        var runner = DiffRunner.standard();
        for (int length : List.of(0, 1, 8, 64)) {
            var list = new PlutusData.ListData(IntStream.range(0, length)
                    .mapToObj(i -> (PlutusData) PlutusData.integer(i * 7 - 9)).toList());
            for (var method : List.of("read", "loop")) {
                for (int i : List.of(-1, 0, length - 1, length)) {
                    for (int j : List.of(-1, 0, 1, length - 1, length, length + 1)) {
                        var input = new DiffCase(method + "/" + length + "/" + i + "/" + j, SOURCE, "Reads", method,
                                List.of(list, PlutusData.integer(i), PlutusData.integer(j)));
                        var report = runner.run(input);
                        assertTrue(report.all(Verdict.Kind.AGREE), report::describe);
                        boolean failure = method.equals("read") ? i < 0 || i >= length || j < 0 || j >= length
                                : i < j && (i < 0 || j > length);
                        assertEquals(failure, report.jvm() instanceof Observation.Failure, report::describe);
                        for (var level : List.of(OptimizationLevel.SAFE, OptimizationLevel.COMPACT)) {
                            var plain = report.results().get(new DiffConfig(level, "Java"));
                            var promoted = report.results().get(new DiffConfig(level, "Java", true));
                            assertTrue(promoted.measurement().scriptBytes() < plain.measurement().scriptBytes(), report::describe);
                            if (length == 64 && i == 0 && j == (method.equals("read") ? 63 : 64)) {
                                assertTrue(promoted.measurement().cpu() < plain.measurement().cpu(), report::describe);
                            }
                            if (length == 64 && i == 0 && j == 0 && method.equals("loop")) {
                                // Even an empty loop can pay for conversion. Keep the tradeoff visible.
                                assertTrue(promoted.measurement().cpu() > plain.measurement().cpu(), report::describe);
                            }
                        }
                    }
                }
            }
        }
    }
}

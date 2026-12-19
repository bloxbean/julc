package org.julclang.difftest;

import org.julclang.compiler.OptimizationLevel;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Compares the levels of one case with each other, beside the comparison of each with the JVM (ADR-079 V4).
 * <p>
 * The JVM has no operand limits, no strict boundary and no exhausted budget, so a level that turned a failure into a
 * success could agree with the JVM better than the level that kept it, and a pinned divergence could change on one level
 * without its verdict changing (issue #360). The script-size level promises more than agreement with Java: it does what
 * {@code SAFE}'s script does, failure text included (ADR-079 I1, I4), and that is what {@code NONE}'s script does, up to
 * the text of a failure, which the optimizer may change. A run whose budget ended says nothing.
 */
final class LevelAlignment {

    private LevelAlignment() {
    }

    /** What the compact level does otherwise than {@code SAFE} and {@code NONE}, one line for each. */
    static List<String> differences(Map<DiffConfig, DiffRunner.Result> results) {
        var differences = new ArrayList<String>();
        results.forEach((config, result) -> {
            if (config.level() != OptimizationLevel.COMPACT) return;
            compare(results, config, OptimizationLevel.SAFE, true, differences);
            compare(results, config, OptimizationLevel.NONE, false, differences);
        });
        return differences;
    }

    private static void compare(Map<DiffConfig, DiffRunner.Result> results, DiffConfig compact, OptimizationLevel level,
                                boolean text, List<String> differences) {
        // Compare exact failure text only for matching O9 settings (ADR-043).
        var reference = results.get(new DiffConfig(level, compact.vm(),
                level == OptimizationLevel.SAFE && compact.listToArrayPromotion()));
        if (reference == null) return;
        var expected = reference.uplc();
        var actual = results.get(compact).uplc();
        if (!same(expected, actual, text)) {
            differences.add(compact + " differs from " + level + ": " + actual + " instead of " + expected);
        }
    }

    private static boolean same(Observation expected, Observation actual, boolean text) {
        if (expected instanceof Observation.Inconclusive || actual instanceof Observation.Inconclusive) return true;
        if (!text && expected instanceof Observation.Failure(_, var expectedTraces)
                && actual instanceof Observation.Failure(_, var actualTraces)) return expectedTraces.equals(actualTraces);
        return expected.equals(actual);
    }
}

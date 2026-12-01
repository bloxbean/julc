package org.julclang.difftest;

import org.julclang.compiler.OptimizationLevel;
import org.julclang.core.PlutusData;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ADR-079 V4: the compact level is compared with the levels it is made from, whatever the JVM says. */
class LevelAlignmentTest {

    private static final Observation ONE = value(1, "a");
    private static final Observation FAILED = new Observation.Failure("text", List.of("a"));

    private static Observation value(long value, String... traces) {
        return new Observation.Value(new PlutusData.IntData(BigInteger.valueOf(value)), List.of(traces));
    }

    private static List<String> differences(Observation none, Observation safe, Observation compact) {
        var results = new LinkedHashMap<DiffConfig, DiffRunner.Result>();
        Map.of(OptimizationLevel.NONE, none, OptimizationLevel.PV11_SAFE, safe, OptimizationLevel.PV11_COMPACT, compact)
                .forEach((level, observation) -> results.put(new DiffConfig(level, "Java"),
                        new DiffRunner.Result(ONE, observation, Verdict.compare(ONE, observation))));
        return LevelAlignment.differences(results);
    }

    @Test
    void levelsThatDoTheSameDoNotDiffer() {
        for (var observation : List.of(ONE, FAILED, new Observation.Rejected("JULC0001", "m"), new Observation.Crash("c"))) {
            assertEquals(List.of(), differences(observation, observation, observation));
        }
    }

    @Test
    void everyDifferenceIsSeen() {
        for (var other : List.of(value(2, "a"), value(1), value(1, "a", "a"), value(1, "b"), FAILED,
                new Observation.Rejected("JULC0001", "m"), new Observation.Crash("c"))) {
            assertEquals(2, differences(ONE, ONE, other).size(), other.toString());
            assertEquals(1, differences(other, ONE, ONE).size(), other.toString());
            assertEquals(1, differences(ONE, other, ONE).size(), other.toString());
        }
        for (var other : List.of(ONE, new Observation.Failure("text", List.of()), new Observation.Failure("text", List.of("a", "b")))) {
            assertEquals(2, differences(FAILED, FAILED, other).size(), other.toString());
        }
    }

    /** A failure's text is PV11_SAFE's (I4); from NONE the optimizer may change it, and nothing else. */
    @Test
    void aFailuresTextIsPv11Safes() {
        var text = new Observation.Failure("another text", List.of("a"));
        assertEquals(List.of(), differences(text, FAILED, FAILED));
        assertEquals(1, differences(FAILED, text, FAILED).size());
    }

    @Test
    void anExhaustedBudgetSaysNothing() {
        var inconclusive = new Observation.Inconclusive("budget exhausted");
        assertEquals(List.of(), differences(inconclusive, inconclusive, ONE));
        assertEquals(List.of(), differences(ONE, ONE, inconclusive));
        assertEquals(1, differences(inconclusive, value(2), ONE).size());
    }

    /**
     * The runner compares the levels itself, so every test of the harness does. The case diverges from the JVM at no level;
     * the results are changed at one, as a defect of it would.
     */
    @Test
    void theRunnerRejectsALevelThatDiffers() {
        var diffCase = new DiffCase("level", "class Case { public static long m(long a) { return a + 1; } }".replace("class",
                "public class"), "Case", "m", List.of(new PlutusData.IntData(BigInteger.ONE)));
        var same = new DiffRunner(DiffConfig.allLevels(), 10_000).run(diffCase);
        assertTrue(same.all(Verdict.Kind.AGREE), same::describe);
        // The last level of the matrix is the compact one: its result, and no other, is replaced.
        assertEquals(OptimizationLevel.PV11_COMPACT, DiffConfig.allLevels().getLast().level());
        var calls = new int[1];
        var executor = new UplcExecutor(term -> ++calls[0] == DiffConfig.allLevels().size()
                ? org.julclang.core.Term.const_(org.julclang.core.Constant.integer(7)) : term);
        var error = assertThrows(DiffRunner.LevelDifference.class,
                () -> new DiffRunner(DiffConfig.allLevels(), 10_000, executor).run(diffCase));
        assertTrue(error.getMessage().contains("PV11_COMPACT differs from") && error.getMessage().contains("PV11_SAFE"),
                error.getMessage());
    }
}

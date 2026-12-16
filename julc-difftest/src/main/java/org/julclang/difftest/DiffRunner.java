package org.julclang.difftest;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Runs a {@link DiffCase} once on the JVM and once per UPLC configuration, and compares each UPLC
 * observation with the JVM one (ADR-063 D2, D3).
 */
public final class DiffRunner {

    private final JvmExecutor jvm;
    private final UplcExecutor uplc;
    private final List<DiffConfig> configs;

    public DiffRunner(List<DiffConfig> configs, long jvmTimeoutMillis) {
        this(configs, jvmTimeoutMillis, new UplcExecutor());
    }

    /** A runner over the given UPLC executor: a test seam (ADR-066 D4). */
    DiffRunner(List<DiffConfig> configs, long jvmTimeoutMillis, UplcExecutor uplc) {
        this.configs = List.copyOf(configs);
        this.jvm = new JvmExecutor(jvmTimeoutMillis);
        this.uplc = uplc;
    }

    /** The pull-request matrix: every optimization level on the Java VM, with a 10-second JVM bound. */
    public static DiffRunner standard() {
        return new DiffRunner(DiffConfig.allLevels(), 10_000);
    }

    /** Compiles the JVM side of many cases at once; their classes must have distinct names. */
    public void precompile(List<DiffCase> cases) {
        jvm.precompile(cases);
    }

    /**
     * Runs the UPLC side of one configuration again with {@code factor} times the budget: the confirmation
     * rerun of a registry rule (ADR-063 D6, r6). The comparison of {@link #run} never uses it.
     */
    public UplcExecutor.Execution rerun(DiffCase diffCase, DiffConfig config, long factor) {
        return uplc.run(diffCase, config, UplcExecutor.budgetTimes(factor), jvm.resultRepresentation(diffCase));
    }

    /**
     * Validates the case's tag table, then runs it. Each UPLC result must have the representation of the entry
     * method's declared return type, which the JVM side reads from javac's class (ADR-066 D4).
     *
     * @throws LevelDifference if the script-size level does not do what the levels it is made from do, whatever the JVM
     *                         does ({@link LevelAlignment})
     */
    public Report run(DiffCase diffCase) {
        var representation = jvm.resultRepresentation(diffCase);
        Observation jvmObservation = jvm.run(diffCase);
        var results = new LinkedHashMap<DiffConfig, Result>();
        for (DiffConfig config : configs) {
            var execution = uplc.run(diffCase, config, UplcExecutor.BUDGET, representation);
            Observation observation = execution.observation();
            results.put(config, new Result(jvmObservation, observation, Verdict.compare(jvmObservation, observation),
                    execution.measurement()));
        }
        var report = new Report(diffCase, jvmObservation, results);
        var differences = LevelAlignment.differences(results);
        if (!differences.isEmpty()) throw new LevelDifference(String.join("\n", differences) + "\n" + report.describe());
        return report;
    }

    /** A level that does not do what another must: a defect of the compiler, not a verdict on the case. */
    public static final class LevelDifference extends AssertionError {
        LevelDifference(String message) {
            super(message);
        }
    }

    /**
     * One UPLC observation, the JVM observation it was compared with, the verdict, and what the script
     * cost (null when nothing was evaluated). The verdict never depends on the measurement.
     */
    public record Result(Observation jvm, Observation uplc, Verdict verdict, UplcExecutor.Measurement measurement) {

        public Result(Observation jvm, Observation uplc, Verdict verdict) {
            this(jvm, uplc, verdict, null);
        }
    }

    /** Both sides of one case under every configuration. */
    public record Report(DiffCase diffCase, Observation jvm, Map<DiffConfig, Result> results) {

        public Report {
            results = Collections.unmodifiableMap(new LinkedHashMap<>(results));
        }

        /** True when every configuration's verdict has this kind. */
        public boolean all(Verdict.Kind kind) {
            return results.values().stream().allMatch(r -> r.verdict().kind() == kind);
        }

        public String describe() {
            var text = new StringBuilder(diffCase.name()).append("\n  JVM: ").append(jvm);
            results.forEach((config, result) -> text.append("\n  ").append(config).append(": ")
                    .append(result.verdict().kind()).append(" ").append(result.uplc())
                    .append(result.measurement() == null ? "" : " (" + result.measurement() + ")"));
            return text.toString();
        }
    }
}

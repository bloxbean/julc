package org.julclang.compiler;

import java.util.List;

/**
 * The levels that frozen tables have rows for. A test that looks such rows up iterates these, not
 * {@code OptimizationLevel.values()}: a level that is added later has none, and no row is added for it (ADR-079 V9).
 */
public final class HistoricalLevels {

    public static final List<OptimizationLevel> LEVELS = List.of(OptimizationLevel.NONE, OptimizationLevel.BASELINE,
            OptimizationLevel.SAFE, OptimizationLevel.COSTED);

    /** Keys of the byte snapshots captured before ADR-083. */
    public static String key(OptimizationLevel level) {
        return switch (level) {
            case NONE, BASELINE -> level.name();
            case SAFE -> "PV11_SAFE";
            case COSTED -> "PV11_COSTED";
            case COMPACT -> throw new IllegalArgumentException("No compact column in the frozen snapshots");
        };
    }

    static OptimizationLevel level(String key) {
        return LEVELS.stream().filter(level -> key(level).equals(key)).findFirst().orElseThrow();
    }

    private HistoricalLevels() {
    }
}

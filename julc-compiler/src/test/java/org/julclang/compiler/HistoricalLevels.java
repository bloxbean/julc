package org.julclang.compiler;

import java.util.List;

/**
 * The levels that frozen tables have rows for. A test that looks such rows up iterates these, not
 * {@code OptimizationLevel.values()}: a level that is added later has none, and no row is added for it (ADR-079 V9).
 */
public final class HistoricalLevels {

    public static final List<OptimizationLevel> LEVELS = List.of(OptimizationLevel.NONE, OptimizationLevel.BASELINE,
            OptimizationLevel.PV11_SAFE, OptimizationLevel.PV11_COSTED);

    private HistoricalLevels() {
    }
}

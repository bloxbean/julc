package org.julclang.compiler;

import java.util.List;

/** Test matrix. Historical tables include SAFE with promotion in their old PV11_COSTED column. */
public enum TestOptimization {
    NONE(OptimizationLevel.NONE, false),
    BASELINE(OptimizationLevel.BASELINE, false),
    SAFE(OptimizationLevel.SAFE, false),
    SAFE_O9(OptimizationLevel.SAFE, true),
    COMPACT(OptimizationLevel.COMPACT, false),
    COMPACT_O9(OptimizationLevel.COMPACT, true);

    public static final List<TestOptimization> HISTORICAL = List.of(NONE, BASELINE, SAFE, SAFE_O9);

    public final OptimizationLevel base;
    public final boolean promotion;

    TestOptimization(OptimizationLevel level, boolean promotion) {
        this.base = level;
        this.promotion = promotion;
    }

    public CompilerOptions options() {
        return new CompilerOptions().setOptimizationLevel(base).setListToArrayPromotion(promotion);
    }

    public String key() {
        return switch (this) {
            case NONE, BASELINE -> name();
            case SAFE -> "PV11_SAFE";
            case SAFE_O9 -> "PV11_COSTED";
            case COMPACT, COMPACT_O9 -> throw new IllegalArgumentException("No compact column in frozen snapshots");
        };
    }
}

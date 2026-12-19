package org.julclang.difftest;

import org.julclang.compiler.CompilerOptions;
import org.julclang.compiler.OptimizationLevel;

import java.util.ArrayList;
import java.util.List;

/**
 * One UPLC execution configuration: the compiler's optimization level and the VM provider (ADR-063 D2). The JVM side has no
 * configuration.
 *
 * @param level the JuLC optimization level
 * @param listToArrayPromotion whether to compile with O9
 * @param vm    the {@code JulcVm} provider name, for example {@code "Java"}
 */
public record DiffConfig(OptimizationLevel level, String vm, boolean listToArrayPromotion) {

    public DiffConfig(OptimizationLevel level, String vm) {
        this(level, vm, false);
    }

    CompilerOptions options() {
        return new CompilerOptions().setOptimizationLevel(level).setListToArrayPromotion(listToArrayPromotion);
    }

    /** Every optimization level on the Java VM: the pull-request matrix (ADR-063 open question 4). */
    public static List<DiffConfig> allLevels() {
        var configs = new ArrayList<DiffConfig>();
        for (var level : OptimizationLevel.values()) {
            configs.add(new DiffConfig(level, "Java"));
            if (level.pv11SafeRulesEnabled()) configs.add(new DiffConfig(level, "Java", true));
        }
        return List.copyOf(configs);
    }

    @Override
    public String toString() {
        return vm + "/" + level + (listToArrayPromotion ? "+O9" : "");
    }
}

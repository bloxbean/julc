package org.julclang.compiler;

import org.julclang.vm.OptimizationCostProfiles;

/** Exact, fail-closed resolution of public optimizer configuration. */
public final class OptimizationConfiguration {

    private OptimizationConfiguration() {
    }

    /** Apply the level selection and optional cost profile to compiler options. */
    public static CompilerOptions apply(
            CompilerOptions options,
            String selection,
            String costProfileId) {
        var level = OptimizationLevel.forSelection(selection);
        options.setOptimizationLevel(level);
        options.validateListToArrayPromotion();
        if (costProfileId != null && !costProfileId.isBlank()) {
            try {
                options.setOptimizationCostProfile(OptimizationCostProfiles.forId(costProfileId));
            } catch (IllegalArgumentException e) {
                throw CompilerTargetDiagnostics.unsupportedOptimizationCostProfile(
                        costProfileId, OptimizationCostProfiles.supportedProfileIds());
            }
        }
        return options;
    }
}

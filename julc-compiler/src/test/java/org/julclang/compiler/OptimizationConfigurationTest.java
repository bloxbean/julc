package org.julclang.compiler;

import org.julclang.core.Constant;
import org.julclang.core.Term;
import org.julclang.core.flat.UplcFlatDecoder;
import org.julclang.core.flat.UplcFlatEncoder;
import org.julclang.compiler.uplc.UplcOptimizer;
import org.julclang.stdlib.StdlibRegistry;
import org.julclang.vm.LedgerEvaluationTarget;
import org.julclang.vm.OptimizationCostProfile;
import org.julclang.vm.OptimizationCostProfiles;
import org.julclang.vm.PlutusLanguage;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

class OptimizationConfigurationTest {

    private static final String SOURCE = """
            import org.julclang.stdlib.Builtins;
            class OptimizationSample {
                static boolean validate(long value) {
                    return value + 0 == value;
                }
            }
            """;

    @Test
    void defaultAndExplicitCompactRemainByteIdentical() {
        var defaultResult = new JulcCompiler(StdlibRegistry.defaultRegistry())
                .compileMethod(SOURCE, "validate");
        var explicitResult = compile(OptimizationLevel.COMPACT, null);

        assertArrayEquals(UplcFlatEncoder.encodeProgram(defaultResult.program()),
                UplcFlatEncoder.encodeProgram(explicitResult.program()));
        assertEquals(explicitResult.compactReport(), defaultResult.compactReport());
        assertFalse(defaultResult.optimizationReport().listToArrayPromotion());
        assertEquals(OptimizationLevel.COMPACT,
                defaultResult.optimizationReport().level());
        assertEquals(defaultResult.optimizationReport(),
                explicitResult.optimizationReport());
    }

    @Test
    void selectorsAndPinsPreserveBytesAndProvenanceWithoutEnablingExperiments() {
        assertEquals("compact", OptimizationLevel.DEFAULT_SELECTOR);
        assertEquals(OptimizationLevel.DEFAULT, OptimizationLevel.forSelection(OptimizationLevel.DEFAULT_SELECTOR));
        var pins = Map.of("none", "none", "baseline", "baseline", "safe", "pv11-safe",
                "compact", "pv11-compact-preview2");
        assertEquals(OptimizationLevel.values().length, pins.size());
        pins.forEach((selector, id) -> {
            var level = OptimizationLevel.forProfileId(id);
            assertEquals(selector, level.selector());
            var reference = compile(level, null);
            for (String input : List.of(selector, id)) {
                var options = OptimizationConfiguration.apply(new CompilerOptions(), input, null);
                assertTrue(options.getCompactExperiments().isEmpty(), input);
                var result = new JulcCompiler(StdlibRegistry.defaultRegistry(), options).compileMethod(SOURCE, "validate");
                assertEquals(reference.target(), result.target(), input);
                assertEquals(id, result.optimizationReport().level().profileId(), input);
                assertEquals(reference.optimizationReport(), result.optimizationReport(), input);
                assertEquals(reference.compactReport(), result.compactReport(), input);
                assertArrayEquals(UplcFlatEncoder.encodeProgram(reference.program()),
                        UplcFlatEncoder.encodeProgram(result.program()), input);
            }
        });
    }

    @Test
    void unknownSelectorsAndUnreleasedPinsFailClosed() {
        for (String input : List.of("", " ", "SAFE", "PV11_COMPACT", "Compact", " compact", "safe ",
                "latest", "costed", "pv11-costed", "pv11-compact", "pv11-compact-preview1", "pv11-compact-preview3", "pv12-safe")) {
            var options = new CompilerOptions().setOptimizationLevel(OptimizationLevel.NONE);
            var error = assertThrows(CompilerException.class,
                    () -> OptimizationConfiguration.apply(options, input, null), input);
            assertEquals("JULC0039", error.diagnostics().getFirst().code(), input);
            assertEquals(OptimizationLevel.NONE, options.getOptimizationLevel(), input);
        }
        assertThrows(CompilerException.class, () -> OptimizationLevel.forProfileId("compact"));
    }

    @Test
    void promotionIsExplicitAndIndependentOfLevelAndCostModel() {
        var fixture = O9ListIndexFixtures.FIXTURES.getFirst();
        for (var level : List.of(OptimizationLevel.NONE, OptimizationLevel.BASELINE)) {
            assertThrows(CompilerException.class, () -> CompilationContext.resolve(
                    new CompilerOptions().setListToArrayPromotion(true).setOptimizationLevel(level)));
            assertThrows(CompilerException.class, () -> OptimizationConfiguration.apply(
                    new CompilerOptions().setListToArrayPromotion(true), level.selector(), null));
        }
        for (var level : List.of(OptimizationLevel.SAFE, OptimizationLevel.COMPACT)) {
            var options = new CompilerOptions().setOptimizationLevel(level);
            assertFalse(options.isListToArrayPromotion());
            var plain = new JulcCompiler(StdlibRegistry.defaultRegistry(), options)
                    .compileMethod(fixture.source(), fixture.method());
            assertFalse(plain.optimizationReport().listToArrayPromotion());
            options.setListToArrayPromotion(true);
            var snapshot = CompilationContext.resolve(options);
            var promoted = new JulcCompiler(StdlibRegistry.defaultRegistry(), options)
                    .compileMethod(fixture.source(), fixture.method());
            assertTrue(promoted.optimizationReport().listToArrayPromotion());
            assertEquals(level, promoted.optimizationReport().level());
            assertTrue(promoted.optimizationReport().appliedRules().contains("pv11.o9.list-to-array"));
            assertTrue(promoted.scriptSizeBytes() < plain.scriptSizeBytes());
            options.disableOptimizationRule("pv11.o9.list-to-array");
            var disabled = new JulcCompiler(StdlibRegistry.defaultRegistry(), options)
                    .compileMethod(fixture.source(), fixture.method());
            assertTrue(disabled.optimizationReport().listToArrayPromotion());
            assertFalse(disabled.optimizationReport().appliedRules().contains("pv11.o9.list-to-array"));
            assertArrayEquals(UplcFlatEncoder.encodeProgram(plain.program()), UplcFlatEncoder.encodeProgram(disabled.program()));
            options.setListToArrayPromotion(false);
            assertTrue(snapshot.candidate().listToArrayPromotion());
            assertFalse(CompilationContext.resolve(options).listToArrayPromotion());
        }
    }

    @Test
    void baselineRemainsAnExplicitCompatibilityLevel() {
        var result = compile(OptimizationLevel.BASELINE, null);

        assertEquals(OptimizationLevel.BASELINE, result.optimizationReport().level());
        assertEquals(List.of(), result.optimizationReport().appliedRules());
    }

    @Test
    void pv11SafeNeedsNoCostProfileAndPreservesUnaffectedFixtureBytes() {
        var baseline = compile(OptimizationLevel.BASELINE, null);
        var safe = compile(OptimizationLevel.SAFE, null);

        assertArrayEquals(UplcFlatEncoder.encodeProgram(baseline.program()),
                UplcFlatEncoder.encodeProgram(safe.program()));
        assertEquals(OptimizationLevel.SAFE, safe.optimizationReport().level());
        assertEquals(baseline.optimizationReport().appliedRules(),
                safe.optimizationReport().appliedRules());
    }

    @Test
    void allLevelsCompileWithoutCostProfilesAndDoNotReportUnusedDependencies() {
        for (var level : OptimizationLevel.values()) {
            var absent = compile(level, null);
            var supplied = compile(level, OptimizationCostProfiles.PLUTUS_V3_PV11_COSTS_V1);
            assertArrayEquals(UplcFlatEncoder.encodeProgram(absent.program()),
                    UplcFlatEncoder.encodeProgram(supplied.program()));
            assertEquals(absent.optimizationReport(), supplied.optimizationReport());
            assertNull(supplied.optimizationReport().costProfileId());
            assertNull(supplied.optimizationReport().costParameterHash());
            assertFalse(supplied.optimizationReport().compilerVersion().isBlank());
            assertFalse(supplied.optimizationReport().compilerVersion().contains("@"));
        }
    }

    @Test
    void canonicalAndLegacyOptionsPreserveO9ArtifactsAndSourceMaps() {
        var fixture = O9ListIndexFixtures.FIXTURES.getFirst();
        for (boolean maps : List.of(false, true)) {
            var options = new CompilerOptions().setOptimizationLevel(OptimizationLevel.SAFE)
                    .setListToArrayPromotion(true).setSourceMapEnabled(maps);
            var absent = new JulcCompiler(StdlibRegistry.defaultRegistry(), options)
                    .compileMethod(fixture.source(), fixture.method());
            assertFalse(absent.hasErrors(), absent.diagnostics().toString());
            assertTrue(absent.optimizationReport().appliedRules().contains("pv11.o9.list-to-array"));
            for (var id : List.of("plutus-v3-pv11-costs-v1", "cardano-node-11.0.1-plutus-v3-pv11")) {
                var supplied = new JulcCompiler(StdlibRegistry.defaultRegistry(),
                        OptimizationConfiguration.apply(new CompilerOptions().setSourceMapEnabled(maps)
                                .setListToArrayPromotion(true), "safe", id)).compileMethod(fixture.source(), fixture.method());
                assertEquals(absent.program(), supplied.program());
                assertArrayEquals(UplcFlatEncoder.encodeProgram(absent.program()),
                        UplcFlatEncoder.encodeProgram(supplied.program()));
                assertEquals(absent.optimizationReport(), supplied.optimizationReport());
                if (maps) assertEquals(absent.sourceMap().toIndexed(absent.program().term()),
                        supplied.sourceMap().toIndexed(supplied.program().term()));
            }
        }
    }

    @Test
    void mismatchedProfileFailsBeforeCompilation() {
        var pinned = OptimizationCostProfiles.PLUTUS_V3_PV11_COSTS_V1;
        var mismatched = new OptimizationCostProfile(
                "synthetic-v2-pv11",
                LedgerEvaluationTarget.pv11(PlutusLanguage.PLUTUS_V2),
                "test-only",
                pinned.parameterHash(),
                pinned.costModelParameters());

        var error = assertThrows(CompilerException.class,
                () -> compile(OptimizationLevel.SAFE, mismatched));
        assertEquals("JULC0038", error.diagnostics().getFirst().code());
    }

    @Test
    void noneDisablesExistingUplcPassesButNotTargetValidation() {
        var context = CompilationContext.resolve(new CompilerOptions()
                .setOptimizationLevel(OptimizationLevel.NONE));
        var input = Term.force(Term.delay(Term.const_(Constant.integer(1))));
        var result = new UplcOptimizer(context).optimizeWithReport(input);

        assertEquals(input, result.term());
        assertEquals(List.of(), result.appliedPasses());
        assertFalse(context.optimizationLevel().baselineOptimizerEnabled());
    }

    @Test
    void publicIdentifiersAreExactAndFailClosed() {
        assertEquals(OptimizationLevel.DEFAULT,
                OptimizationLevel.forProfileId(OptimizationLevel.DEFAULT_PROFILE_ID));
        assertEquals(OptimizationLevel.SAFE,
                OptimizationLevel.forProfileId("pv11-safe"));

        var levelError = assertThrows(CompilerException.class,
                () -> OptimizationLevel.forProfileId("PV11_SAFE"));
        assertEquals("JULC0039", levelError.diagnostics().getFirst().code());

        var profileError = assertThrows(CompilerException.class,
                () -> OptimizationConfiguration.apply(
                        new CompilerOptions().setListToArrayPromotion(true), "safe", "latest"));
        assertEquals("JULC0040", profileError.diagnostics().getFirst().code());
    }

    /**
     * ADR-044: each PIR-to-PIR rule can be switched off on its own so that it can be reviewed
     * and measured in isolation. The identifier must be one of the switchable rule ids exactly;
     * anything else fails closed before compilation instead of leaving the rule enabled.
     */
    @Test
    void individualPirRulesCanBeDisabledAndUnknownRuleIdsFailClosed() {
        assertEquals(List.of("pv11.o8.value-sharing", "pv11.o15.projection-sharing", "pv11.o9.list-to-array",
                        "pv11.o14.value-literal-fold", "pv11.o10.array-literal-fold"),
                CompilationContext.switchableOptimizationRules());

        var unknown = assertThrows(CompilerException.class, () -> new JulcCompiler(StdlibRegistry.defaultRegistry(),
                new CompilerOptions().disableOptimizationRule("pv11.o2.case-bool")).compileMethod(SOURCE, "validate"));
        assertEquals("JULC0043", unknown.diagnostics().getFirst().code());
        assertThrows(IllegalArgumentException.class, () -> new CompilerOptions().disableOptimizationRule(" "));

        var sharing = O8ValueSharingFixtures.FIXTURES.getFirst();
        assertEquals("REPEATED", sharing.name());
        var shared = new JulcCompiler(StdlibRegistry.defaultRegistry(), new CompilerOptions()
                .setOptimizationLevel(OptimizationLevel.SAFE)).compileMethod(sharing.source(), sharing.method());
        var unshared = new JulcCompiler(StdlibRegistry.defaultRegistry(), new CompilerOptions()
                .setOptimizationLevel(OptimizationLevel.SAFE).disableOptimizationRule("pv11.o8.value-sharing"))
                .compileMethod(sharing.source(), sharing.method());
        assertEquals(List.of("pv11.o8.value-sharing"), shared.optimizationReport().appliedRules().stream()
                .filter(rule -> rule.startsWith("pv11.o8")).toList());
        assertFalse(unshared.optimizationReport().appliedRules().contains("pv11.o8.value-sharing"));
        // With O8 off, the safe profile reproduces the pre-O8 bytes captured at ADR-042's base commit, up to the order of
        // the library bindings, which ADR-075 made canonical.
        var preO8 = golden("/optimization/o8-pre-change-bytes.txt", "0-PV11_SAFE-false");
        LibraryOrderEquivalence.assertSameUpToLibraryOrder(UplcFlatDecoder.decodeProgram(preO8), unshared.program(), "O8 off");
        assertFalse(Arrays.equals(preO8, UplcFlatEncoder.encodeProgram(shared.program())));
        // Disabling a rule the level would not run anyway changes nothing.
        assertArrayEquals(UplcFlatEncoder.encodeProgram(compile(OptimizationLevel.BASELINE, null).program()),
                UplcFlatEncoder.encodeProgram(new JulcCompiler(StdlibRegistry.defaultRegistry(), new CompilerOptions()
                        .setOptimizationLevel(OptimizationLevel.BASELINE).disableOptimizationRule("pv11.o9.list-to-array"))
                        .compileMethod(SOURCE, "validate").program()));
    }

    private static byte[] golden(String resource, String id) {
        try (var input = OptimizationConfigurationTest.class.getResourceAsStream(resource)) {
            assertNotNull(input, resource);
            String hex = new String(input.readAllBytes(), StandardCharsets.UTF_8).lines()
                    .filter(line -> line.startsWith(id + " ")).findFirst().orElseThrow().substring(id.length() + 1);
            return HexFormat.of().parseHex(hex);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static CompileResult compile(
            OptimizationLevel level,
            OptimizationCostProfile profile) {
        var options = new CompilerOptions().setOptimizationLevel(level);
        if (profile != null) {
            options.setOptimizationCostProfile(profile);
        }
        return new JulcCompiler(StdlibRegistry.defaultRegistry(), options)
                .compileMethod(SOURCE, "validate");
    }
}

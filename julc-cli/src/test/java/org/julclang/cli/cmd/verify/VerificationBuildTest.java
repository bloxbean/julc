package org.julclang.cli.cmd.verify;

import org.julclang.cli.cmd.blueprint.ArtifactCommand;
import org.julclang.cli.project.ProjectLayout;
import org.julclang.compiler.CompilerException;
import org.julclang.compiler.OptimizationLevel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VerificationBuildTest {
    @TempDir
    Path tempDir;

    @Test
    void omittedLevelIsTheCompilerDefault() {
        assertEquals(OptimizationLevel.DEFAULT,
                VerificationBuild.forSelection(null).level());
        assertEquals(OptimizationLevel.DEFAULT,
                VerificationBuild.forSelection(null).compilerOptions().getOptimizationLevel());
    }

    @Test
    void explicitLevelReachesTheObservationalCompile() {
        var build = VerificationBuild.forSelection("baseline");
        assertEquals(OptimizationLevel.BASELINE, build.level());
        assertEquals(OptimizationLevel.BASELINE,
                build.compilerOptions().getOptimizationLevel());
    }

    @Test
    void selectorsAndCurrentPinsResolveToTheSameProfile() {
        for (var level : OptimizationLevel.values()) {
            assertEquals(level, VerificationBuild.forSelection(level.selector()).level());
            assertEquals(level, VerificationBuild.forSelection(level.profileId()).compilerOptions()
                    .getOptimizationLevel());
        }
    }

    @Test
    void retiredAndUnknownSelectionsFailClosed() {
        for (String invalid : new String[]{"fast", "costed", "pv11-costed", "pv11-compact-preview1", "SAFE", ""}) {
            assertThrows(CompilerException.class, () -> VerificationBuild.forSelection(invalid), invalid);
        }
    }

    @Test
    void onlyPv11LevelsWarnAboutBlasterPreprocessing() {
        assertTrue(warning("pv11-safe").contains("--optimization baseline"));
        assertTrue(warning("compact").contains("--optimization baseline"));
        assertEquals("", warning("baseline"));
        assertEquals("", warning("none"));
    }

    @Test
    void buildAndObservationalCompileAgreeAtEachLevel() throws Exception {
        Path project = conditionalProject();

        var defaults = DslContractLoader.load(project, "Gate");
        assertEquals(OptimizationLevel.COMPACT.profileId(), defaults.optimizationProfile());
        String implicit = compiledCode(project);
        for (var level : OptimizationLevel.values()) {
            var loaded = DslContractLoader.load(project, "Gate", null, null,
                    VerificationBuild.forSelection(level.selector()));
            assertEquals(level.profileId(), loaded.optimizationProfile());
            assertEquals(compiledCode(project), loaded.resolved().artifact().compiledCode());
            if (level == OptimizationLevel.COMPACT) assertEquals(implicit, compiledCode(project));
        }
    }

    @Test
    void expectedDeploymentIsReadBeforeRebuildingWithAnotherProfile() throws Exception {
        Path project = conditionalProject();
        var baseline = VerificationBuild.forSelection("baseline");
        DslContractLoader.load(project, "Gate", null, null, baseline);
        Path expected = ProjectLayout.plutusDir(project).resolve("Gate.compiledCode.hex");
        String original = compiledCode(project);
        assertEquals(original, Files.readString(expected).strip());
        DslContractLoader.load(project, "Gate", null, expected, baseline);
        var mismatch = assertThrows(IllegalArgumentException.class, () ->
                DslContractLoader.load(project, "Gate", null, expected, VerificationBuild.forSelection("safe")));
        assertTrue(mismatch.getMessage().contains("Expected CBOR differs"));
        assertNotEquals(original, compiledCode(project));
    }

    private Path conditionalProject() throws Exception {
        Path project = tempDir.resolve("gate");
        Files.createDirectories(project.resolve("src"));
        Files.writeString(project.resolve("julc.toml"), """
                [project]
                name = "gate"
                version = "0.1.0"
                compiler = "local"
                """);
        Files.writeString(project.resolve("src/Gate.java"), """
                import java.math.BigInteger;
                import org.julclang.ledger.ScriptContext;
                import org.julclang.stdlib.annotation.*;
                import org.julclang.stdlib.lib.ContextsLib;
                @SpendingValidator class Gate {
                    record Datum(byte[] owner, BigInteger limit) {}
                    record Redeemer(BigInteger amount) {}
                    @Entrypoint static boolean validate(Datum datum, Redeemer redeemer,
                            ScriptContext ctx) {
                        if (redeemer.amount().compareTo(datum.limit()) > 0) {
                            return false;
                        }
                        return ContextsLib.signedBy(ctx.txInfo(), datum.owner());
                    }
                }
                """);
        return project;
    }

    private static String compiledCode(Path project) throws Exception {
        return ArtifactCommand.inspectForPurpose(
                ProjectLayout.plutusDir(project).resolve("plutus.json"), "Gate", "spend")
                .artifact().compiledCode();
    }

    private static String warning(String profileId) {
        var bytes = new ByteArrayOutputStream();
        VerificationBuild.forSelection(profileId)
                .warnIfSlowForBlaster(new PrintStream(bytes, true, StandardCharsets.UTF_8));
        return bytes.toString(StandardCharsets.UTF_8);
    }
}

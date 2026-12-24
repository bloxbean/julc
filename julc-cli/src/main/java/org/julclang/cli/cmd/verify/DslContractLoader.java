package org.julclang.cli.cmd.verify;

import org.julclang.clientlib.JulcScriptAdapter;
import org.julclang.compiler.CompilerException;
import org.julclang.compiler.JulcCompiler;
import org.julclang.compiler.schema.ContractSchema;
import org.julclang.stdlib.StdlibRegistry;
import org.julclang.cli.cmd.blueprint.ArtifactCommand;
import org.julclang.cli.project.ProjectLayout;
import org.julclang.cli.project.ProjectScanner;
import org.julclang.cli.project.ProjectSourceResolver;

import java.nio.file.Files;
import java.nio.file.Path;

/** Shared observational compile for stable typed DSL commands. */
final class DslContractLoader {
    private DslContractLoader() { }

    static Loaded load(Path projectDirectory, String validatorTitle) throws Exception {
        return load(projectDirectory, validatorTitle, null);
    }

    static Loaded load(
            Path projectDirectory,
            String validatorTitle,
            VerificationPurpose requestedPurpose) throws Exception {
        return load(projectDirectory, validatorTitle, requestedPurpose, null);
    }

    static Loaded load(Path projectDirectory, String validatorTitle,
                       VerificationPurpose requestedPurpose, Path expectedCbor) throws Exception {
        return load(projectDirectory, validatorTitle, requestedPurpose, expectedCbor,
                VerificationBuild.forSelection(null));
    }

    static Loaded load(Path projectDirectory, String validatorTitle,
                       VerificationPurpose requestedPurpose, Path expectedCbor,
                       VerificationBuild build) throws Exception {
        // The build may replace build/plutus/*.compiledCode.hex, including an alias
        // of the supplied path. Freeze the caller's candidate before any writes.
        String expectedHex = expectedCbor == null ? null : Files.readString(expectedCbor).strip();
        Path project = projectDirectory.toAbsolutePath().normalize();
        if (!Files.isRegularFile(ProjectLayout.tomlFile(project))) {
            throw new IllegalArgumentException("Not a JuLC project: " + project);
        }
        if (build.runOrdinaryBuild(project) != 0) {
            throw new IllegalStateException("Ordinary JuLC build failed; DSL preparation stopped");
        }
        var scan = ProjectScanner.scan(ProjectLayout.srcDir(project));
        String source = scan.validators().get(validatorTitle);
        if (source == null) {
            throw new IllegalArgumentException("Unknown validator '" + validatorTitle
                    + "'; available: " + scan.validators().keySet());
        }
        var pool = ProjectSourceResolver.buildPool(scan.libraries());
        var libraries = ProjectSourceResolver.resolve(source, pool);
        var options = ProjectSourceResolver.options(build.compilerOptions(), pool);
        var compiled = new JulcCompiler(StdlibRegistry.defaultRegistry(), options)
                .compileContract(source, libraries);
        if (compiled.compileResult().hasErrors()) {
            throw new CompilerException(compiled.compileResult().diagnostics());
        }
        Path blueprint = ProjectLayout.plutusDir(project).resolve("plutus.json");
        ContractSchema fullSchema = compiled.contractSchema();
        VerificationPurpose selectedPurpose;
        if (fullSchema.interfaces().size() == 1) {
            selectedPurpose = purpose(fullSchema.purpose());
            if (requestedPurpose != null && requestedPurpose != selectedPurpose) {
                throw new IllegalArgumentException("Validator '" + validatorTitle
                        + "' has purpose " + selectedPurpose.userName() + ", not "
                        + requestedPurpose.userName());
            }
        } else {
            if (requestedPurpose == null) {
                throw new IllegalArgumentException("Validator '" + validatorTitle
                        + "' has multiple interfaces "
                        + fullSchema.interfaces().stream().map(value -> value.purpose().name())
                        .toList() + "; select one with --purpose");
            }
            selectedPurpose = requestedPurpose;
        }
        ContractSchema selectedSchema = fullSchema.select(selectedPurpose.compilerPurpose());
        String blueprintHash = VerificationFiles.sha256(blueprint);
        var resolved = ArtifactCommand.inspectForPurpose(
                blueprint, validatorTitle, selectedPurpose.cip57Name());
        var artifact = resolved.artifact();
        String compiledCode = JulcScriptAdapter
                .fromProgram(compiled.compileResult().program()).getCborHex();
        if (!artifact.compiledCode().equalsIgnoreCase(compiledCode)
                || !artifact.cardanoScriptHash().equalsIgnoreCase(
                        JulcScriptAdapter.scriptHash(compiled.compileResult().program()))) {
            throw new IllegalStateException(
                    "Observational DSL compile does not match exact blueprint artifact");
        }
        if (expectedHex != null) {
            if (!selectedSchema.parameters().isEmpty()) {
                throw new IllegalArgumentException("Cannot bind an unapplied parameterized validator to a deployment");
            }
            if (!compiledCode.equalsIgnoreCase(expectedHex)) {
                throw new IllegalArgumentException("Expected CBOR differs from selected validator "
                        + resolved.blueprintEntryTitle());
            }
        }
        return new Loaded(project, blueprint, artifact.artifactId(), source,
                selectedSchema, selectedPurpose, resolved.blueprintEntryTitle(), resolved,
                blueprintHash, options.getTarget().profileId(), options.getOptimizationLevel().profileId(),
                options.getOptimizationCostProfile() == null ? null
                        : options.getOptimizationCostProfile().profileId());
    }

    private static VerificationPurpose purpose(ContractSchema.Purpose purpose) {
        return switch (purpose) {
            case SPEND -> VerificationPurpose.SPENDING;
            case MINT -> VerificationPurpose.MINTING;
            case WITHDRAW -> VerificationPurpose.REWARDING;
            case CERTIFY -> VerificationPurpose.CERTIFYING;
            default -> throw new IllegalArgumentException(
                    "Typed DSL does not support " + purpose + " interfaces");
        };
    }

    record Loaded(
            Path project,
            Path blueprint,
            String artifactId,
            String source,
            ContractSchema schema,
            VerificationPurpose purpose,
            String blueprintEntryTitle,
            ArtifactCommand.ResolvedArtifact resolved,
            String blueprintSha256,
            String compilerTarget,
            String optimizationProfile,
            String costProfile) { }
}

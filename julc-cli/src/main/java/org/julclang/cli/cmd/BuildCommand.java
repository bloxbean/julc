package org.julclang.cli.cmd;

import org.julclang.clientlib.JulcScriptAdapter;
import org.julclang.compiler.CompileResult;
import org.julclang.compiler.CompilerException;
import org.julclang.compiler.CompilerOptions;
import org.julclang.compiler.CompilerTargetRegistry;
import org.julclang.compiler.JulcCompiler;
import org.julclang.compiler.OptimizationConfiguration;
import org.julclang.compiler.OptimizationLevel;
import org.julclang.core.text.UplcNames;
import org.julclang.core.text.UplcPrinter;
import org.julclang.stdlib.StdlibRegistry;
import org.julclang.blueprint.BlueprintConfig;
import org.julclang.blueprint.BlueprintFileWriter;
import org.julclang.blueprint.BlueprintGenerator;
import org.julclang.cli.output.AnsiColors;
import org.julclang.cli.output.DiagnosticFormatter;
import org.julclang.cli.project.*;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;

@Command(name = "build", description = "Compile validators to UPLC")
public class BuildCommand implements Callable<Integer> {

    private record CompiledOutput(String name, CompileResult result) {}

    @Parameters(index = "0", defaultValue = ".", description = "Project directory")
    private Path projectDir;

    @Option(names = {"-v", "--verbose"}, description = "Verbose output")
    private boolean verbose;

    @Option(names = {"--no-blueprint", "--skip-blueprint"},
            description = "Compile raw artifacts without generating build/plutus/plutus.json")
    private boolean noBlueprint;

    @Option(names = "--target",
            defaultValue = "plutus-v3-pv11-uplc-1.1.0",
            description = "Exact compiler target profile ID (default: ${DEFAULT-VALUE})")
    private String targetProfile;

    @Option(names = "--optimization",
            defaultValue = OptimizationLevel.DEFAULT_SELECTOR,
            description = "Optimization level: safe, compact, baseline or none (default: ${DEFAULT-VALUE})")
    private String optimizationSelection;

    @Option(names = "--list-to-array-promotion",
            description = "Promote repeatedly indexed lists to arrays on safe or compact (off by default)")
    private boolean listToArrayPromotion;

    @Option(names = "--cost-profile",
            description = "Optional compatibility profile ID (e.g. plutus-v3-pv11-costs-v1); unused by compilation")
    private String costProfile;

    /** ADR-068 M6 removed the option: naming another frontend fails with what to do, and javac is what JuLC does anyway. */
    @Option(names = "--frontend", hidden = true)
    private String frontend;

    @Override
    public Integer call() {
        try {
            Path root = projectDir.toAbsolutePath();
            Path tomlFile = ProjectLayout.tomlFile(root);
            if (!Files.exists(tomlFile)) {
                System.err.println(AnsiColors.red("Not a julc project (no julc.toml found)"));
                return 1;
            }

            CompilerOptions.requireJavacFrontend(frontend);
            var config = TomlParser.parse(tomlFile);
            var compilerTarget = CompilerTargetRegistry.targetForProfileId(targetProfile);
            var options = OptimizationConfiguration.apply(
                    new CompilerOptions().setTarget(compilerTarget).setVerbose(verbose)
                            .setListToArrayPromotion(listToArrayPromotion),
                    optimizationSelection,
                    costProfile);
            System.out.println("Building " + AnsiColors.bold(config.name())
                    + " for " + compilerTarget.profileId()
                    + " (optimization: " + options.getOptimizationLevel().profileId() + ") ...");

            // Scan sources (single walk)
            ProjectScanner.ScanResult scanResult;
            try {
                scanResult = ProjectScanner.scan(ProjectLayout.srcDir(root));
            } catch (ProjectScanner.UnreadableCandidateException e) {
                return reportUnreadable(e, options);
            }
            if (scanResult.ignoredFiles() > 0) {
                System.err.println(AnsiColors.yellow("JRL support was removed; " + scanResult.ignoredFiles()
                        + " .jrl file(s) in src/ are ignored. Write the contract in Java."));
            }
            Path plutusDir = ProjectLayout.plutusDir(root);
            Files.createDirectories(plutusDir);
            if (scanResult.validators().isEmpty()) {
                cleanupGeneratedArtifacts(plutusDir, Set.of());
                Files.deleteIfExists(plutusDir.resolve("plutus.json"));
                System.err.println(AnsiColors.yellow("No validators found in src/"));
                return 0;
            }

            // Build library pool
            var pool = ProjectSourceResolver.buildPool(scanResult.libraries());

            // Compile each validator
            var stdlib = StdlibRegistry.defaultRegistry();
            var compiledValidators = new ArrayList<BlueprintGenerator.CompiledValidator>();
            var compiledOutputs = new ArrayList<CompiledOutput>();
            int errorCount = 0;
            int compiledCount = 0;

            for (var entry : scanResult.validators().entrySet()) {
                String name = entry.getKey();
                String source = entry.getValue();

                System.out.print("  Compiling " + name + " ... ");

                try {
                    var resolvedLibs = ProjectSourceResolver.resolve(source, pool);
                    var compiler = new JulcCompiler(stdlib, ProjectSourceResolver.options(options, pool));
                    CompileResult result;
                    org.julclang.compiler.schema.ContractSchema contractSchema = null;
                    if (noBlueprint) {
                        result = compiler.compile(source, resolvedLibs);
                    } else {
                        var compiled = compiler.compileContract(source, resolvedLibs);
                        result = compiled.compileResult();
                        contractSchema = compiled.contractSchema();
                    }

                    if (result.hasErrors()) {
                        System.out.println(AnsiColors.red("FAILED"));
                        System.err.println(DiagnosticFormatter.formatAll(result.diagnostics()));
                        errorCount++;
                        continue;
                    }

                    // Print warnings
                    var warnings = result.diagnostics().stream()
                            .filter(d -> !d.isError()).toList();
                    if (!warnings.isEmpty()) {
                        System.err.print(DiagnosticFormatter.formatAll(warnings));
                    }

                    if (!noBlueprint) {
                        compiledValidators.add(new BlueprintGenerator.CompiledValidator(
                                name, result, contractSchema));
                    }
                    compiledOutputs.add(new CompiledOutput(name, result));
                    printCompiledStatus(result);
                    compiledCount++;
                } catch (CompilerException e) {
                    System.out.println(AnsiColors.red("FAILED"));
                    if (!e.diagnostics().isEmpty()) {
                        System.err.println(DiagnosticFormatter.formatAll(e.diagnostics()));
                    } else {
                        System.err.println("  " + e.getMessage());
                    }
                    errorCount++;
                }
            }

            String blueprintJson = null;
            if (!noBlueprint && errorCount == 0 && !compiledValidators.isEmpty()) {
                try {
                    var blueprintConfig = new BlueprintConfig(config.name(), config.version());
                    var blueprint = BlueprintGenerator.generate(blueprintConfig, compiledValidators);
                    blueprintJson = blueprint.toJson();
                } catch (IllegalArgumentException e) {
                    System.err.println(AnsiColors.red("Blueprint generation failed: " + e.getMessage()));
                    errorCount++;
                }
            }

            // Summary
            System.out.println();
            if (errorCount == 0) {
                Set<String> currentNames = new LinkedHashSet<>();
                for (var output : compiledOutputs) {
                    writeCompiledOutput(output.name(), output.result(), plutusDir);
                    currentNames.add(output.name());
                }
                cleanupGeneratedArtifacts(plutusDir, currentNames);
                if (noBlueprint) {
                    Files.deleteIfExists(plutusDir.resolve("plutus.json"));
                } else {
                    BlueprintFileWriter.writeAtomically(
                            plutusDir.resolve("plutus.json"), blueprintJson);
                }
                System.out.println(AnsiColors.green("Build successful: "
                        + compiledCount + " validator(s) compiled for "
                        + compilerTarget.profileId() + " with "
                        + options.getOptimizationLevel().profileId()
                        + " optimization to build/plutus/"));
                return 0;
            } else {
                System.out.println(AnsiColors.red("Build failed: " + errorCount + " error(s)"));
                return 1;
            }
        } catch (CompilerException e) {
            if (!e.diagnostics().isEmpty()) {
                System.err.println(DiagnosticFormatter.formatAll(e.diagnostics()));
            } else {
                System.err.println(AnsiColors.red("Build error: " + e.getMessage()));
            }
            return 1;
        } catch (IOException e) {
            System.err.println(AnsiColors.red("Build error: " + e.getMessage()));
            return 1;
        }
    }

    /**
     * A validator candidate JuLC could not read: javac's diagnostic (JULC0085) with its position, as a compilation gives
     * it, and exit 1. Should javac read the file after all, the reader's own problem is the error.
     */
    private int reportUnreadable(ProjectScanner.UnreadableCandidateException e, CompilerOptions options) {
        System.err.println(AnsiColors.red("Cannot read " + e.file()));
        var diagnostics = new JulcCompiler(StdlibRegistry.defaultRegistry(), options).subsetDiagnostics(e.source(), List.of());
        if (diagnostics.stream().anyMatch(d -> d.isError())) {
            System.err.println(DiagnosticFormatter.formatAll(diagnostics));
        } else {
            System.err.println("  " + e.getMessage());
        }
        System.out.println(AnsiColors.red("Build failed: 1 error(s)"));
        return 1;
    }

    private void writeCompiledOutput(String name, CompileResult result, Path plutusDir)
            throws IOException {
        // Printable, unique names: the compiler's own binders start with '#', which the text's grammar does not allow, so
        // without this the file would not parse back, at SAFE (ADR-076's shared values) as at the compact level.
        String uplcText = UplcPrinter.print(UplcNames.uniquify(result.program()));
        Files.writeString(plutusDir.resolve(name + ".uplc"), uplcText);
        String hash = JulcScriptAdapter.scriptHash(result.program());
        var script = JulcScriptAdapter.fromProgram(result.program());
        Files.writeString(plutusDir.resolve(name + ".compiledCode.hex"),
                script.getCborHex() + System.lineSeparator());
        Files.writeString(plutusDir.resolve(name + ".script-hash"),
                hash + System.lineSeparator());
    }

    private void printCompiledStatus(CompileResult result) {
        String hash = JulcScriptAdapter.scriptHash(result.program());
        String sizeStr = result.scriptSizeFormatted();
        System.out.println(AnsiColors.green("OK") + " "
                + AnsiColors.dim("[" + result.target().profileId() + ", "
                        + result.optimizationReport().level().profileId() + ", listToArrayPromotion: "
                        + result.optimizationReport().listToArrayPromotion() + ", compiler: "
                        + result.optimizationReport().compilerVersion() + ", "
                        + sizeStr + ", " + hash.substring(0, 8) + "...]"));
    }

    private void cleanupGeneratedArtifacts(Path plutusDir, Set<String> currentNames)
            throws IOException {
        if (!Files.isDirectory(plutusDir)) return;
        try (var files = Files.list(plutusDir)) {
            for (Path file : files.toList()) {
                String name = file.getFileName().toString();
                String base = generatedArtifactBase(name);
                if (base != null && !currentNames.contains(base)) {
                    Files.deleteIfExists(file);
                }
            }
        }
    }

    private String generatedArtifactBase(String name) {
        for (String suffix : new String[]{".compiledCode.hex", ".script-hash", ".uplc"}) {
            if (name.endsWith(suffix)) return name.substring(0, name.length() - suffix.length());
        }
        return null;
    }
}

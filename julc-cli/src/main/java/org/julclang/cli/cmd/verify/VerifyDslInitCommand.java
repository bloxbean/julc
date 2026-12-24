package org.julclang.cli.cmd.verify;

import org.julclang.compiler.OptimizationLevel;
import org.julclang.verification.dsl.ContractMetamodelGenerator;
import org.julclang.verification.dsl.VerificationDslApi;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Callable;

@Command(name = "dsl-init",
        description = "Generate a stable typed Java verification metamodel")
public final class VerifyDslInitCommand implements Callable<Integer> {
    @Parameters(index = "0", defaultValue = ".", description = "JuLC project directory")
    private Path projectDir;
    @Option(names = "--validator", required = true)
    private String validator;
    @Option(names = "--purpose",
            description = "Required for a multi-validator: ${COMPLETION-CANDIDATES}")
    private VerificationPurpose purpose;
    @Option(names = "--include-type", description = "Compiler record ID for strict inline decoding (repeatable)")
    private List<String> records = List.of();
    @Option(names = "--expected-cbor", description = "File containing the exact deployment script CBOR hex")
    private Path expectedCbor;
    @Option(names = "--package", required = true)
    private String packageName;
    @Option(names = "--class", required = true)
    private String className;
    @Option(names = "--out", required = true,
            description = "Generated .java file (refuses to overwrite)")
    private Path output;
    @Option(names = "--optimization", defaultValue = OptimizationLevel.DEFAULT_SELECTOR,
            description = VerificationBuild.OPTION_DESCRIPTION)
    private String optimizationSelection;

    @Override
    public Integer call() {
        try {
            Path target = output.toAbsolutePath().normalize();
            if (Files.exists(target)) {
                throw new IllegalArgumentException(
                        "Refusing to overwrite generated metamodel: " + target);
            }
            var loaded = DslContractLoader.load(projectDir, validator, purpose, expectedCbor,
                    VerificationBuild.forSelection(optimizationSelection));
            String source = ContractMetamodelGenerator.generate(
                    loaded.schema(), packageName, className, records);
            if (target.getParent() != null) Files.createDirectories(target.getParent());
            Files.writeString(target, source);
            System.out.println("Generated verification DSL metamodel (API v"
                    + VerificationDslApi.API_VERSION + ", schema "
                    + VerificationDslApi.STABLE_PROPERTY_SCHEMA_VERSION + "): " + target);
            System.out.println("Trusted-source boundary: compiling/running a DSL specification "
                    + "executes project Java in a bounded worker.");
            return 0;
        } catch (Exception e) {
            System.err.println("DSL metamodel generation failed: " + e.getMessage());
            return 1;
        }
    }
}

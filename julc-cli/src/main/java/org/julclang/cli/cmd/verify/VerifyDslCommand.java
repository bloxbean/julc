package org.julclang.cli.cmd.verify;

import org.julclang.compiler.OptimizationLevel;
import org.julclang.verification.ComposedDslProperty;
import org.julclang.verification.dsl.ComposedDslPromotion;
import org.julclang.verification.dsl.ir.DslPropertySet;
import org.julclang.verification.dsl.worker.DslWorkerRunner;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

import java.io.File;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.regex.Pattern;

@Command(name = "dsl", description = "Run a stable typed Java DSL property")
public final class VerifyDslCommand implements Callable<Integer> {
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
    @Option(names = "--spec-class", required = true)
    private String specificationClass;
    @Option(names = "--spec-classpath", required = true)
    private String specificationClasspath;
    @Option(names = "--source", defaultValue = "VerificationSpecification.java")
    private String sourcePath;
    @Option(names = "--backend", defaultValue = "AUTO")
    private VerificationBackendKind backend;
    @Option(names = "--out-dir")
    private Path outputDirectory;
    @Option(names = "--fuel", defaultValue = "1500")
    private int fuel;
    @Option(names = "--recursive-depth", defaultValue = "4")
    private int recursiveDepth;
    @Option(names = "--worker-timeout", defaultValue = "30")
    private int workerTimeoutSeconds;
    @Option(names = "--force")
    private boolean force;
    @Option(names = "--optimization", defaultValue = OptimizationLevel.DEFAULT_SELECTOR,
            description = VerificationBuild.OPTION_DESCRIPTION)
    private String optimizationSelection;

    @Override
    public Integer call() {
        try {
            if (workerTimeoutSeconds <= 0) {
                throw new IllegalArgumentException("Worker timeout must be positive");
            }
            var build = VerificationBuild.forSelection(optimizationSelection);
            build.warnIfSlowForBlaster(System.out);
            var loaded = DslContractLoader.load(projectDir, validator, purpose, expectedCbor, build);
            var progress = VerificationProgress.console(System.out);
            progress.heading("Preparing typed DSL verification for " + validator + " ...");
            Path worker = loaded.project().resolve("build/verification-dsl-worker")
                    .resolve(validator);
            String workerClasspath = workerClasspath(
                    specificationClasspath, System.getProperty("java.class.path"));
            DslPropertySet candidate;
            try (var task = progress.start("Executing trusted Java property builder")) {
                candidate = new DslWorkerRunner().run(
                        workerClasspath, specificationClass, loaded.schema(), worker,
                        Duration.ofSeconds(workerTimeoutSeconds), records);
                task.succeed();
            }
            ComposedDslProperty property;
            try (var task = progress.start("Validating reviewed typed property")) {
                property = ComposedDslPromotion.promote(
                        candidate, loaded.schema(), validator, sourcePath, records);
                task.succeed(property.template());
            }
            Path output = outputDirectory == null
                    ? loaded.project().resolve("verification").resolve(loaded.artifactId())
                    : outputDirectory.toAbsolutePath().normalize();
            try (var task = progress.start("Generating hash-bound verification workspace")) {
                VerificationProjectGenerator.generateComposedDsl(
                        loaded, property, records,
                        fuel, recursiveDepth, output, force);
                task.succeed(output.toString());
            }
            progress.heading("Running verification ...");
            var execution = new VerificationRunner().run(output, backend, progress);
            System.out.println();
            System.out.println(execution.result().outcome() + ": "
                    + execution.result().reason());
            System.out.println("Property: " + property.template());
            System.out.println("Certificate: "
                    + output.resolve(VerificationRunner.RESULT_FILE));
            if (!execution.diagnostic().isBlank()) System.err.println(execution.diagnostic());
            return VerificationOutcome.parse(execution.result().outcome()).exitCode();
        } catch (Exception e) {
            System.err.println("DSL verification failed: " + e.getMessage());
            return 1;
        }
    }

    static String normalizeClasspath(String classpath) {
        if (classpath == null || classpath.isBlank()) {
            throw new IllegalArgumentException("Classpath must not be empty");
        }
        String[] entries = classpath.split(Pattern.quote(File.pathSeparator), -1);
        for (int index = 0; index < entries.length; index++) {
            String entry = entries[index].isEmpty() ? "." : entries[index];
            entries[index] = Path.of(entry).toAbsolutePath().normalize().toString();
        }
        return String.join(File.pathSeparator, entries);
    }

    static String workerClasspath(String specificationClasspath, String hostClasspath) {
        String specification = normalizeClasspath(specificationClasspath);
        if (hostClasspath == null || hostClasspath.isBlank()) {
            return specification;
        }
        return specification + File.pathSeparator + normalizeClasspath(hostClasspath);
    }
}

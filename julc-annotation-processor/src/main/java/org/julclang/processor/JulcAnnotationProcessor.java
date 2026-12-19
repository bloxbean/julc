package org.julclang.processor;

import org.julclang.blueprint.BlueprintConfig;
import org.julclang.blueprint.BlueprintGenerator;
import org.julclang.clientlib.JulcScriptAdapter;
import org.julclang.clientlib.ScriptResourcePaths;
import org.julclang.clientlib.ValidatorOutput;
import org.julclang.compiler.CompilerException;
import org.julclang.compiler.CompilerOptions;
import org.julclang.compiler.CompilerTarget;
import org.julclang.compiler.CompilerTargetRegistry;
import org.julclang.compiler.JavaSourceIntrospector;
import org.julclang.compiler.LibrarySource;
import org.julclang.compiler.LibrarySourceResolver;
import org.julclang.compiler.JulcCompiler;
import org.julclang.compiler.ScriptPurposeMetadata;
import org.julclang.compiler.OptimizationConfiguration;
import org.julclang.compiler.frontend.javac.JavacNames;
import org.julclang.compiler.OptimizationLevel;
import org.julclang.core.source.SourceMapSerializer;
import org.julclang.stdlib.StdlibRegistry;
import org.julclang.vm.OptimizationCostProfile;
import com.sun.source.util.Trees;

import javax.annotation.processing.*;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.Element;
import javax.lang.model.element.NestingKind;
import javax.lang.model.element.TypeElement;
import javax.tools.Diagnostic;
import javax.tools.StandardLocation;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Annotation processor that compiles supported JuLC validator annotations to
 * UPLC scripts during javac.
 * <p>
 * The compiled script is written to {@code META-INF/plutus/<package path>/<ClassName>.plutus.json}, and to
 * {@code META-INF/plutus/<ClassName>.plutus.json} for older loaders, in the class output directory, making it
 * available on the classpath at runtime (see {@link ScriptResourcePaths}, issue #326).
 * <p>
 * Library discovery:
 * <ol>
 *   <li>Same-project: {@code @OnchainLibrary} classes discovered via {@code roundEnv}, and classes carrying an alias
 *       of it, JOUST's {@code @StateContract} (ADR-071 D3)</li>
 *   <li>Classpath: Sources bundled in {@code META-INF/plutus-sources/} in dependency JARs</li>
 *   <li>Usage-based: Only libraries imported by the validator are included in compilation</li>
 *   <li>Transitive: Recursively resolves library imports until no new libraries are found</li>
 * </ol>
 * <p>
 * Uses {@link Trees} to read the original source file and delegates to
 * {@link JulcCompiler} for the actual compilation.
 */
@SupportedAnnotationTypes({
        "org.julclang.stdlib.annotation.SpendingValidator",
        "org.julclang.stdlib.annotation.MintingValidator",
        "org.julclang.stdlib.annotation.WithdrawValidator",
        "org.julclang.stdlib.annotation.CertifyingValidator",
        "org.julclang.stdlib.annotation.VotingValidator",
        "org.julclang.stdlib.annotation.ProposingValidator",
        "org.julclang.stdlib.annotation.MultiValidator"
})
@SupportedOptions({"julc.projectName", "julc.projectVersion", "julc.sourceMap", "julc.blueprint", "julc.target", "julc.optimization", "julc.listToArrayPromotion", "julc.costProfile", "julc.frontend"})
public class JulcAnnotationProcessor extends AbstractProcessor {

    private Trees trees;
    private StdlibRegistry stdlib;
    private boolean sourceMapEnabled;
    private boolean blueprintEnabled;
    private boolean processingFailed;
    private CompilerTarget compilerTarget;
    private OptimizationLevel optimizationLevel;
    private boolean listToArrayPromotion;
    private OptimizationCostProfile optimizationCostProfile;

    /** Accumulated compiled validators for CIP-57 blueprint generation. */
    private final List<BlueprintGenerator.CompiledValidator> compiledValidators = new ArrayList<>();

    /** This compilation's validators: simple name -> binary name. Each simple name keys a shared resource (#326). */
    private final Map<String, String> validatorsBySimpleName = new HashMap<>();

    /** Same-project @OnchainLibrary sources: FQCN -> source metadata */
    private final Map<String, LibrarySource> sameProjectLibraries = new LinkedHashMap<>();

    /** Classpath library sources: FQCN -> source metadata */
    private final Map<String, LibrarySource> classpathLibraries = new LinkedHashMap<>();

    /** Whether classpath scanning has been done */
    private boolean classpathScanned = false;

    @Override
    public synchronized void init(ProcessingEnvironment processingEnv) {
        super.init(processingEnv);
        this.trees = Trees.instance(processingEnv);
        this.stdlib = StdlibRegistry.defaultRegistry();
        this.sourceMapEnabled = "true".equalsIgnoreCase(
                processingEnv.getOptions().get("julc.sourceMap"));
        this.blueprintEnabled = !"false".equalsIgnoreCase(
                processingEnv.getOptions().get("julc.blueprint"));
        var targetProfile = processingEnv.getOptions().getOrDefault(
                "julc.target", CompilerTarget.PLUTUS_V3_PV11.profileId());
        try {
            this.compilerTarget = CompilerTargetRegistry.targetForProfileId(targetProfile);
            CompilerOptions.requireJavacFrontend(processingEnv.getOptions().get("julc.frontend"));
            var promotion = processingEnv.getOptions().getOrDefault("julc.listToArrayPromotion", "false");
            if (!"true".equals(promotion) && !"false".equals(promotion)) {
                throw new CompilerException("julc.listToArrayPromotion requires true or false.");
            }
            listToArrayPromotion = Boolean.parseBoolean(promotion);
            var optimizationOptions = OptimizationConfiguration.apply(
                    new CompilerOptions().setTarget(compilerTarget).setListToArrayPromotion(listToArrayPromotion),
                    processingEnv.getOptions().getOrDefault(
                            "julc.optimization", OptimizationLevel.DEFAULT_SELECTOR),
                    processingEnv.getOptions().get("julc.costProfile"));
            this.optimizationLevel = optimizationOptions.getOptimizationLevel();
            this.optimizationCostProfile = optimizationOptions.getOptimizationCostProfile();
        } catch (CompilerException e) {
            this.processingFailed = true;
            processingEnv.getMessager().printMessage(
                    Diagnostic.Kind.ERROR, e.getMessage());
        }
    }

    /** JuLC reads the sources with its own javac, so the build's source level asks nothing of this processor. */
    @Override
    public SourceVersion getSupportedSourceVersion() {
        return SourceVersion.latestSupported();
    }

    @Override
    public Set<String> getSupportedAnnotationTypes() {
        return Set.of(
                "org.julclang.stdlib.annotation.SpendingValidator",
                "org.julclang.stdlib.annotation.MintingValidator",
                "org.julclang.stdlib.annotation.WithdrawValidator",
                "org.julclang.stdlib.annotation.CertifyingValidator",
                "org.julclang.stdlib.annotation.VotingValidator",
                "org.julclang.stdlib.annotation.ProposingValidator",
                "org.julclang.stdlib.annotation.MultiValidator",
                "org.julclang.stdlib.annotation.OnchainLibrary",
                JavacNames.STATE_CONTRACT
        );
    }

    @Override
    public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment roundEnv) {
        if (processingFailed) {
            return claims(annotations);
        }
        // 1. Collect same-project @OnchainLibrary sources, and those of its aliases
        collectSameProjectLibraries(annotations, roundEnv);

        // 2. Process validator elements (the class path's library sources are read when the first one needs them)
        for (TypeElement annotation : annotations) {
            String annotationName = annotation.getQualifiedName().toString();
            if (JavacNames.LIBRARY_ANNOTATIONS.contains(annotationName)) {
                continue; // already collected above
            }
            for (Element element : roundEnv.getElementsAnnotatedWith(annotation)) {
                processElement(element, annotation);
            }
        }

        // 3. Generate CIP-57 blueprint on final round
        if (roundEnv.processingOver() && blueprintEnabled && !processingFailed
                && !roundEnv.errorRaised() && !compiledValidators.isEmpty()) {
            generateBlueprint();
        }

        return claims(annotations);
    }

    /**
     * Whether this processor claims the round's annotations: yes, as before ADR-071, unless the round holds an alias of
     * {@code @OnchainLibrary}. That annotation belongs to its framework, whose own processor (JOUST's) must receive it
     * whatever the processor order, so a round holding it is left unclaimed (ADR-071 D3).
     */
    private static boolean claims(Set<? extends TypeElement> annotations) {
        return annotations.stream().noneMatch(annotation -> isAlias(annotation.getQualifiedName().toString()));
    }

    /** Whether {@code annotationName} is an alias of {@code @OnchainLibrary}, such as JOUST's {@code @StateContract}. */
    private static boolean isAlias(String annotationName) {
        return JavacNames.LIBRARY_ANNOTATIONS.contains(annotationName) && !annotationName.equals(JavacNames.ONCHAIN_LIBRARY);
    }

    /**
     * The round's top-level {@code @OnchainLibrary} classes, and those carrying an alias of it (ADR-071 D3), joined to
     * the library pool. An alias is taken from the round's annotations, so its name is never looked up.
     */
    private void collectSameProjectLibraries(Set<? extends TypeElement> annotations, RoundEnvironment roundEnv) {
        // Absent when julc-stdlib is not on the compile class path: a module of @StateContract classes alone.
        TypeElement onchainLibrary = findTypeElement(JavacNames.ONCHAIN_LIBRARY);
        if (onchainLibrary != null) collectLibraries(roundEnv.getElementsAnnotatedWith(onchainLibrary), "OnchainLibrary");
        for (TypeElement annotation : annotations) {
            if (isAlias(annotation.getQualifiedName().toString())) {
                collectLibraries(roundEnv.getElementsAnnotatedWith(annotation), annotation.getSimpleName().toString());
            }
        }
    }

    private void collectLibraries(Set<? extends Element> elements, String annotationName) {
        for (Element element : elements) {
            if (!(element instanceof TypeElement typeElement)) {
                continue;
            }
            String simpleName = typeElement.getSimpleName().toString();
            if (typeElement.getNestingKind() != NestingKind.TOP_LEVEL) {
                processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                        "@" + annotationName + " must be declared on a top-level class. Nested on-chain libraries are not"
                                + " supported.", element);
                continue;
            }
            String fqcn = typeElement.getQualifiedName().toString();
            if (sameProjectLibraries.containsKey(fqcn)) {
                continue;
            }
            try {
                var path = trees.getPath(element);
                if (path != null) {
                    String source = path.getCompilationUnit().getSourceFile()
                            .getCharContent(true).toString();
                    sameProjectLibraries.put(fqcn, LibrarySourceResolver.librarySourceFromSimpleName(simpleName, source));
                }
            } catch (IOException e) {
                processingEnv.getMessager().printMessage(Diagnostic.Kind.WARNING,
                        "Could not read source for @" + annotationName + " class: " + simpleName, element);
            }
        }
    }

    private TypeElement findTypeElement(String qualifiedName) {
        return processingEnv.getElementUtils().getTypeElement(qualifiedName);
    }

    /**
     * Reads the class path's library sources once, when the first validator needs them. An index or source it cannot
     * read costs only that entry, and is reported as a note (ADR-071 D2): a note, not a warning, so a build with
     * {@code -Werror} behaves as before.
     */
    private void scanClasspathLibraries() {
        if (classpathScanned) return;
        classpathScanned = true;
        classpathLibraries.putAll(LibrarySourceResolver.scanClasspathSources(getClass().getClassLoader(),
                problem -> processingEnv.getMessager().printMessage(Diagnostic.Kind.NOTE,
                        "JuLC skipped an on-chain library source on the processor path: " + problem)));
    }

    private void processElement(Element element, TypeElement annotation) {
        String className = element.getSimpleName().toString();
        String binaryName = processingEnv.getElementUtils().getBinaryName((TypeElement) element).toString();
        String sameSimpleName = validatorsBySimpleName.putIfAbsent(className, binaryName);
        if (sameSimpleName != null && !sameSimpleName.equals(binaryName)) {
            processingFailed = true;
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                    "Two validators in this compilation are named " + className + ": " + sameSimpleName + " and "
                            + binaryName + ". JuLC also writes each script under its simple name, as "
                            + ScriptResourcePaths.simpleName(className, ScriptResourcePaths.SCRIPT_SUFFIX)
                            + ", and the CIP-57 blueprint uses it as the validator's title. Rename one of them, or"
                            + " compile them in separate modules.",
                    element);
            return;
        }
        try {
            // 1. Read source file via Trees API
            var path = trees.getPath(element);
            if (path == null) {
                processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                        "Cannot find source for " + className, element);
                return;
            }
            String source = path.getCompilationUnit().getSourceFile().getCharContent(true).toString();

            // 2. Resolve library sources needed by this validator
            scanClasspathLibraries();
            List<String> librarySources = resolveLibrarySources(source);

            // 3. Compile with JulcCompiler (multi-file if libraries found)
            var options = new CompilerOptions()
                    .setTarget(compilerTarget)
                    .setOptimizationLevel(optimizationLevel).setListToArrayPromotion(listToArrayPromotion);
            if (optimizationCostProfile != null) {
                options.setOptimizationCostProfile(optimizationCostProfile);
            }
            if (sourceMapEnabled) {
                options.setSourceMapEnabled(true);
            }
            // The class path's sources are JAR sources: the javac gate ranks them below this project's (ADR-068 D8).
            options.setJarLibrarySources(LibrarySourceResolver.jarSourceTexts(libraryPool(), classpathLibraries));
            var compiler = new JulcCompiler(stdlib, options);
            var contractResult = blueprintEnabled
                    ? compiler.compileContract(source, librarySources)
                    : null;
            var result = blueprintEnabled
                    ? contractResult.compileResult()
                    : compiler.compile(source, librarySources);

            if (result.hasErrors()) {
                processingFailed = true;
                processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                        "Plutus compilation failed for " + className + ": " + result.diagnostics(),
                        element);
                return;
            }

            // 4. Generate output
            var program = result.program();
            var script = JulcScriptAdapter.fromProgram(program);

            var scriptPurpose = JavaSourceIntrospector.scriptPurpose(annotation.getSimpleName().toString());
            String scriptType = ScriptPurposeMetadata.textEnvelopeType();
            String purpose = ScriptPurposeMetadata.jsonPurpose(scriptPurpose);

            // Build params string from CompileResult
            String paramsStr = result.params().stream()
                    .map(p -> p.name() + ":" + p.type())
                    .collect(Collectors.joining(","));

            // For parameterized validators, hash depends on applied params — store empty
            String scriptHash = result.isParameterized()
                    ? "" : JulcScriptAdapter.scriptHash(program);

            int sizeBytes = result.scriptSizeBytes();
            String sizeStr = result.scriptSizeFormatted();

            var output = new ValidatorOutput(scriptType, purpose, className,
                    script.getCborHex(), scriptHash, paramsStr, sizeBytes, binaryName);

            // 5. Write under the qualified and the simple name (ScriptResourcePaths)
            String outputJson = output.toJson();
            for (String resourcePath : ScriptResourcePaths.written(binaryName, className, ScriptResourcePaths.SCRIPT_SUFFIX)) {
                writeResource(resourcePath, outputJson, element);
            }

            // 6. Write source map if enabled and available, beside each copy of the script
            if (sourceMapEnabled && result.hasSourceMap()) {
                var indexed = result.sourceMap().toIndexed(program.term());
                String sourceMapJson = SourceMapSerializer.toJson(indexed, className);
                for (String resourcePath : ScriptResourcePaths.written(
                        binaryName, className, ScriptResourcePaths.SOURCE_MAP_SUFFIX)) {
                    writeResource(resourcePath, sourceMapJson, element);
                }
                processingEnv.getMessager().printMessage(Diagnostic.Kind.NOTE,
                        "Generated source map for " + className
                                + " (" + indexed.size() + " entries, optimization skipped)",
                        element);
            }

            // Accumulate for CIP-57 blueprint generation
            if (blueprintEnabled) {
                compiledValidators.add(new BlueprintGenerator.CompiledValidator(
                        className, result, contractResult.contractSchema()));
            }

            String libMsg = librarySources.isEmpty() ? "" : " (with " + librarySources.size() + " library file(s))";
            processingEnv.getMessager().printMessage(Diagnostic.Kind.NOTE,
                    "Compiled Plutus validator: " + className + " (target: "
                            + result.target().profileId() + ", optimization: "
                            + result.optimizationReport().level().profileId() + ", listToArrayPromotion: "
                            + result.optimizationReport().listToArrayPromotion() + ", compiler: "
                            + result.optimizationReport().compilerVersion() + ", hash: " + scriptHash
                            + ", size: " + sizeStr + ")" + libMsg,
                    element);

        } catch (CompilerException e) {
            processingFailed = true;
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                    "Plutus compilation error: " + e.describe(), element);
        } catch (IOException e) {
            processingFailed = true;
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                    "I/O error writing compiled script for " + className + ": " + e.getMessage(),
                    element);
        } catch (Exception e) {
            processingFailed = true;
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                    "Unexpected compilation error for " + className + ": " + e.getClass().getSimpleName() + ": " + e.getMessage(),
                    element);
        }
    }

    private void writeResource(String path, String content, Element element) throws IOException {
        var resource = processingEnv.getFiler().createResource(StandardLocation.CLASS_OUTPUT, "", path, element);
        // UTF-8 whatever javac's -encoding: the loader reads it as UTF-8 and compares the recorded class name.
        try (Writer writer = new OutputStreamWriter(resource.openOutputStream(), StandardCharsets.UTF_8)) {
            writer.write(content);
        }
    }

    /** Same-project and class-path libraries, merged by primary name (same-project takes precedence). */
    private Map<String, LibrarySource> libraryPool() {
        var pool = new LinkedHashMap<>(classpathLibraries);
        pool.putAll(sameProjectLibraries);
        return pool;
    }

    /**
     * Resolve library sources needed by the given validator source.
     * Uses import statements and same-package references to find matching
     * {@code @OnchainLibrary} classes, then recursively resolves transitive imports.
     */
    private List<String> resolveLibrarySources(String validatorSource) {
        var pool = libraryPool();

        return LibrarySourceResolver.resolve(validatorSource, pool);
    }

    /**
     * Generate aggregated CIP-57 blueprint from all compiled validators.
     */
    private void generateBlueprint() {
        try {
            String projectName = processingEnv.getOptions().getOrDefault("julc.projectName", "julc-project");
            String projectVersion = processingEnv.getOptions().getOrDefault("julc.projectVersion", "0.0.0");

            var config = new BlueprintConfig(projectName, projectVersion);
            var blueprint = BlueprintGenerator.generate(config, compiledValidators);

            var filer = processingEnv.getFiler();
            var resource = filer.createResource(
                    StandardLocation.CLASS_OUTPUT,
                    "",
                    "META-INF/plutus/plutus.json");

            try (Writer writer = resource.openWriter()) {
                writer.write(blueprint.toJson());
            }

            processingEnv.getMessager().printMessage(Diagnostic.Kind.NOTE,
                    "Generated CIP-57 blueprint: META-INF/plutus/plutus.json ("
                            + compiledValidators.size() + " validator(s))");
        } catch (IOException | IllegalArgumentException e) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                    "Could not generate CIP-57 blueprint: " + e.getMessage());
        }
    }
}

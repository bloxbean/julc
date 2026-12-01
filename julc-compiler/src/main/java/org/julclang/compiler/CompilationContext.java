package org.julclang.compiler;

import org.julclang.compiler.codegen.SharedBindings;
import org.julclang.compiler.error.CompilerDiagnostic;
import org.julclang.compiler.frontend.javac.JavacProvenance;
import org.julclang.compiler.pir.ArrayLiteralFoldPass;
import org.julclang.compiler.pir.ListIndexPromotionPass;
import org.julclang.compiler.pir.PirTerm;
import org.julclang.compiler.pir.PirType;
import org.julclang.compiler.pir.ValueConversionSharingPass;
import org.julclang.compiler.pir.ValueLiteralFoldPass;
import org.julclang.compiler.uplc.UplcOptimizer;
import org.julclang.compiler.uplc.compact.CompactPhase;
import org.julclang.vm.OptimizationCostProfile;
import org.julclang.vm.ProtocolCapability;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Configuration resolved for one compiler invocation, and the state its stages report into.
 *
 * <p>The context snapshots mutable {@link CompilerOptions} at the compiler
 * boundary. It is then passed through the pipeline so every target-sensitive
 * stage observes the same target and options. Stages record diagnostics and
 * applied optimization rules here, and the Java frontend may install the
 * binder-namespace check (ADR-060).
 */
public final class CompilationContext {

    /**
     * The rules that {@link CompilerOptions#disableOptimizationRule(String)} accepts: the
     * PIR-to-PIR passes, the assembly's handler sharing and the optimizer's closed-value sharing (ADR-076), each of
     * which checks {@link #ruleEnabled(String)} before it rewrites. The other rules implemented inside
     * {@code UplcGenerator} and {@code UplcOptimizer} are selected by the optimization level only.
     */
    private static final Set<String> SWITCHABLE_OPTIMIZATION_RULES = Set.of(
            ValueConversionSharingPass.RULE,
            ValueConversionSharingPass.PROJECTION_RULE,
            ListIndexPromotionPass.RULE,
            ValueLiteralFoldPass.RULE,
            ArrayLiteralFoldPass.RULE,
            SharedBindings.RULE,
            UplcOptimizer.SHARED_CLOSED_VALUES_RULE);

    private final ResolvedCompilerTarget resolvedTarget;
    private final boolean verbose;
    private final boolean sourceMapEnabled;
    private final OptimizationLevel optimizationLevel;
    private final OptimizationCostProfile optimizationCostProfile;
    private final Set<String> disabledOptimizationRules;
    private final Consumer<String> logger;
    private final CompactCandidate compactCandidate;
    private CompactReport compactReport;
    private final List<CompilerDiagnostic> diagnostics = new ArrayList<>();
    private final LinkedHashSet<String> appliedOptimizationRules = new LinkedHashSet<>();
    private Predicate<String> binderNamespace;
    private JavacProvenance javacProvenance = JavacProvenance.UNAVAILABLE;
    /** The sources this compilation's class-path scan found, by identity (ADR-068 D8). */
    private final Set<String> jarSources = Collections.newSetFromMap(new IdentityHashMap<>());

    private CompilationContext(
            ResolvedCompilerTarget resolvedTarget,
            boolean verbose,
            boolean sourceMapEnabled,
            OptimizationLevel optimizationLevel,
            OptimizationCostProfile optimizationCostProfile,
            Set<String> disabledOptimizationRules,
            Consumer<String> logger,
            CompactCandidate compactCandidate) {
        this.resolvedTarget = Objects.requireNonNull(resolvedTarget, "resolvedTarget");
        this.verbose = verbose;
        this.sourceMapEnabled = sourceMapEnabled;
        this.optimizationLevel = Objects.requireNonNull(
                optimizationLevel, "optimizationLevel");
        this.optimizationCostProfile = optimizationCostProfile;
        this.disabledOptimizationRules = Set.copyOf(disabledOptimizationRules);
        this.logger = Objects.requireNonNull(logger, "logger");
        this.compactCandidate = compactCandidate;
    }

    /** Resolve and snapshot options for one compilation. */
    public static CompilationContext resolve(CompilerOptions options) {
        var effectiveOptions = options != null ? options : new CompilerOptions();
        var resolvedTarget = CompilerTargetRegistry.resolve(effectiveOptions.getTarget());
        var optimizationLevel = effectiveOptions.getOptimizationLevel();
        var costProfile = effectiveOptions.getOptimizationCostProfile();
        if (costProfile != null
                && !costProfile.target().equals(resolvedTarget.target().ledgerTarget())) {
            throw CompilerTargetDiagnostics.optimizationCostProfileTargetMismatch(
                    costProfile, resolvedTarget.target());
        }
        for (var ruleId : effectiveOptions.getDisabledOptimizationRules()) {
            boolean compactRule = optimizationLevel.pv11CompactRulesEnabled() && CompactPhase.RULES.contains(ruleId);
            if (!SWITCHABLE_OPTIMIZATION_RULES.contains(ruleId) && !compactRule) {
                var known = new ArrayList<>(switchableOptimizationRules());
                if (optimizationLevel.pv11CompactRulesEnabled()) known.addAll(CompactPhase.RULES);
                throw CompilerTargetDiagnostics.unknownOptimizationRule(ruleId, known);
            }
        }
        return new CompilationContext(
                resolvedTarget,
                effectiveOptions.isVerbose(),
                effectiveOptions.isSourceMapEnabled(),
                optimizationLevel,
                costProfile,
                effectiveOptions.getDisabledOptimizationRules(),
                effectiveOptions.getLogger(),
                CompactCandidate.CHOSEN);
    }

    /**
     * A new context of the same options that builds one candidate of {@link CompactFork}: it shares no diagnostics, rules,
     * provenance or report with this one, only what the caller set before it compiled. The second candidate logs nothing,
     * since the first has.
     */
    CompilationContext compactCandidate(CompactCandidate candidate) {
        boolean first = candidate == CompactCandidate.SAFE;
        var context = new CompilationContext(resolvedTarget, first && verbose, sourceMapEnabled, optimizationLevel,
                optimizationCostProfile, disabledOptimizationRules, first ? logger : message -> { }, candidate);
        context.jarSources.addAll(jarSources);
        context.diagnostics.addAll(diagnostics);
        context.javacProvenance = javacProvenance;
        context.binderNamespace = binderNamespace;
        return context;
    }

    /**
     * Takes over what {@code candidate} reported, so that a caller that reads its own context after a compilation finds there
     * what it finds at every other level.
     */
    void adopt(CompilationContext candidate) {
        diagnostics.clear();
        diagnostics.addAll(candidate.diagnostics);
        appliedOptimizationRules.addAll(candidate.appliedOptimizationRules);
        javacProvenance = candidate.javacProvenance;
        compactReport = candidate.compactReport;
    }

    /** Which candidate of {@link CompactFork} this compilation builds, if the level has two. */
    public CompactCandidate compactCandidate() {
        return compactCandidate;
    }

    /** What the script-size rules of ADR-079 did, or null below their level and in a source-map build. */
    public CompactReport compactReport() {
        return compactReport;
    }

    public void recordCompactReport(CompactReport report) {
        this.compactReport = report;
    }

    /** Marks sources this compilation's class-path scan found: on the javac frontend they rank as JAR sources (D8). */
    void markJarSources(Collection<String> sources) {
        jarSources.addAll(sources);
    }

    boolean isJarSource(String source) {
        return jarSources.contains(source);
    }

    /** The rule ids that can be disabled individually, in catalog order. */
    public static List<String> switchableOptimizationRules() {
        return List.of(
                ValueConversionSharingPass.RULE,
                ValueConversionSharingPass.PROJECTION_RULE,
                ListIndexPromotionPass.RULE,
                ValueLiteralFoldPass.RULE,
                ArrayLiteralFoldPass.RULE);
    }

    /**
     * Whether a switchable rule may fire in this compilation. The level gates remain the
     * primary selection; this only subtracts rules that were explicitly disabled.
     */
    public boolean ruleEnabled(String ruleId) {
        return !disabledOptimizationRules.contains(ruleId);
    }

    /** Create a context for the documented pinned PV11 defaults. */
    public static CompilationContext pv11Defaults() {
        return resolve(new CompilerOptions());
    }

    public ResolvedCompilerTarget resolvedTarget() {
        return resolvedTarget;
    }

    public CompilerTarget target() {
        return resolvedTarget.target();
    }

    public boolean isVerbose() {
        return verbose;
    }

    public boolean isSourceMapEnabled() {
        return sourceMapEnabled;
    }

    public OptimizationLevel optimizationLevel() {
        return optimizationLevel;
    }

    public OptimizationCostProfile optimizationCostProfile() {
        return optimizationCostProfile;
    }

    /** The optimization rules this compilation disabled (an immutable snapshot). */
    public Set<String> disabledOptimizationRules() {
        return disabledOptimizationRules;
    }

    /** Record one stable rule identity in first-application order. */
    public void recordOptimizationRule(String ruleId) {
        if (ruleId == null || ruleId.isBlank()) {
            throw new IllegalArgumentException("ruleId must not be blank");
        }
        appliedOptimizationRules.add(ruleId);
    }

    public void recordOptimizationRules(Iterable<String> ruleIds) {
        Objects.requireNonNull(ruleIds, "ruleIds");
        ruleIds.forEach(this::recordOptimizationRule);
    }

    /** What javac saw of this compilation (ADR-068 D3). */
    public JavacProvenance javacProvenance() {
        return javacProvenance;
    }

    public void setJavacProvenance(JavacProvenance provenance) {
        javacProvenance = provenance;
    }

    public OptimizationReport optimizationReport() {
        return OptimizationReport.of(
                optimizationLevel,
                null, // No current compiler rule consumes numeric cost parameters (ADR-032 #153).
                List.copyOf(appliedOptimizationRules));
    }

    /** Whether both the ledger profile and selected UPLC version support a capability. */
    public boolean supports(ProtocolCapability capability) {
        if (capability == ProtocolCapability.CONSTR_CASE
                && !target().uplcVersion().supportsConstrAndCase()) {
            return false;
        }
        return resolvedTarget.featureProfile().supports(capability);
    }

    /** Records {@code diagnostic} on this compilation. */
    public void report(CompilerDiagnostic diagnostic) {
        diagnostics.add(diagnostic);
    }

    /** Return an immutable snapshot of diagnostics reported in this compilation. */
    public List<CompilerDiagnostic> diagnostics() {
        return List.copyOf(diagnostics);
    }

    public void log(String message) {
        if (verbose) {
            logger.accept("[julc] " + message);
        }
    }

    public void logf(String format, Object... args) {
        if (verbose) {
            logger.accept("[julc] " + String.format(format, args));
        }
    }

    public void warnf(String format, Object... args) {
        logger.accept("[julc] WARN: " + String.format(format, args));
    }

    /**
     * ADR-060 G2: require every binder that reaches UPLC generation to be accepted by
     * {@code allowed}. The Java frontend enables this in tests.
     */
    public void verifyBinderNames(Predicate<String> allowed) {
        this.binderNamespace = Objects.requireNonNull(allowed, "allowed");
    }

    /** Fails when a binder is outside the namespace the frontend declared: a compiler bug. */
    public void checkBinderName(String name) {
        if (binderNamespace != null && !binderNamespace.test(name)) {
            throw new IllegalStateException("binder '" + name
                    + "' is neither a reserved '#' name nor a source name");
        }
    }
}

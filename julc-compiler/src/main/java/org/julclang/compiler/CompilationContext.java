package org.julclang.compiler;

import org.julclang.compiler.codegen.BoundaryForms;
import org.julclang.compiler.codegen.SharedBindings;
import org.julclang.compiler.error.CompilerDiagnostic;
import org.julclang.compiler.frontend.javac.JavacProvenance;
import org.julclang.compiler.pir.ArrayLiteralFoldPass;
import org.julclang.compiler.pir.ListIndexPromotionPass;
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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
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
    private final boolean listToArrayPromotion;
    private final OptimizationCostProfile optimizationCostProfile;
    private final Set<String> disabledOptimizationRules;
    private final Set<String> compactExperiments;
    private final Consumer<String> logger;
    private CompactReport compactReport;
    private final List<CompilerDiagnostic> diagnostics = new ArrayList<>();
    private final LinkedHashSet<String> appliedOptimizationRules = new LinkedHashSet<>();
    private Predicate<String> binderNamespace;
    private JavacProvenance javacProvenance = JavacProvenance.UNAVAILABLE;
    /** The sources this compilation's class-path scan found, by identity (ADR-068 D8). */
    private final Set<String> jarSources = Collections.newSetFromMap(new IdentityHashMap<>());
    /** What O16 and O17 shared, by rule: the binders each added, sorted (ADR-079 I5, for I6's fork). */
    private final Map<String, List<String>> sharedSelections = new LinkedHashMap<>();
    private Map<String, List<String>> givenSelections;
    private final Map<String, List<String>> givenPresent = new LinkedHashMap<>();
    /** The datum and redeemer checks this compilation built, with D3's form of each (ADR-079 I6). */
    private final BoundaryForms boundaryForms = new BoundaryForms();
    /** A candidate's log lines, kept until it is adopted; null for a compilation's own context. */
    private final List<String> heldLog;

    private CompilationContext(
            ResolvedCompilerTarget resolvedTarget,
            boolean verbose,
            boolean sourceMapEnabled,
            OptimizationLevel optimizationLevel,
            boolean listToArrayPromotion,
            OptimizationCostProfile optimizationCostProfile,
            Set<String> disabledOptimizationRules,
            Set<String> compactExperiments,
            Consumer<String> logger) {
        this.resolvedTarget = Objects.requireNonNull(resolvedTarget, "resolvedTarget");
        this.verbose = verbose;
        this.sourceMapEnabled = sourceMapEnabled;
        this.optimizationLevel = Objects.requireNonNull(
                optimizationLevel, "optimizationLevel");
        this.listToArrayPromotion = listToArrayPromotion;
        this.optimizationCostProfile = optimizationCostProfile;
        this.disabledOptimizationRules = Set.copyOf(disabledOptimizationRules);
        this.compactExperiments = Set.copyOf(compactExperiments);
        this.logger = Objects.requireNonNull(logger, "logger");
        this.heldLog = null;
    }

    /** A candidate of {@code parent}: its options, a copy of what it recorded so far, and a log of its own. */
    private CompilationContext(CompilationContext parent) {
        this.resolvedTarget = parent.resolvedTarget;
        this.verbose = parent.verbose;
        this.sourceMapEnabled = parent.sourceMapEnabled;
        this.optimizationLevel = parent.optimizationLevel;
        this.listToArrayPromotion = parent.listToArrayPromotion;
        this.optimizationCostProfile = parent.optimizationCostProfile;
        this.disabledOptimizationRules = parent.disabledOptimizationRules;
        this.compactExperiments = parent.compactExperiments;
        this.heldLog = new ArrayList<>();
        this.logger = heldLog::add;
        this.compactReport = parent.compactReport;
        this.diagnostics.addAll(parent.diagnostics);
        this.appliedOptimizationRules.addAll(parent.appliedOptimizationRules);
        this.binderNamespace = parent.binderNamespace;
        this.javacProvenance = parent.javacProvenance;
        this.jarSources.addAll(parent.jarSources);
        this.sharedSelections.putAll(parent.sharedSelections);
    }

    /**
     * One of I6's candidates (ADR-079 M4a): a context that lowers as this one would, into sinks of its own. What it records,
     * rules, report, diagnostics and log lines, reaches this compilation only if it is {@linkplain #adopt adopted}.
     */
    public CompilationContext candidate() {
        return new CompilationContext(this);
    }

    /** What {@code candidate} recorded becomes what this compilation recorded, whole; its log lines are written now. */
    public void adopt(CompilationContext candidate) {
        if (candidate.heldLog == null) throw new IllegalArgumentException("not a candidate");
        compactReport = candidate.compactReport;
        diagnostics.clear();
        diagnostics.addAll(candidate.diagnostics);
        appliedOptimizationRules.clear();
        appliedOptimizationRules.addAll(candidate.appliedOptimizationRules);
        javacProvenance = candidate.javacProvenance;
        sharedSelections.clear();
        sharedSelections.putAll(candidate.sharedSelections);
        candidate.heldLog.forEach(logger);
        candidate.heldLog.clear();
    }

    /** Records what {@code rule}, O16 or O17, shared: the binders it added. */
    public void recordSharedSelection(String rule, List<String> binders) {
        sharedSelections.put(rule, binders.stream().sorted().toList());
    }

    /**
     * ADR-079 I5, for I6's fork, on a candidate only: O16 and O17 share in this candidate what {@code selections} says they
     * shared in the first, O17 each value of it that occurs here whatever its count, and neither anything else.
     */
    public void giveSharedSelections(Map<String, List<String>> selections) {
        // Only where the fork runs: at any other level, in a source-map build or with D3 off, O16 and O17 choose for
        // themselves, as they did before ADR-079 (I7).
        if (heldLog == null || boundaryForms() == null)
            throw new IllegalStateException("only D3's candidate of I6's fork, at the compact level, is given what to share");
        givenSelections = Map.copyOf(selections);
    }

    /** What {@code rule} is given to share here, or null where it chooses for itself. */
    public List<String> givenSelection(String rule) {
        return givenSelections == null ? null : givenSelections.get(rule);
    }

    /** Records which of the values given to {@code rule} it found in the program it shared in, before sharing. */
    public void recordGivenPresent(String rule, List<String> binders) {
        givenPresent.put(rule, binders.stream().sorted().toList());
    }

    /** What {@link #recordGivenPresent} recorded, by rule. */
    public Map<String, List<String>> givenPresent() {
        return Map.copyOf(givenPresent);
    }

    /** What O16 and O17 shared in this compilation, by rule. */
    public Map<String, List<String>> sharedSelections() {
        return Map.copyOf(sharedSelections);
    }

    /** The datum and redeemer checks built so far, each with D3's form (ADR-079 I6). */
    public BoundaryForms boundaryForms() {
        // Only where I6's fork can run: elsewhere nothing is recorded, and what is built is built as before ADR-079.
        return compactRulesApply() && ruleEnabled(CompactPhase.BOUNDARY_FUNCTIONS_RULE) ? boundaryForms : null;
    }

    /** Resolve and snapshot options for one compilation. */
    public static CompilationContext resolve(CompilerOptions options) {
        var effectiveOptions = options != null ? options : new CompilerOptions();
        var resolvedTarget = CompilerTargetRegistry.resolve(effectiveOptions.getTarget());
        effectiveOptions.validateListToArrayPromotion();
        var optimizationLevel = effectiveOptions.getOptimizationLevel();
        var costProfile = effectiveOptions.getOptimizationCostProfile();
        if (costProfile != null
                && !costProfile.target().equals(resolvedTarget.target().ledgerTarget())) {
            throw CompilerTargetDiagnostics.optimizationCostProfileTargetMismatch(
                    costProfile, resolvedTarget.target());
        }
        for (var id : effectiveOptions.getCompactExperiments()) {
            if (!optimizationLevel.pv11CompactRulesEnabled()) {
                throw new IllegalArgumentException("Compact experiment " + id + " requires COMPACT");
            }
            if (!CompactPhase.EXPERIMENTS.contains(id)) {
                throw CompilerTargetDiagnostics.unknownOptimizationRule(id, CompactPhase.EXPERIMENTS);
            }
        }
        for (var ruleId : effectiveOptions.getDisabledOptimizationRules()) {
            boolean compactRule = optimizationLevel.pv11CompactRulesEnabled() && (CompactPhase.LEVEL_RULES.contains(ruleId)
                    || CompactPhase.EXPERIMENTS.contains(ruleId));
            if (!SWITCHABLE_OPTIMIZATION_RULES.contains(ruleId) && !compactRule) {
                var known = new ArrayList<>(switchableOptimizationRules());
                if (optimizationLevel.pv11CompactRulesEnabled()) {
                    known.addAll(CompactPhase.LEVEL_RULES);
                    known.addAll(CompactPhase.EXPERIMENTS);
                }
                throw CompilerTargetDiagnostics.unknownOptimizationRule(ruleId, known);
            }
        }
        return new CompilationContext(
                resolvedTarget,
                effectiveOptions.isVerbose(),
                effectiveOptions.isSourceMapEnabled(),
                optimizationLevel,
                effectiveOptions.isListToArrayPromotion(),
                costProfile,
                effectiveOptions.getDisabledOptimizationRules(),
                effectiveOptions.getCompactExperiments(),
                effectiveOptions.getLogger());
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

    /**
     * The level that lowering follows. At the compact level that is {@code SAFE}, whose result the rules of ADR-079 start
     * from: whatever asks for the level lowers as it does there. {@link #requestedOptimizationLevel()} is what was asked for.
     */
    public OptimizationLevel optimizationLevel() {
        return optimizationLevel.pv11CompactRulesEnabled() ? OptimizationLevel.SAFE : optimizationLevel;
    }

    /** The level this compilation was asked for, which its report names. */
    public OptimizationLevel requestedOptimizationLevel() {
        return optimizationLevel;
    }

    /** Whether this compilation applies the rules of ADR-079: at their level, and not in a source-map build. */
    public boolean compactRulesApply() {
        return optimizationLevel.pv11CompactRulesEnabled() && !sourceMapEnabled;
    }

    public boolean listToArrayPromotion() {
        return listToArrayPromotion;
    }

    public OptimizationCostProfile optimizationCostProfile() {
        return optimizationCostProfile;
    }

    /** Requested compact experiments, before applying the disabled-rule set. */
    public Set<String> compactExperiments() {
        return compactExperiments;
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
                listToArrayPromotion,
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
     * <p>
     * {@code allowed} is a membership test with no effect of its own: it is asked about the binders of every candidate of
     * ADR-079's fork, including one that is not emitted, since G2 holds of each candidate lowered.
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

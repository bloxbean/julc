package org.julclang.compiler;

import org.julclang.vm.OptimizationCostProfile;

import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Configuration options for the JuLC compiler.
 * <p>
 * Use {@link #setVerbose(boolean)} to enable verbose output that logs
 * each compilation stage and internal decisions.
 */
public class CompilerOptions {
    private boolean verbose = false;
    private boolean sourceMapEnabled = false;
    private CompilerTarget target = CompilerTarget.PLUTUS_V3_PV11;
    private OptimizationLevel optimizationLevel = OptimizationLevel.DEFAULT;
    private boolean listToArrayPromotion;
    private OptimizationCostProfile optimizationCostProfile;
    private final Set<String> disabledOptimizationRules = new LinkedHashSet<>();
    private final Set<String> compactExperiments = new LinkedHashSet<>();
    private Consumer<String> logger = System.out::println;
    private Set<String> jarLibrarySources = Set.of();

    /**
     * Select the ledger target for this compilation.
     *
     * <p>JuLC currently supports only {@link CompilerTarget#PLUTUS_V3_PV11}.
     * Unsupported targets fail explicitly when compilation begins; they never
     * fall back to this default.
     */
    public CompilerOptions setTarget(CompilerTarget target) {
        this.target = Objects.requireNonNull(target, "target");
        return this;
    }

    /** Return the requested compiler target. */
    public CompilerTarget getTarget() {
        return target;
    }

    /** Select optimizer rollout independently from compiler-target legality. */
    public CompilerOptions setOptimizationLevel(OptimizationLevel optimizationLevel) {
        this.optimizationLevel = Objects.requireNonNull(
                optimizationLevel, "optimizationLevel");
        return this;
    }

    public OptimizationLevel getOptimizationLevel() {
        return optimizationLevel;
    }

    /**
     * Opt into ADR-043 on SAFE or COMPACT. Repeated list indexing may become cheaper,
     * but conversion costs depend on list length and out-of-range errors can name IndexArray.
     */
    public CompilerOptions setListToArrayPromotion(boolean enabled) {
        listToArrayPromotion = enabled;
        return this;
    }

    public boolean isListToArrayPromotion() {
        return listToArrayPromotion;
    }

    /** Validate after both options have been set, independently of setter order. */
    void validateListToArrayPromotion() {
        if (listToArrayPromotion && !optimizationLevel.pv11SafeRulesEnabled()) {
            throw new CompilerException("List-to-array promotion requires optimization level safe or compact.");
        }
    }

    /**
     * Retain an optional pinned profile for configuration compatibility.
     * Current compiler rules do not read its numeric parameters; it is not required
     * by any optimization level and does not configure runtime evaluation.
     * Supplying a profile does not enable cost-directed rules by itself.
     */
    public CompilerOptions setOptimizationCostProfile(
            OptimizationCostProfile optimizationCostProfile) {
        this.optimizationCostProfile = Objects.requireNonNull(
                optimizationCostProfile, "optimizationCostProfile");
        return this;
    }

    public OptimizationCostProfile getOptimizationCostProfile() {
        return optimizationCostProfile;
    }

    /**
     * Keep one optimization rule off at every level, identified by the id it reports in the
     * optimization report (for example {@code pv11.o8.value-sharing}). Only the PIR-to-PIR
     * passes listed by {@link CompilationContext#switchableOptimizationRules()} can be switched
     * off individually; any other identifier fails when compilation begins rather than being
     * ignored. {@link OptimizationLevel#COMPACT} has rules of its own, which can be switched
     * off at that level only (ADR-079). The switch exists so that each rule can be reviewed, measured
     * and, if necessary, excluded on its own (ADR-044). Disabling a rule takes precedence
     * over enabling it through a level or {@link #setListToArrayPromotion(boolean)}.
     */
    public CompilerOptions disableOptimizationRule(String ruleId) {
        Objects.requireNonNull(ruleId, "ruleId");
        if (ruleId.isBlank()) throw new IllegalArgumentException("ruleId must not be blank");
        disabledOptimizationRules.add(ruleId);
        return this;
    }

    /** The rule ids passed to {@link #disableOptimizationRule(String)}, in insertion order. */
    public Set<String> getDisabledOptimizationRules() {
        return Collections.unmodifiableSet(disabledOptimizationRules);
    }

    /**
     * Opt into one versioned compiler experiment (ADR-082). Requires COMPACT.
     * Identifiers are checked when the options are resolved. Source-map builds stay safe.
     * Disabling the same rule takes precedence. This selection can change script hashes.
     */
    public CompilerOptions enableCompactExperiment(String ruleId) {
        compactExperiments.add(Objects.requireNonNull(ruleId, "ruleId"));
        return this;
    }

    /** Individually requested experiments, before applying the disabled-rule set. */
    public Set<String> getCompactExperiments() {
        return Collections.unmodifiableSet(compactExperiments);
    }

    public CompilerOptions setVerbose(boolean verbose) {
        this.verbose = verbose;
        return this;
    }

    public boolean isVerbose() {
        return verbose;
    }

    /**
     * Enable source map generation. When enabled, the compiler captures source positions
     * for UPLC terms and skips optimization to preserve Term identity for runtime lookup.
     */
    public CompilerOptions setSourceMapEnabled(boolean sourceMapEnabled) {
        this.sourceMapEnabled = sourceMapEnabled;
        return this;
    }

    public boolean isSourceMapEnabled() {
        return sourceMapEnabled;
    }

    /**
     * Experimental (ADR-068 M1, D8): the library sources of this compilation that came from JARs (a class-path scan),
     * by provenance: the {@code String} objects the scan returned, compared by identity, never by text, so a project
     * source whose text equals a JAR copy stays a project source. javac ranks JAR sources below project
     * sources (a JAR unit declaring a project unit's name is shadowed); every other library source is a project
     * source.
     */
    public CompilerOptions setJarLibrarySources(Collection<String> sources) {
        var identities = Collections.newSetFromMap(new IdentityHashMap<String, Boolean>());
        identities.addAll(sources);
        this.jarLibrarySources = Collections.unmodifiableSet(identities);
        return this;
    }

    /** The library sources marked as JAR sources, an identity set ({@link #setJarLibrarySources}). */
    public Set<String> getJarLibrarySources() {
        return jarLibrarySources;
    }

    public CompilerOptions setLogger(Consumer<String> logger) {
        this.logger = Objects.requireNonNull(logger, "logger");
        return this;
    }

    Consumer<String> getLogger() {
        return logger;
    }

    /**
     * Log a message if verbose mode is enabled.
     */
    public void log(String msg) {
        if (verbose) logger.accept("[julc] " + msg);
    }

    /**
     * Log a formatted message if verbose mode is enabled.
     */
    public void logf(String fmt, Object... args) {
        if (verbose) logger.accept("[julc] " + String.format(fmt, args));
    }

    /**
     * Log a warning unconditionally (not gated by verbose mode).
     */
    public void warnf(String fmt, Object... args) {
        logger.accept("[julc] WARN: " + String.format(fmt, args));
    }

    /**
     * For a host that still takes the old frontend option (ADR-068 M6 removed it): {@code null} and {@code javac} are what JuLC
     * does anyway, and anything else stops with what to do.
     *
     * @throws CompilerException for any other value
     */
    public static void requireJavacFrontend(String frontend) {
        if (frontend == null || frontend.equalsIgnoreCase("javac")) return;
        throw new CompilerException("The Java frontend option is gone: JuLC reads Java with javac alone, and '"
                + frontend + "' is no longer selectable. Remove the option from the build; the release notes list the rewrites"
                + " for sources javac rejects.");
    }
}

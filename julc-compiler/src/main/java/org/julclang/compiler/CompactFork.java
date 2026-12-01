package org.julclang.compiler;

import org.julclang.compiler.uplc.compact.CompactPhase;
import org.julclang.core.Program;

import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * ADR-079 I6 for a validator: the two results of the compact level are compiled apart, from where the entry points are
 * still untransformed, and the smaller is returned whole. Each has its own context, so its own diagnostics, rules,
 * provenance and report. {@link CompactPhase} makes the choice for every other artifact, whose results differ in nothing
 * but their UPLC.
 */
public final class CompactFork {

    private CompactFork() {
    }

    /**
     * The result of {@code compile}, or at the compact level the one of its two results that I6 chooses. A source-map build
     * is {@code PV11_SAFE}'s.
     *
     * @param program  the program of a result
     * @param reported a result with its report
     */
    public static <T> T choose(CompilationContext context, Function<CompilationContext, T> compile,
                               Function<T, Program> program, BiFunction<T, CompactReport, T> reported) {
        if (!context.optimizationLevel().pv11CompactRulesEnabled() || context.isSourceMapEnabled()) {
            return compile.apply(context);
        }
        var safeContext = context.compactCandidate(CompactCandidate.SAFE);
        T safe;
        try {
            safe = compile.apply(safeContext);
        } catch (RuntimeException e) {
            context.adopt(safeContext);
            throw e;
        }
        var ineligible = CompactPhase.ineligible(program.apply(safe), context);
        if (ineligible.isPresent()) {
            return chosen(context, safeContext, safe, CompactPhase.notRewritten(program.apply(safe), ineligible.get()), reported);
        }
        var compactContext = context.compactCandidate(CompactCandidate.COMPACT);
        T compact = compile.apply(compactContext);
        var report = CompactPhase.compare(program.apply(safe), program.apply(compact),
                compactContext.compactReport().steps(), context);
        return report.emitted() == CompactReport.Emitted.COMPACT
                ? chosen(context, compactContext, compact, report, reported) : chosen(context, safeContext, safe, report, reported);
    }

    private static <T> T chosen(CompilationContext context, CompilationContext candidate, T result, CompactReport report,
                                BiFunction<T, CompactReport, T> reported) {
        context.adopt(candidate);
        context.recordCompactReport(report);
        return reported.apply(result, report);
    }
}

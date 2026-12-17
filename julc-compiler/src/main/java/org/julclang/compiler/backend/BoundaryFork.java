package org.julclang.compiler.backend;

import org.julclang.compiler.CompactReport;
import org.julclang.compiler.CompilationContext;
import org.julclang.compiler.CompilerTarget;
import org.julclang.vm.ProtocolCapability;
import org.julclang.core.source.SourceLocation;
import org.julclang.compiler.debug.PirDebugProvenance;
import org.julclang.compiler.pir.PirTerm;
import org.julclang.compiler.uplc.UplcOptimizer;
import org.julclang.compiler.uplc.compact.CompactPhase;
import org.julclang.core.flat.UplcFlatEncoder;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * I6's fork for ADR-079 D3 (M4a): a validator whose datum or redeemer is checked is lowered twice, as assembled and with
 * each check in D3's form, and the complete result of the smaller is returned.
 * <p>
 * The frontend ran once: its attribution, lowering and lookups are common to both, and only the checks differ
 * ({@link org.julclang.compiler.codegen.BoundaryForms}). Each candidate lowers into a {@linkplain
 * CompilationContext#candidate() context of its own}, and only the chosen one's rules, report, diagnostics and log lines
 * reach the compilation.
 * <p>
 * The candidates, in the order a tie goes: {@code PV11_SAFE}'s program and the compact rules' (the first lowering, which
 * chooses between those two itself), then the rules with D3. The first's O16 and O17 selections are given to the D3
 * candidate, whose O17 shares exactly the values of it that its census still finds there (I5). The D3 candidate is taken
 * only if the compact rules applied to it, if O16 and O17 report that they shared as given, and if it is smaller. A candidate that
 * cannot be built, because a check is no longer where it was built, is not one; an error while lowering it is an error of
 * the compilation.
 */
public final class BoundaryFork {

    private BoundaryFork() {
    }

    /** {@code term} lowered as {@link PirBackend#lower} does, with I6's choice where the compact rules apply. */
    public static PirBackend.Result lower(PirTerm term, CompilationContext context, Map<PirTerm, SourceLocation> positions,
                                          PirDebugProvenance provenance, PirBackend.Bindings bindings) {
        var recorded = context.boundaryForms();
        var forms = recorded == null ? null : recorded.drain();
        // A lowering that records debug provenance writes into it: it is never forked (a source-map build is not either).
        // D3's form reads constructor fields by list case, which the PV11 target lowers (UplcGenerator).
        if (forms == null || forms.isEmpty() || provenance != null || !context.target().equals(CompilerTarget.PLUTUS_V3_PV11)
                || !context.supports(ProtocolCapability.CASE_ON_BUILTIN_CONSTANTS)) {
            return PirBackend.lower(term, context, positions, true, provenance, bindings);
        }
        var first = context.candidate();
        var safe = PirBackend.lower(term, first, positions, true, provenance, bindings);
        var safeReport = safe.compactReport();
        // An ineligible PV11_SAFE result is emitted whatever the others are (ADR-079's eligible program, per candidate),
        // before any of D3's forms is built.
        boolean safeIneligible = safeReport == null || safeReport.safe() == null
                || safeReport.emitted() == CompactReport.Emitted.PV11_SAFE && !CompactPhase.eligible(safe.program(), first);
        if (safeIneligible) {
            context.adopt(first);
            return safe;
        }
        // The names the backend knows a binding by: no binder of D3 takes one (ADR-060; BoundaryForms.inFunctionForm).
        var reserved = new HashSet<String>(bindings.methods());
        reserved.addAll(bindings.fields());
        reserved.addAll(bindings.handlers().names());
        var functions = forms.inFunctionForm(term, reserved);
        if (functions.isEmpty()) {
            context.adopt(first);
            return safe;
        }
        // The frontend's binder check (ADR-060 I13) reads its provenance by identity, which holds for the program as assembled
        // and is checked there, by the caller, before this. It is not run again on D3's program, whose new terms have no provenance. The candidate differs from it only inside the checks, which BoundaryForms requires to bind
        // only generated names and to read nothing the check they replace did not; G2's check of every binder runs in both.
        var second = context.candidate();
        // I5: O16 and O17 share in D3's program what they shared in the first, O17 each value of it that still occurs there
        // whatever its count, and nothing else (ADR-079 M4b: the safe candidate's selection given to D3's).
        second.giveSharedSelections(first.sharedSelections());
        var d3 = PirBackend.lower(functions.get(), second, positions, true, provenance, bindings);
        var d3Report = d3.compactReport();
        // The rules with D3: what the compact phase returned for D3's program, its rules applied or, if they did not make it
        // smaller, not; eligible, sharing in O16 and O17 what the first did (I5), and smaller than the first's result.
        boolean chosen = d3Report != null && d3Report.safe() != null && CompactPhase.eligible(d3.program(), second)
                && sharesAsTheFirst(first.sharedSelections(), second.sharedSelections(), second.givenPresent())
                && size(d3) < size(safe);
        if (!chosen) {
            // D11: the D3 candidate was compared, so its size is reported beside the first's; nothing else of it is.
            var compared = d3Report == null || d3Report.safe() == null ? null
                    : d3Report.emitted() == CompactReport.Emitted.COMPACT ? d3Report.compact() : d3Report.safe();
            if (compared == null) {
                context.adopt(first);
                return safe;
            }
            var report = safeReport.withD3Compared(compared);
            first.recordCompactReport(report);
            context.adopt(first);
            var result = new PirBackend.Result(safe.program(), safe.pir(), safe.sourceMap(), safe.debug(), report);
            if (context.compactReport() != result.compactReport()) throw new IllegalStateException("the report adopted is another candidate's");
            return result;
        }
        // D11: the emitted program against PV11_SAFE's, D3's step first, and the rules' size without D3.
        boolean rules = d3Report.emitted() == CompactReport.Emitted.COMPACT;
        var steps = new ArrayList<CompactReport.Step>();
        steps.add(new CompactReport.Step(CompactPhase.BOUNDARY_FUNCTIONS_RULE, forms.sites(term), d3Report.safe().flatBytes()));
        if (rules) steps.addAll(d3Report.steps());
        var emitted = rules ? d3Report.compact() : d3Report.safe();
        var report = new CompactReport(CompactReport.Emitted.COMPACT, null, safeReport.safe(), emitted, steps, safeReport.compact(), emitted);
        second.recordCompactReport(report);
        context.adopt(second);
        var result = new PirBackend.Result(d3.program(), d3.pir(), d3.sourceMap(), d3.debug(), report);
        if (context.compactReport() != result.compactReport()) throw new IllegalStateException("the report adopted is another candidate's");
        return result;
    }

    /**
     * I5, checked on what O16 and O17 report at their own stage, before any compact rule: O16 shared in D3's program what it
     * shared in the first; O17 found, by its census of D3's program, which of the first's values occur there, and shared
     * exactly those. Without that census (an open program), there is no evidence, and the first is kept.
     * <p>
     * What this proves and what it does not. For O16 the two reports come from two runs of the pass and are compared: a
     * method that no longer qualifies in D3's program, or a sharing that ends early, is seen here. For O17 both lists
     * come from the one run of {@code ClosedValueSharing.shareGiven}, which filters its census by what it is given and
     * shares what is left: they are equal by construction, so this half only notices that the pass ran with a census
     * (a closed program) and was wired as given. That it shares exactly the given values that occur is that pass's own
     * property, pinned by {@code ClosedValueSharingTest.aGivenSelectionIsSharedExactly}.
     */
    static boolean sharesAsTheFirst(Map<String, List<String>> was, Map<String, List<String>> is, Map<String, List<String>> present) {
        String o16 = UplcOptimizer.SHARED_HANDLER_BINDINGS_RULE;
        String o17 = UplcOptimizer.SHARED_CLOSED_VALUES_RULE;
        if (!Objects.equals(was.get(o16), is.get(o16))) return false;
        if (!was.containsKey(o17)) return !is.containsKey(o17);
        var found = present.get(o17);
        if (found == null || !is.containsKey(o17)) return false;
        return was.get(o17).containsAll(found) && is.get(o17).equals(found);
    }

    /** {@link #lower} of a program that comes with no bindings and no positions, as a linked one does. */
    public static PirBackend.Result lower(PirTerm term, CompilationContext context) {
        return lower(term, context, null, null, PirBackend.Bindings.NONE);
    }

    private static int size(PirBackend.Result result) {
        return UplcFlatEncoder.encodeProgram(result.program()).length;
    }
}

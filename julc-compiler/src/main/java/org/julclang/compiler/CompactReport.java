package org.julclang.compiler;

import java.util.List;
import java.util.Objects;

/**
 * What the script-size rules of ADR-079 did to one compilation (D11). It is beside {@link OptimizationReport}, whose rules
 * are those of {@code PV11_SAFE}'s result, from which the compact one is made.
 *
 * @param emitted    which of the two results the compilation returned
 * @param ineligible why a result is not a program the ledger's deserializer is known to accept, or null: no rule applies to
 *                   such a program, and such a result is not returned in place of {@code PV11_SAFE}'s
 * @param safe       the size of {@code PV11_SAFE}'s result, or null for one that is ineligible because a constant of it is
 *                   nested too deeply, or is too large, for JuLC to encode: that is a limit of JuLC, not of the ledger
 * @param compact    the size of the rules' result, or {@code safe} if none was built; null as {@code safe} can be
 * @param steps      the rules that changed the program, in the order they did; D3 first where its candidate is emitted
 * @param withoutD3  where D3's candidate is emitted (ADR-079 I6), the size of the result without D3; null otherwise
 */
public record CompactReport(Emitted emitted, String ineligible, Size safe, Size compact, List<Step> steps, Size withoutD3) {

    /** The result a compilation returns: the smaller, and {@code PV11_SAFE}'s on a tie. */
    public enum Emitted { PV11_SAFE, COMPACT }

    /** A program's FLAT bytes and its number of term nodes. */
    public record Size(int flatBytes, int nodes) {
    }

    /**
     * One walk of one rule.
     *
     * @param rule      the rule's stable identity
     * @param sites     where the rule applied, as pre-order node numbers in the program the walk read, in that order
     * @param flatBytes the program's FLAT bytes after the walk
     */
    public record Step(String rule, List<Integer> sites, int flatBytes) {
        public Step {
            Objects.requireNonNull(rule, "rule");
            sites = List.copyOf(sites);
        }
    }

    /** A report in which D3's candidate is not emitted. */
    public CompactReport(Emitted emitted, String ineligible, Size safe, Size compact, List<Step> steps) {
        this(emitted, ineligible, safe, compact, steps, null);
    }

    public CompactReport {
        Objects.requireNonNull(emitted, "emitted");
        if (ineligible == null || emitted == Emitted.COMPACT) {
            Objects.requireNonNull(safe, "safe");
            Objects.requireNonNull(compact, "compact");
        }
        steps = List.copyOf(steps);
    }
}

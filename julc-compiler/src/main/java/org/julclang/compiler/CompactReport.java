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
 * @param safe       the size of {@code PV11_SAFE}'s result
 * @param compact    the size of the rules' result, or {@code PV11_SAFE}'s if none was built
 * @param steps      the rules that changed the program, in the order they did
 */
public record CompactReport(Emitted emitted, String ineligible, Size safe, Size compact, List<Step> steps) {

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

    public CompactReport {
        Objects.requireNonNull(emitted, "emitted");
        Objects.requireNonNull(safe, "safe");
        Objects.requireNonNull(compact, "compact");
        steps = List.copyOf(steps);
    }
}

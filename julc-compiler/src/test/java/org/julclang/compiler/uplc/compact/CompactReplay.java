package org.julclang.compiler.uplc.compact;

import org.julclang.core.Term;

import java.util.Set;

/**
 * ADR-079's inverse oracle (V1), run forwards: the sites a rule reports, replayed on the program it read with the textbook
 * operations of {@link TestTerms}. A rule's output must be the replay's, up to names, so it did what it reports, where it
 * reports it, and nothing else.
 */
final class CompactReplay {

    private CompactReplay() {
    }

    /** {@code program} with the lets at {@code sites}, pre-order numbers, replaced by their substitution. */
    static Term inline(Term program, Set<Integer> sites) {
        return inline(program, sites, new int[1]);
    }

    private static Term inline(Term term, Set<Integer> sites, int[] number) {
        int here = number[0]++;
        var rebuilt = TestTerms.mapChildren(term, child -> inline(child, sites, number));
        if (!sites.contains(here)) return rebuilt;
        if (!(rebuilt instanceof Term.Apply(Term.Lam(_, var body), var value))) throw new AssertionError("no let at " + here);
        return TestTerms.substitute(body, value);
    }
}

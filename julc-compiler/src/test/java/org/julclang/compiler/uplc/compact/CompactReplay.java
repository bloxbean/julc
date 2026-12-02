package org.julclang.compiler.uplc.compact;

import org.julclang.core.Term;

import java.util.List;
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

    /** D7's bindings undone, each of them first held to what the rule promises of it. */
    static final class Units {
        int count;

        Term expand(Term term, List<CompactDefinitions.Alias> scope) {
            if (term instanceof Term.Apply(Term.Lam(var name, var body), var value)) {
                if (!name.equals("#unit")) {
                    var inner = expand(body, CompactDefinitions.push(scope, CompactDefinitions.alias(value)));
                    return Term.apply(Term.lam(name, inner), expand(value, scope));
                }
                count++;
                var within = CompactDefinitions.push(scope, null);
                if (!CompactDefinitions.unit(value, scope)) throw new AssertionError("no unit: " + value);
                // What is bound after it at the same scope is put back first: it comes later in what the rule read too.
                var inner = expand(body, within);
                if (TestTerms.uses(inner) < 2) throw new AssertionError("read less than twice: " + value + " in " + inner);
                if (!CompactDefinitions.leads(1, inner, within)) throw new AssertionError("does not lead: " + value + " in " + inner);
                return TestTerms.substitute(inner, value);
            }
            return term instanceof Term.Lam(var name, var body) ? Term.lam(name, expand(body, CompactDefinitions.push(scope, null)))
                    : TestTerms.mapChildren(term, child -> expand(child, scope));
        }
    }

    /** {@code term} with each alias written out where it is read. */
    static Term withoutAliases(Term term) {
        return withoutAliases(term, List.of());
    }

    private static Term withoutAliases(Term term, List<CompactDefinitions.Alias> scope) {
        return switch (term) {
            case Term.Var(var name) when scope.get(scope.size() - name.index()) != null -> {
                var alias = scope.get(scope.size() - name.index());
                Term written = Term.builtin(alias.fun());
                for (int i = 0; i < alias.forces(); i++) written = Term.force(written);
                yield written;
            }
            case Term.Apply(Term.Lam(var name, var body), var value) -> Term.apply(Term.lam(name,
                    withoutAliases(body, CompactDefinitions.push(scope, CompactDefinitions.alias(value)))), withoutAliases(value, scope));
            case Term.Lam(var name, var body) -> Term.lam(name, withoutAliases(body, CompactDefinitions.push(scope, null)));
            default -> TestTerms.mapChildren(term, child -> withoutAliases(child, scope));
        };
    }

    private static Term inline(Term term, Set<Integer> sites, int[] number) {
        int here = number[0]++;
        var rebuilt = TestTerms.mapChildren(term, child -> inline(child, sites, number));
        if (!sites.contains(here)) return rebuilt;
        if (!(rebuilt instanceof Term.Apply(Term.Lam(_, var body), var value))) throw new AssertionError("no let at " + here);
        return TestTerms.substitute(body, value);
    }
}

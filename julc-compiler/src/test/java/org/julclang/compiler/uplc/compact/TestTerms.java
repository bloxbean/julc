package org.julclang.compiler.uplc.compact;

import org.julclang.core.NamedDeBruijn;
import org.julclang.core.Term;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiFunction;

/**
 * The textbook operations on de Bruijn terms, for the tests of ADR-079's rules. They are recursive, and share nothing with
 * the rules or the optimizer, so that a test built on them is a second opinion.
 */
final class TestTerms {

    /** {@code \f. (\x. f (\v. x x v)) (\x. f (\v. x x v))}, as the generator writes it for every recursive binding. */
    static final Term Z = z();

    private TestTerms() {
    }

    private static Term z() {
        Term branch = Term.lam("x", Term.apply(Term.var(2), Term.lam("v",
                Term.apply(Term.apply(Term.var(2), Term.var(2)), Term.var(1)))));
        return Term.lam("f", Term.apply(branch, branch));
    }

    /** {@code term} with each variable, seen at its depth of lambdas, replaced by {@code variable}. */
    static Term mapVariables(Term term, int depth, BiFunction<Term.Var, Integer, Term> variable) {
        return switch (term) {
            case Term.Var var -> variable.apply(var, depth);
            case Term.Lam(var name, var body) -> Term.lam(name, mapVariables(body, depth + 1, variable));
            default -> mapChildren(term, child -> mapVariables(child, depth, variable));
        };
    }

    /** {@code term} with {@code map} applied to each child that is not a variable's or a lambda's. */
    static Term mapChildren(Term term, java.util.function.UnaryOperator<Term> map) {
        return switch (term) {
            case Term.Lam(var name, var body) -> Term.lam(name, map.apply(body));
            case Term.Apply(var function, var argument) -> Term.apply(map.apply(function), map.apply(argument));
            case Term.Force(var inner) -> Term.force(map.apply(inner));
            case Term.Delay(var inner) -> Term.delay(map.apply(inner));
            case Term.Constr(var tag, var fields) -> new Term.Constr(tag, fields.stream().map(map).toList());
            case Term.Case(var scrutinee, var branches) ->
                    new Term.Case(map.apply(scrutinee), branches.stream().map(map).toList());
            case Term.Var _, Term.Const _, Term.Builtin _, Term.Error _ -> term;
        };
    }

    /** {@code term} under {@code by} more lambdas. */
    static Term shift(Term term, int by) {
        return mapVariables(term, 0, (variable, depth) -> variable.name().index() <= depth ? variable
                : new Term.Var(new NamedDeBruijn(variable.name().name(), variable.name().index() + by)));
    }

    /** {@code body[x := value]}, where {@code x} is the variable 1 of {@code body} and its lambda goes. */
    static Term substitute(Term body, Term value) {
        return mapVariables(body, 0, (variable, depth) -> {
            int index = variable.name().index();
            if (index <= depth) return variable;
            return index == depth + 1 ? shift(value, depth) : Term.var(index - 1);
        });
    }

    /** How often the variable 1 of {@code body} occurs in it. */
    static int uses(Term body) {
        var uses = new int[1];
        mapVariables(body, 0, (variable, depth) -> {
            if (variable.name().index() == depth + 1) uses[0]++;
            return variable;
        });
        return uses[0];
    }

    /** How many nodes {@code term} has. */
    static int nodes(Term term) {
        var count = new int[] {1};
        mapChildren(term, child -> {
            count[0] += nodes(child);
            return child;
        });
        return count[0];
    }

    static boolean closed(Term term) {
        var open = new boolean[1];
        mapVariables(term, 0, (variable, depth) -> {
            if (variable.name().index() > depth || variable.name().index() < 1) open[0] = true;
            return variable;
        });
        return !open[0];
    }

    static List<Term> children(Term term) {
        return switch (term) {
            case Term.Lam(_, var body) -> List.of(body);
            case Term.Apply(var function, var argument) -> List.of(function, argument);
            case Term.Force(var inner) -> List.of(inner);
            case Term.Delay(var inner) -> List.of(inner);
            case Term.Constr(_, var fields) -> fields;
            case Term.Case(var scrutinee, var branches) -> {
                var children = new ArrayList<Term>();
                children.add(scrutinee);
                children.addAll(branches);
                yield children;
            }
            case Term.Var _, Term.Const _, Term.Builtin _, Term.Error _ -> List.of();
        };
    }
}

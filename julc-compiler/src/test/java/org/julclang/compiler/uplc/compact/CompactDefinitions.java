package org.julclang.compiler.uplc.compact;

import org.julclang.core.BuiltinSemantics;
import org.julclang.core.DefaultFun;
import org.julclang.core.Term;

import java.util.ArrayList;
import java.util.List;

/**
 * ADR-079's definitions, written as the ADR writes them: recursive, on de Bruijn terms, with an environment of what each
 * variable is an alias of. They are what the rules' linear walks over named terms are checked against, and share nothing with
 * them.
 */
final class CompactDefinitions {

    /** {@code force^forces (builtin fun)}. */
    record Alias(DefaultFun fun, int forces) {
    }

    private CompactDefinitions() {
    }

    /** The builtin, with its forces, that {@code term} is: written out, or through a variable bound to one by a let. */
    static Alias builtin(Term term, List<Alias> scope) {
        int forces = 0;
        while (term instanceof Term.Force(var inner)) {
            forces++;
            term = inner;
        }
        if (term instanceof Term.Builtin(var fun)) return new Alias(fun, forces);
        if (term instanceof Term.Var(var name) && scope.get(scope.size() - name.index()) != null) {
            var alias = scope.get(scope.size() - name.index());
            return new Alias(alias.fun(), alias.forces() + forces);
        }
        return null;
    }

    /** What a let of {@code value} makes its variable an alias of: a variable is none of another. */
    static Alias alias(Term value) {
        int forces = 0;
        while (value instanceof Term.Force(var inner)) {
            forces++;
            value = inner;
        }
        return value instanceof Term.Builtin(var fun) ? new Alias(fun, forces) : null;
    }

    static boolean trivial(Term term, List<Alias> scope) {
        return switch (term) {
            case Term.Var _, Term.Const _, Term.Lam _, Term.Delay _ -> true;
            case Term.Constr(_, var fields) -> fields.stream().allMatch(field -> trivial(field, scope));
            case Term.Builtin _, Term.Force _ -> {
                var builtin = builtin(term, scope);
                yield builtin != null && builtin.forces() <= BuiltinSemantics.find(builtin.fun()).typeArity();
            }
            case Term.Apply _ -> {
                int arguments = 0;
                Term head = term;
                boolean all = true;
                while (head instanceof Term.Apply(var function, var argument)) {
                    all &= trivial(argument, scope);
                    arguments++;
                    head = function;
                }
                var builtin = builtin(head, scope);
                yield all && builtin != null && builtin.forces() == BuiltinSemantics.find(builtin.fun()).typeArity()
                        && arguments < BuiltinSemantics.find(builtin.fun()).valueArity();
            }
            case Term.Error _, Term.Case _ -> false;
        };
    }

    /** Whether the variable at {@code index} leads {@code term}. */
    static boolean leads(int index, Term term, List<Alias> scope) {
        return switch (term) {
            case Term.Var(var name) -> name.index() == index;
            case Term.Apply(Term.Lam(_, var body), var value) -> leads(index, value, scope)
                    || trivial(value, scope) && leads(index + 1, body, push(scope, alias(value)));
            case Term.Apply(var function, var argument) -> leads(index, function, scope)
                    || trivial(function, scope) && leads(index, argument, scope);
            case Term.Force(var inner) -> leads(index, inner, scope);
            case Term.Case(var scrutinee, _) -> leads(index, scrutinee, scope);
            case Term.Constr(_, var fields) -> {
                for (var field : fields) {
                    if (leads(index, field, scope)) yield true;
                    if (!trivial(field, scope)) yield false;
                }
                yield false;
            }
            case Term.Lam _, Term.Delay _, Term.Const _, Term.Builtin _, Term.Error _ -> false;
        };
    }

    /** Whether {@code term} is a unit (D7): a call of exactly the forces and arguments its builtin takes, and it logs nothing. */
    static boolean unit(Term term, List<Alias> scope) {
        int arguments = 0;
        Term head = term;
        while (head instanceof Term.Apply(var function, var argument)) {
            if (!(argument instanceof Term.Var) && !(argument instanceof Term.Const) && !unit(argument, scope)) return false;
            arguments++;
            head = function;
        }
        var builtin = builtin(head, scope);
        return arguments > 0 && builtin != null && builtin.fun() != DefaultFun.Trace
                && builtin.forces() == BuiltinSemantics.find(builtin.fun()).typeArity()
                && arguments == BuiltinSemantics.find(builtin.fun()).valueArity();
    }

    static List<Alias> push(List<Alias> scope, Alias alias) {
        var inner = new ArrayList<>(scope);
        inner.add(alias);
        return inner;
    }
}

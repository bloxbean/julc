package org.julclang.compiler.uplc.compact;

import org.julclang.core.Constant;
import org.julclang.core.DefaultFun;
import org.julclang.core.NamedDeBruijn;
import org.julclang.core.Term;
import org.julclang.core.recursion.Trampoline;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * A closed UPLC term whose variables point at their binders, for the rules of ADR-079. A subterm can be moved without
 * shifting anything in it and without capture, and two variables are the same one exactly when they have the same
 * {@link Binder}. Every binder has one {@link Lam}: a rule that would repeat a subterm with binders must not.
 * <p>
 * Nodes are compared and looked up by identity. The records' own equality and text recurse, and nothing uses them.
 */
sealed interface Node {

    /** A lambda's variable; its name is for printing only. */
    final class Binder {
        final String name;

        Binder(String name) {
            this.name = name;
        }
    }

    record Var(Binder binder) implements Node {
    }

    record Lam(Binder binder, Node body) implements Node {
    }

    record Apply(Node function, Node argument) implements Node {
        /** The lambda of a {@code let}, {@code [(\x. body) value]}, or null if this is none. */
        Lam let() {
            return function instanceof Lam lam ? lam : null;
        }
    }

    record Force(Node inner) implements Node {
    }

    record Delay(Node inner) implements Node {
    }

    record Const(Constant value) implements Node {
    }

    record Builtin(DefaultFun fun) implements Node {
    }

    record Error() implements Node {
    }

    record Constr(long tag, List<Node> fields) implements Node {
    }

    record Case(Node scrutinee, List<Node> branches) implements Node {
    }

    /**
     * Whether {@code value} is {@code force^m (builtin b)}, written out: what a {@code let} makes its variable an alias of
     * (ADR-079). A variable of an alias is none, nor is a partial application.
     */
    static boolean makesAlias(Node value) {
        while (value instanceof Force(var inner)) value = inner;
        return value instanceof Builtin;
    }

    /** {@code term}, which must be closed, with its variables resolved. */
    static Node of(Term term) {
        return resolve(term, new ArrayList<>()).run();
    }

    private static Trampoline<Node> resolve(Term term, ArrayList<Binder> scope) {
        return Trampoline.defer(() -> switch (term) {
            case Term.Var(var name) -> Trampoline.done(new Var(scope.get(scope.size() - name.index())));
            case Term.Lam(var name, var body) -> {
                var binder = new Binder(name);
                scope.add(binder);
                yield resolve(body, scope).map(inner -> {
                    scope.removeLast();
                    return (Node) new Lam(binder, inner);
                });
            }
            case Term.Apply(var function, var argument) -> resolve(function, scope)
                    .then(f -> resolve(argument, scope).map(a -> (Node) new Apply(f, a)));
            case Term.Force(var inner) -> resolve(inner, scope).map(i -> (Node) new Force(i));
            case Term.Delay(var inner) -> resolve(inner, scope).map(i -> (Node) new Delay(i));
            case Term.Const(var value) -> Trampoline.done(new Const(value));
            case Term.Builtin(var fun) -> Trampoline.done(new Builtin(fun));
            case Term.Error _ -> Trampoline.done(new Error());
            case Term.Constr(var tag, var fields) -> Trampoline.each(fields, field -> resolve(field, scope))
                    .map(resolved -> (Node) new Constr(tag, resolved));
            case Term.Case(var scrutinee, var branches) -> resolve(scrutinee, scope)
                    .then(s -> Trampoline.each(branches, branch -> resolve(branch, scope)).map(b -> (Node) new Case(s, b)));
        });
    }

    /** {@code node} with de Bruijn indices. */
    static Term term(Node node) {
        return indexed(node, 0, new IdentityHashMap<>()).run();
    }

    private static Trampoline<Term> indexed(Node node, int depth, Map<Binder, Integer> levels) {
        return Trampoline.defer(() -> switch (node) {
            case Var(var binder) -> {
                var level = levels.get(binder);
                if (level == null || level < 0) throw new IllegalStateException("out-of-scope variable " + binder.name);
                yield Trampoline.done(new Term.Var(new NamedDeBruijn(binder.name, depth - level)));
            }
            case Lam(var binder, var body) -> {
                if (levels.put(binder, depth) != null) throw new IllegalStateException("a binder with two lambdas");
                yield indexed(body, depth + 1, levels).map(inner -> {
                    // Mark the declaration closed so a sibling cannot reuse it or read it.
                    levels.put(binder, -1);
                    return Term.lam(binder.name, inner);
                });
            }
            case Apply(var function, var argument) -> indexed(function, depth, levels)
                    .then(f -> indexed(argument, depth, levels).map(a -> Term.apply(f, a)));
            case Force(var inner) -> indexed(inner, depth, levels).map(Term::force);
            case Delay(var inner) -> indexed(inner, depth, levels).map(Term::delay);
            case Const(var value) -> Trampoline.done(Term.const_(value));
            case Builtin(var fun) -> Trampoline.done(Term.builtin(fun));
            case Error _ -> Trampoline.done(Term.error());
            case Constr(var tag, var fields) -> Trampoline.each(fields, field -> indexed(field, depth, levels))
                    .map(resolved -> (Term) new Term.Constr(tag, resolved));
            case Case(var scrutinee, var branches) -> indexed(scrutinee, depth, levels)
                    .then(s -> Trampoline.each(branches, branch -> indexed(branch, depth, levels))
                            .map(b -> (Term) new Term.Case(s, b)));
        });
    }
}

package org.julclang.compiler.uplc.compact;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Which variables lead the body they are bound in (ADR-079's <i>{@code t} leads {@code B}</i>, ADR-042's rule on UPLC): what
 * is evaluated between binding and reading them is trivial, and they are read whenever they are bound.
 * <p>
 * A child leads its parent if it is a function, an argument of a trivial function, the body of a {@code let} whose value is
 * trivial, the term of a {@code force}, the scrutinee of a {@code case}, or a field of a {@code constr} whose fields before
 * it are trivial. A term leads another if every child on the way does. So the program falls into regions, each joined by
 * leading children only, and a variable leads a body exactly when it stands in the region the body starts in.
 */
final class Leading {

    private Leading() {
    }

    /** The {@code let} binders of {@code program} with an occurrence that leads their body. */
    static Set<Node.Binder> of(Node program, Trivial trivial) {
        record Visit(Node node, int region) {
        }
        var leading = Collections.<Node.Binder>newSetFromMap(new IdentityHashMap<>());
        Map<Node.Binder, Integer> bodies = new IdentityHashMap<>();
        int regions = 0;
        var pending = new ArrayDeque<Visit>();
        pending.push(new Visit(program, regions++));
        while (!pending.isEmpty()) {
            var visit = pending.pop();
            int region = visit.region();
            switch (visit.node()) {
                case Node.Var(var binder) -> {
                    if (Integer.valueOf(region).equals(bodies.get(binder))) leading.add(binder);
                }
                case Node.Apply(Node.Lam(var binder, var body), var value) -> {
                    int inner = trivial.isTrivial(value) ? region : regions++;
                    bodies.put(binder, inner);
                    pending.push(new Visit(body, inner));
                    pending.push(new Visit(value, region));
                }
                case Node.Apply(var function, var argument) -> {
                    pending.push(new Visit(argument, trivial.isTrivial(function) ? region : regions++));
                    pending.push(new Visit(function, region));
                }
                case Node.Lam(_, var body) -> pending.push(new Visit(body, regions++));
                case Node.Delay(var inner) -> pending.push(new Visit(inner, regions++));
                case Node.Force(var inner) -> pending.push(new Visit(inner, region));
                case Node.Constr(_, var fields) -> {
                    boolean first = true;
                    for (var field : fields) {
                        pending.push(new Visit(field, first ? region : regions++));
                        first = first && trivial.isTrivial(field);
                    }
                }
                case Node.Case(var scrutinee, var branches) -> {
                    for (var branch : branches) pending.push(new Visit(branch, regions++));
                    pending.push(new Visit(scrutinee, region));
                }
                case Node.Const _, Node.Builtin _, Node.Error _ -> { }
            }
        }
        return leading;
    }
}

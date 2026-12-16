package org.julclang.compiler.uplc.compact;

import org.julclang.core.recursion.Trampoline;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/**
 * ADR-082. Specialize the generator's exact Z combinator at direct calls.
 * A signer scan still decodes and compares every element, even after a match.
 * No list operation, branch or argument is removed.
 */
final class DirectRecursion {
    static final String RULE = "pv11.direct-recursion.v1";

    private DirectRecursion() {}

    /** A literal Z or the right side of a let that binds Z, and all its direct step arguments. */
    private record Group(Node.Lam z, int expected, List<Node.Lam> steps) {}

    static CompactPhase.Walked run(Node root) {
        var reads = SingleUseInline.uses(root);
        var calls = new IdentityHashMap<Node.Binder, Integer>();
        var aliases = new IdentityHashMap<Node.Binder, Group>();
        var groups = new ArrayList<Group>();
        var pending = new ArrayDeque<Node>();
        pending.push(root);
        while (!pending.isEmpty()) {
            var node = pending.pop();
            SingleUseInline.pushChildren(pending, node);
            if (!(node instanceof Node.Apply(var fn, var arg))) continue;
            // Preorder visits the let before any occurrence of its binder.
            if (fn instanceof Node.Lam(var binder, _) && arg instanceof Node.Lam z && isZ(z)) {
                var group = new Group(z, reads.getOrDefault(binder, 0), new ArrayList<>());
                aliases.put(binder, group);
                groups.add(group);
            }
            if (fn instanceof Node.Var(var binder)) calls.merge(binder, 1, Integer::sum);
            if (!(arg instanceof Node.Lam step && step.body() instanceof Node.Lam)) continue;
            if (fn instanceof Node.Lam z && isZ(z)) {
                groups.add(new Group(z, 1, List.of(step)));
            } else if (fn instanceof Node.Var(var binder) && aliases.get(binder) instanceof Group group) {
                group.steps().add(step);
            }
        }

        var selected = Collections.newSetFromMap(new IdentityHashMap<Node.Lam, Boolean>());
        var self = Collections.newSetFromMap(new IdentityHashMap<Node.Binder, Boolean>());
        for (var group : groups) {
            if (group.steps().isEmpty() || group.steps().size() != group.expected()) continue;
            // No bare self, returned self, or self passed to a higher-order operation.
            if (!group.steps().stream().allMatch(step ->
                    calls.getOrDefault(step.binder(), 0).equals(reads.get(step.binder())))) continue;
            selected.add(group.z());
            for (var step : group.steps()) self.add(step.binder());
        }
        if (selected.isEmpty()) return new CompactPhase.Walked(root, List.of());

        var sites = new ArrayList<Integer>();
        pending.push(root);
        int number = 0;
        while (!pending.isEmpty()) {
            var node = pending.pop();
            if (selected.contains(node)) sites.add(number);
            SingleUseInline.pushChildren(pending, node);
            number++;
        }
        return new CompactPhase.Walked(replace(root, selected, self).run(), sites);
    }

    /** Applying either combinator to a step that immediately returns a lambda cannot run its body. */
    static boolean isLoopBuilder(Node node) {
        if (!(node instanceof Node.Lam lambda)) return false;
        return isZ(lambda) || lambda.body() instanceof Node.Apply(Node.Var(var f), Node.Var(var g))
                && f == lambda.binder() && g == f;
    }

    /** Both arms must read the same f and each must use its own x and v at the exact positions shown. */
    private static boolean isZ(Node.Lam lambda) {
        return lambda.body() instanceof Node.Apply(var left, var right)
                && arm(left, lambda.binder()) && arm(right, lambda.binder());
    }

    private static boolean arm(Node node, Node.Binder f) {
        return node instanceof Node.Lam(var x, Node.Apply(Node.Var(var fun), Node.Lam(var v,
                Node.Apply(Node.Apply(Node.Var(var l), Node.Var(var r)), Node.Var(var a)))))
                && fun == f && l == x && r == x && a == v;
    }

    private static Node twice(Node.Binder binder) {
        return new Node.Apply(new Node.Var(binder), new Node.Var(binder));
    }

    private static Trampoline<Node> replace(Node node, Set<Node.Lam> selected, Set<Node.Binder> self) {
        return Trampoline.defer(() -> switch (node) {
            case Node.Lam(var f, _) when selected.contains(node) -> Trampoline.done(new Node.Lam(f, twice(f)));
            // The step starts with a second lambda. Self-application obtains that lambda
            // without running its body, so the argument still runs before every effect.
            case Node.Var(var x) when self.contains(x) -> Trampoline.done(twice(x));
            case Node.Lam(var x, var body) -> replace(body, selected, self).map(b -> new Node.Lam(x, b));
            case Node.Apply(var fn, var arg) -> replace(fn, selected, self)
                    .then(f -> replace(arg, selected, self).map(a -> (Node) new Node.Apply(f, a)));
            case Node.Force(var inner) -> replace(inner, selected, self).map(Node.Force::new);
            case Node.Delay(var inner) -> replace(inner, selected, self).map(Node.Delay::new);
            case Node.Constr(var tag, var fields) -> Trampoline.each(fields, n -> replace(n, selected, self))
                    .map(children -> new Node.Constr(tag, children));
            case Node.Case(var scrutinee, var branches) -> replace(scrutinee, selected, self)
                    .then(s -> Trampoline.each(branches, n -> replace(n, selected, self))
                            .map(children -> (Node) new Node.Case(s, children)));
            case Node.Var _, Node.Const _, Node.Builtin _, Node.Error _ -> Trampoline.done(node);
        });
    }
}

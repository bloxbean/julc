package org.julclang.compiler.uplc.compact;

import org.julclang.core.recursion.Trampoline;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * ADR-079 D5: a binding {@code [(\x. B) V]} that is read once, or that costs nothing to read, is replaced by what it binds.
 * It is five {@linkplain Walk walks}, each over counts taken after the one before: counts taken once, for all of them, could
 * let a value be inlined that an earlier walk has just made a value read twice.
 * <p>
 * Each walk chooses its bindings on the program it reads and replaces them together. <b>Together is as good as one by
 * one.</b> Inlining one chosen binding changes another's choice in no case that matters: its variable is read as often as
 * before, since the value moves and is not copied (a copied value is a variable, and every walk but its own runs on new
 * counts). For {@link Walk#LEADING}, let {@code x} lead its body {@code B} and {@code y} lead its body {@code C}. If
 * {@code y} is bound outside, the path from {@code C} to {@code y} either passes through {@code V}, which now stands where
 * {@code x} led, or through {@code B}, and then {@code V} was trivial, or {@code y} would not have led past it; either way
 * {@code y} still leads. If {@code y} is bound inside {@code B} and {@code C} reads {@code x} before {@code y}, then
 * {@code x} led past {@code y}'s binding, so the value of {@code y} is trivial, and evaluating a trivial term later changes
 * nothing.
 */
final class SingleUseInline {

    /** ADR-079's identity of the rule. */
    static final String RULE = "pv11.o20.single-use-inline";

    static final String LOOP_INPUT_RULE = "pv11.loop-input.v1";

    /** The walks, in the order they run. */
    enum Walk {
        /**
         * D5a: {@code V} is a lambda or a delay, read once, anywhere. Reading {@code x} was one step and evaluating {@code V}
         * is one, however often it happens.
         */
        FUNCTION,
        /** D5c: {@code V} is a variable, read any number of times. */
        VARIABLE,
        /** D5c: {@code V} is a constant or an unforced builtin, read once. */
        CONSTANT,
        /**
         * D5b: {@code x} is read once, and leads {@code B}: nothing but trivial terms is evaluated between binding it and
         * reading it, and it is read whenever it is bound. The same steps run in the same order.
         */
        LEADING,
        /** {@code x} is not read and {@code V} is trivial, so evaluating it cannot fail, trace or run forever. */
        UNUSED
    }

    private SingleUseInline() {
    }

    static CompactPhase.Walked run(Walk walk, Node program) {
        var choice = choose(walk, program);
        if (choice.sites().isEmpty()) return new CompactPhase.Walked(program, List.of());
        return new CompactPhase.Walked(replace(program, choice.bindings(), new IdentityHashMap<>()).run(), choice.sites());
    }

    /**
     * ADR-082. A map lookup often binds the unwrapped list just to pass it to a loop.
     * Move that strict argument past construction of a known closure, never past a loop iteration.
     */
    static CompactPhase.Walked loopInputs(Node program) {
        var uses = uses(program);
        var builders = Collections.newSetFromMap(new IdentityHashMap<Node.Binder, Boolean>());
        var chosen = Collections.newSetFromMap(new IdentityHashMap<Node.Apply, Boolean>());
        var sites = new ArrayList<Integer>();
        var pending = new ArrayDeque<Node>();
        pending.push(program);
        int number = 0;
        while (!pending.isEmpty()) {
            var node = pending.pop();
            if (node instanceof Node.Apply apply && apply.let() != null) {
                var binder = apply.let().binder();
                if (DirectRecursion.isLoopBuilder(apply.argument())) builders.add(binder);
                if (uses.getOrDefault(binder, 0) == 1
                        && apply.let().body() instanceof Node.Apply(
                                Node.Apply(var builder, Node.Lam(_, Node.Lam _)), Node.Var(var input))
                        && input == binder && (DirectRecursion.isLoopBuilder(builder)
                                || builder instanceof Node.Var(var ref) && builders.contains(ref))) {
                    chosen.add(apply);
                    sites.add(number);
                }
            }
            pushChildren(pending, node);
            number++;
        }
        if (sites.isEmpty()) return new CompactPhase.Walked(program, List.of());
        return new CompactPhase.Walked(replace(program, chosen, new IdentityHashMap<>()).run(), sites);
    }

    /** The bindings a walk replaces, and their numbers in pre-order. */
    private record Choice(Set<Node.Apply> bindings, List<Integer> sites) {
    }

    private static Choice choose(Walk walk, Node program) {
        var uses = uses(program);
        var trivial = walk == Walk.LEADING || walk == Walk.UNUSED ? Trivial.of(program) : null;
        var leading = walk == Walk.LEADING ? Leading.of(program, trivial) : null;
        var choice = new Choice(Collections.newSetFromMap(new IdentityHashMap<>()), new ArrayList<>());
        int number = 0;
        var pending = new ArrayDeque<Node>();
        pending.push(program);
        while (!pending.isEmpty()) {
            var node = pending.pop();
            if (node instanceof Node.Apply apply && apply.let() != null) {
                int reads = uses.getOrDefault(apply.let().binder(), 0);
                var value = apply.argument();
                boolean replaced = switch (walk) {
                    case FUNCTION -> reads == 1 && (value instanceof Node.Lam || value instanceof Node.Delay);
                    case VARIABLE -> value instanceof Node.Var;
                    case CONSTANT -> reads == 1 && (value instanceof Node.Const || value instanceof Node.Builtin);
                    case LEADING -> reads == 1 && leading.contains(apply.let().binder());
                    case UNUSED -> reads == 0 && trivial.isTrivial(value);
                };
                if (replaced) {
                    choice.bindings().add(apply);
                    choice.sites().add(number);
                }
            }
            number++;
            pushChildren(pending, node);
        }
        return choice;
    }

    /**
     * {@code node} with each chosen binding's value where its variable stands; one that is not read is dropped with its
     * value. A value is rewritten once, before the body it is bound in, so only a variable can come to stand in two places.
     */
    private static Trampoline<Node> replace(Node node, Set<Node.Apply> chosen, Map<Node.Binder, Node> values) {
        return Trampoline.defer(() -> switch (node) {
            case Node.Var(var binder) -> Trampoline.done(values.getOrDefault(binder, node));
            case Node.Apply apply when chosen.contains(apply) -> replace(apply.argument(), chosen, values).then(value -> {
                values.put(apply.let().binder(), value);
                return replace(apply.let().body(), chosen, values);
            });
            case Node.Apply(var function, var argument) -> replace(function, chosen, values)
                    .then(f -> replace(argument, chosen, values).map(a -> (Node) new Node.Apply(f, a)));
            case Node.Lam(var binder, var body) -> replace(body, chosen, values).map(b -> (Node) new Node.Lam(binder, b));
            case Node.Force(var inner) -> replace(inner, chosen, values).map(i -> (Node) new Node.Force(i));
            case Node.Delay(var inner) -> replace(inner, chosen, values).map(i -> (Node) new Node.Delay(i));
            case Node.Constr(var tag, var fields) -> Trampoline.each(fields, field -> replace(field, chosen, values))
                    .map(f -> (Node) new Node.Constr(tag, f));
            case Node.Case(var scrutinee, var branches) -> replace(scrutinee, chosen, values)
                    .then(s -> Trampoline.each(branches, branch -> replace(branch, chosen, values))
                            .map(b -> (Node) new Node.Case(s, b)));
            case Node.Const _, Node.Builtin _, Node.Error _ -> Trampoline.done(node);
        });
    }

    static Map<Node.Binder, Integer> uses(Node program) {
        var uses = new IdentityHashMap<Node.Binder, Integer>();
        var pending = new ArrayDeque<Node>();
        pending.push(program);
        while (!pending.isEmpty()) {
            var node = pending.pop();
            if (node instanceof Node.Var(var binder)) uses.merge(binder, 1, Integer::sum);
            else pushChildren(pending, node);
        }
        return uses;
    }

    /** Pushes the children so that they pop in evaluation order: a pre-order walk. */
    static void pushChildren(ArrayDeque<Node> pending, Node node) {
        switch (node) {
            case Node.Lam(_, var body) -> pending.push(body);
            case Node.Apply(var function, var argument) -> {
                pending.push(argument);
                pending.push(function);
            }
            case Node.Force(var inner) -> pending.push(inner);
            case Node.Delay(var inner) -> pending.push(inner);
            case Node.Constr(_, var fields) -> {
                for (int i = fields.size() - 1; i >= 0; i--) pending.push(fields.get(i));
            }
            case Node.Case(var scrutinee, var branches) -> {
                for (int i = branches.size() - 1; i >= 0; i--) pending.push(branches.get(i));
                pending.push(scrutinee);
            }
            case Node.Var _, Node.Const _, Node.Builtin _, Node.Error _ -> { }
        }
    }
}

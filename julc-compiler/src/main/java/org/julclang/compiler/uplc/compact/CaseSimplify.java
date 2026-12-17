package org.julclang.compiler.uplc.compact;

import org.julclang.compiler.uplc.BooleanProof;
import org.julclang.core.BuiltinSemantics;
import org.julclang.core.Constant;
import org.julclang.core.DefaultFun;
import org.julclang.core.recursion.Trampoline;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * ADR-079 D6: conditionals over literals and over other conditionals, failures, and the bindings that hide them. One
 * bottom-up walk applies the rows of D6's table, each where the term alone proves it:
 * <ul>
 *   <li>{@code case True A B} is {@code B}, and {@code case False A B} is {@code A};</li>
 *   <li>{@code case c False True} is {@code c}, if {@code c} is proven Boolean;</li>
 *   <li>{@code case (case c X Y) A B}, with {@code X} and {@code Y} the two Boolean constants, is {@code case c} of {@code A}
 *       and {@code B} in the order {@code X} and {@code Y} select them, if {@code c} is proven Boolean;</li>
 *   <li>{@code case (case c X M) A B} is {@code case c A' (case M A B)}, if {@code c} is proven Boolean and the branch
 *       {@code A'} that the Boolean constant {@code X} selects is {@code error} or a Boolean constant, and its mirror;</li>
 *   <li>a {@code let} in the scrutinee of a {@code case}, or in the function of an application, moves out of it;</li>
 *   <li>{@code case (error) …}, {@code [(error) t]}, {@code force (error)}, and {@code [t (error)]} with {@code t} trivial,
 *       are {@code error};</li>
 *   <li>{@code force (delay M)} is {@code M}.</li>
 * </ul>
 * <b>Why a proof.</b> At PV11 a {@code case} with two branches takes a list too. If {@code c} were a non-empty one,
 * {@code case c False True} would apply {@code False} to its head and tail and fail, and {@code case c A B} would apply
 * {@code A}, which can succeed. A Boolean is proven from the term: a Boolean constant; a saturated, exactly forced builtin
 * whose result is Boolean; a {@code case} of two branches that are both proven; a {@code let} whose body is. A proven term
 * still can fail, and then so does what replaces the {@code case} on it, at the same step.
 * <p>
 * A subterm is moved and not copied, but for {@code error} and Boolean constants, which have no binders. A {@code let} that
 * moves out of a term keeps the order of evaluation, since what it moves past is evaluated after it, and captures nothing,
 * since variables point at their binders.
 */
final class CaseSimplify {

    /** ADR-079's identity of the rule. */
    static final String RULE = "pv11.o21.case-simplify";

    /** A builtin under some forces, applied to some arguments. */
    private record Spine(DefaultFun fun, int forces, int arguments) {
    }

    /** The bindings a term starts with, outermost first, joined without copying. */
    private sealed interface Lets {
        Lets NONE = new None();

        record None() implements Lets {
        }

        record One(Node.Binder binder, Node value) implements Lets {
        }

        record Both(Lets outer, Lets inner) implements Lets {
        }

        default Lets then(Lets inner) {
            return this == NONE ? inner : inner == NONE ? this : new Both(this, inner);
        }
    }

    /**
     * A term: its leading bindings, what they are around, and what is known of that. The facts are of the core, which is the
     * term's value if its bindings succeed.
     */
    private record Part(Lets lets, Node core, boolean trivial, Spine spine, boolean isBoolean) {
        Part under(Lets outer) {
            return outer == Lets.NONE ? this : new Part(outer.then(lets), core, trivial, spine, isBoolean);
        }

        boolean bare() {
            return lets == Lets.NONE;
        }

        boolean isError() {
            return bare() && core instanceof Node.Error;
        }

        /** The Boolean constant this is, or null. */
        Boolean constant() {
            return bare() && core instanceof Node.Const(Constant.BoolConst(var value)) ? value : null;
        }

        /** Whether this may stand in two places: it has no binder, and costs no more there than one branch did. */
        boolean copies() {
            return isError() || constant() != null;
        }
    }

    private static final Node ERROR = new Node.Error();
    private static final Part FAILS = new Part(Lets.NONE, ERROR, false, null, false);

    private final Map<Node.Binder, Spine> aliases = new IdentityHashMap<>();
    /** The scrutinee and branches of each {@code case} of two branches that was built, for the {@code case} it may be in. */
    private final Map<Node, Choice> choices = new IdentityHashMap<>();
    private final Map<Node, Integer> numbers;
    private final TreeSet<Integer> sites = new TreeSet<>();

    /** A {@code case} with two branches, by its parts; a branch is put together once, in {@code node}. */
    private record Choice(Part scrutinee, Part zero, Part one, Node.Case node) {
        /** A branch as a scrutinee: whole, with what is known of its value. Its own bindings are the next round's to move. */
        Part branch(int index) {
            var part = index == 0 ? zero : one;
            return new Part(Lets.NONE, node.branches().get(index), part.bare() && part.trivial(), null, part.isBoolean());
        }
    }

    private CaseSimplify(Map<Node, Integer> numbers) {
        this.numbers = numbers;
    }

    static CompactPhase.Walked run(Node program) {
        var rule = new CaseSimplify(numbers(program));
        var result = whole(rule.visit(program).run());
        return rule.sites.isEmpty() ? new CompactPhase.Walked(program, List.of())
                : new CompactPhase.Walked(result, List.copyOf(rule.sites));
    }

    private static Map<Node, Integer> numbers(Node program) {
        var numbers = new IdentityHashMap<Node, Integer>();
        int number = 0;
        var pending = new ArrayDeque<Node>();
        pending.push(program);
        while (!pending.isEmpty()) {
            var node = pending.pop();
            // A leaf may stand in several places; what a row applies to never does.
            numbers.putIfAbsent(node, number++);
            SingleUseInline.pushChildren(pending, node);
        }
        return numbers;
    }

    private Trampoline<Part> visit(Node node) {
        return Trampoline.defer(() -> switch (node) {
            case Node.Var(var binder) -> Trampoline.done(new Part(Lets.NONE, node, true, aliases.get(binder), false));
            case Node.Const(var value) ->
                    Trampoline.done(new Part(Lets.NONE, node, true, null, value instanceof Constant.BoolConst));
            case Node.Builtin(var fun) -> Trampoline.done(new Part(Lets.NONE, node, true, new Spine(fun, 0, 0), false));
            case Node.Error _ -> Trampoline.done(FAILS);
            case Node.Lam(var binder, var body) -> visit(body).map(b -> value(new Node.Lam(binder, whole(b))));
            case Node.Delay(var inner) -> visit(inner).map(i -> value(new Node.Delay(whole(i))));
            case Node.Force(Node.Delay(var inner)) -> {
                // Where it stands: a delay that only turns up under the force is the next round's, or what is inside would be
                // taken apart and put together again at each of a chain of them.
                applied(node);
                yield visit(inner);
            }
            case Node.Force(var inner) -> visit(inner).map(i -> force(node, i));
            case Node.Apply(Node.Lam(var binder, var body), var argument) -> visit(argument).then(value -> {
                // The value first: its alias is known in the body.
                if (value.bare() && Node.makesAlias(value.core())) aliases.put(binder, value.spine());
                return visit(body).map(inner -> let(node, binder, value, inner));
            });
            case Node.Apply(var function, var argument) -> visit(function)
                    .then(f -> visit(argument).map(a -> apply(node, f, a)));
            case Node.Constr(var tag, var fields) -> Trampoline.each(fields, this::visit).map(parts -> new Part(Lets.NONE,
                    new Node.Constr(tag, parts.stream().map(CaseSimplify::whole).toList()),
                    parts.stream().allMatch(part -> part.bare() && part.trivial()), null, false));
            case Node.Case(var scrutinee, var branches) -> visit(scrutinee)
                    .then(s -> Trampoline.each(branches, this::visit).map(b -> choose(node, s, b)));
        });
    }

    private void applied(Node site) {
        sites.add(numbers.get(site));
    }

    private Part force(Node site, Part inner) {
        if (inner.bare() && inner.core() instanceof Node.Error) {
            applied(site);
            return FAILS;
        }
        var spine = inner.bare() && inner.spine() != null && inner.spine().arguments() == 0
                ? new Spine(inner.spine().fun(), inner.spine().forces() + 1, 0) : null;
        return new Part(Lets.NONE, new Node.Force(whole(inner)), spine != null && spine.forces() <= typeArity(spine), spine,
                returnsBoolean(spine));
    }

    private Part let(Node site, Node.Binder binder, Part value, Part body) {
        if (value.isError()) {
            applied(site); // [t (error)], of a lambda
            return FAILS;
        }
        return body.under(new Lets.One(binder, whole(value)));
    }

    private Part apply(Node site, Part function, Part argument) {
        if (!function.bare()) applied(site);
        var core = new Part(Lets.NONE, function.core(), function.trivial(), function.spine(), function.isBoolean());
        if (core.isError() || core.trivial() && argument.isError()) {
            applied(site);
            return FAILS.under(function.lets());
        }
        var spine = core.spine() == null ? null
                : new Spine(core.spine().fun(), core.spine().forces(), core.spine().arguments() + 1);
        boolean trivial = spine != null && core.trivial() && argument.bare() && argument.trivial()
                && spine.forces() == typeArity(spine) && spine.arguments() < valueArity(spine);
        return new Part(Lets.NONE, new Node.Apply(core.core(), whole(argument)), trivial, spine, returnsBoolean(spine))
                .under(function.lets());
    }

    /**
     * {@code case scrutinee branches}, by at most one row of the table: what a row leaves is the next round's, or a chain of
     * conditionals would be walked again at each of its ends.
     */
    private Part choose(Node site, Part scrutinee, List<Part> branches) {
        if (!scrutinee.bare()) applied(site);
        var core = new Part(Lets.NONE, scrutinee.core(), scrutinee.trivial(), scrutinee.spine(), scrutinee.isBoolean());
        Part result;
        if (core.isError()) {
            applied(site);
            result = FAILS;
        } else if (branches.size() != 2) {
            result = new Part(Lets.NONE, new Node.Case(core.core(), branches.stream().map(CaseSimplify::whole).toList()),
                    false, null, false);
        } else {
            result = choose(site, core, branches.get(0), branches.get(1));
        }
        return result.under(scrutinee.lets());
    }

    private Part choose(Node site, Part condition, Part zero, Part one) {
        var constant = condition.constant();
        if (constant != null) {
            applied(site);
            return constant ? one : zero;
        }
        if (Boolean.FALSE.equals(zero.constant()) && Boolean.TRUE.equals(one.constant()) && condition.isBoolean()) {
            applied(site);
            return condition;
        }
        var inner = choices.get(condition.core());
        if (inner == null || !inner.scrutinee().isBoolean()) return built(condition, zero, one);
        var x = inner.zero().constant();
        var y = inner.one().constant();
        if (x != null && y != null && !x.equals(y)) {
            applied(site);
            return built(inner.scrutinee(), x ? one : zero, y ? one : zero);
        }
        if (x != null && (x ? one : zero).copies()) {
            applied(site);
            return built(inner.scrutinee(), x ? one : zero, built(inner.branch(1), zero, one));
        }
        if (y != null && (y ? one : zero).copies()) {
            applied(site);
            return built(inner.scrutinee(), built(inner.branch(0), zero, one), y ? one : zero);
        }
        return built(condition, zero, one);
    }

    private Part built(Part condition, Part zero, Part one) {
        var node = new Node.Case(condition.core(), List.of(whole(zero), whole(one)));
        choices.put(node, new Choice(condition, zero, one, node));
        // A let's body decides, and a branch that fails gives no value to be something else: but the ADR asks for a proof
        // of each branch, and an error is none.
        return new Part(Lets.NONE, node, false, null, zero.isBoolean() && one.isBoolean());
    }

    private static Part value(Node node) {
        return new Part(Lets.NONE, node, true, null, false);
    }

    /** {@code part} as one term, its bindings around its core. */
    private static Node whole(Part part) {
        if (part.bare()) return part.core();
        var order = new ArrayList<Lets.One>();
        var pending = new ArrayDeque<Lets>();
        pending.push(part.lets());
        while (!pending.isEmpty()) {
            switch (pending.pop()) {
                case Lets.None _ -> { }
                case Lets.One one -> order.add(one);
                case Lets.Both(var outer, var inner) -> {
                    pending.push(inner);
                    pending.push(outer);
                }
            }
        }
        Node whole = part.core();
        for (int i = order.size() - 1; i >= 0; i--) {
            whole = new Node.Apply(new Node.Lam(order.get(i).binder(), whole), order.get(i).value());
        }
        return whole;
    }

    private static int typeArity(Spine spine) {
        var signature = BuiltinSemantics.find(spine.fun());
        return signature == null ? -1 : signature.typeArity();
    }

    private static int valueArity(Spine spine) {
        var signature = BuiltinSemantics.find(spine.fun());
        return signature == null ? -1 : signature.valueArity();
    }

    /** A saturated call, exactly forced, of a builtin whose result is Boolean. */
    private static boolean returnsBoolean(Spine spine) {
        return spine != null && BooleanProof.returnsBoolean(spine.fun()) && spine.forces() == typeArity(spine)
                && spine.arguments() == valueArity(spine);
    }
}

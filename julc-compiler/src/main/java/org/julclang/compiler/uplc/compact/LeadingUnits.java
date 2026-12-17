package org.julclang.compiler.uplc.compact;

import org.julclang.core.BuiltinSemantics;
import org.julclang.core.DefaultFun;
import org.julclang.core.Program;
import org.julclang.core.Term;
import org.julclang.core.flat.UplcFlatEncoder;
import org.julclang.core.recursion.Trampoline;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * ADR-079 D7: a builtin call that a scope makes first, and makes again, is made once and bound there.
 * <p>
 * A <b>unit</b> is a builtin, forced exactly its type arity and applied to exactly its value arity of variables, constants
 * and units, written out or through an alias; but not a {@linkplain #LOGGING logging} one. Two units are the same if they are
 * the same builtin, forced alike, of the same arguments: constants of equal type and value, variables of one declaration. A
 * unit is bound around a <b>scope</b> (the program, the body of a lambda or a delay, a branch of a {@code case}, the body of a
 * {@code let}) when an occurrence of it leads the scope, the scope has at least two, nothing it reads is bound in the scope,
 * and the bits that are saved exceed those of the binding.
 * <p>
 * <b>Why the program means the same.</b> What leads a scope is evaluated whenever the scope is, after nothing but trivial
 * terms, so evaluating it at the scope's start instead is the same step at the same time, failure included. Its other
 * occurrences are evaluated later, if at all, with the same arguments, after it has succeeded, and a builtin that logs
 * nothing when it succeeds is a function of its arguments: they read the result. Dominating the others would not be enough: a
 * call that does not lead could fail before a trace or another failure that it stood behind.
 * <p>
 * <b>Cost (I5).</b> What is bound is the leading occurrence itself, its alias included, so a run that reaches only that one
 * costs three steps more: an application, a lambda and a variable. One that reaches another costs no more than it did: that is
 * four steps, and so the rule asks of every other occurrence that it takes {@value #PAID_STEPS} or more, whatever its
 * builtin costs. A call of three steps, such as {@code head xs} through an alias, is left.
 * <p>
 * It runs once, outermost scopes first: each stretch of terms that are evaluated one after another from a scope's start is
 * walked before what is inside its functions, thunks and branches.
 */
final class LeadingUnits {

    /** ADR-079's identity of the rule. */
    static final String RULE = "pv11.o22.leading-unit-sharing";
    /** ADR-082's alternative traversal. */
    static final String PREFIX_RULE = "pv11.projection-prefix.v1";

    /**
     * The builtins that can write to the log when they succeed, which a repetition of must not be dropped. Read from Plutus at
     * {@code f92b7d7d}: every other {@code emit} in {@code Default/Builtins.hs}, {@code Bitwise.hs} and
     * {@code Crypto/Utils.hs} is followed by a failure. {@code LeadingUnitsTest} names every builtin, so that one that is
     * added is decided.
     */
    static final Set<DefaultFun> LOGGING = EnumSet.of(DefaultFun.Trace);

    /** The nodes {@link #pays} looks at, at most. The corpus needs no more than one for each node of the program. */
    static final int LOOKS = 100_000;
    static final int LOOKS_PER_NODE = 50;

    /**
     * The steps that an occurrence other than the leading one takes, at least. Where both are reached the binding costs an
     * application, a lambda and two variables, and saves that occurrence. The cost of the builtin itself is not counted: for
     * the small ones it is less than a step in memory, and it is the cost model's to change.
     */
    private static final int PAID_STEPS = 4;

    private static final int TAG_BITS = 4;
    private static final int BUILTIN_BITS = TAG_BITS + 7;

    /** A builtin under some forces, applied to some arguments; the arguments' classes while each is an atom or a unit. */
    private record Spine(DefaultFun fun, int forces, int count, List<Integer> classes) {
    }

    /** Where a node stands: its first and last pre-order numbers, the lambdas around it, and the last lambda it reads from. */
    private static final class Place {
        int start;
        int end;
        int depth;
        /** The pre-order number of the innermost lambda whose variable is read here, or -1. */
        int reads = -1;
    }

    /** The occurrences of one unit that are left, by pre-order number: counted in an interval, and dropped, in log time. */
    private static final class Occurrences {
        final List<Node> nodes = new ArrayList<>();
        int[] starts;
        int[] tree;
        /** The scopes the unit is bound around: first number to last. Within one, every occurrence reads the binding. */
        final TreeMap<Integer, Integer> bound = new TreeMap<>();

        void index(Map<Node, Place> places) {
            nodes.sort((a, b) -> Integer.compare(places.get(a).start, places.get(b).start));
            starts = nodes.stream().mapToInt(node -> places.get(node).start).toArray();
            tree = new int[starts.length + 1];
            // Every occurrence is there: each node of the tree counts the ones under it, once.
            for (int i = 1; i < tree.length; i++) tree[i] = i & -i;
        }

        private void add(int i, int delta) {
            for (i++; i < tree.length; i += i & -i) tree[i] += delta;
        }

        private int sum(int i) {
            int sum = 0;
            for (; i > 0; i -= i & -i) sum += tree[i];
            return sum;
        }

        /** The index of the first occurrence at or after {@code number}. */
        int from(int number) {
            int low = 0;
            int high = starts.length;
            while (low < high) {
                int middle = low + high >>> 1;
                if (starts[middle] < number) low = middle + 1;
                else high = middle;
            }
            return low;
        }

        int count(int first, int last) {
            return sum(from(last + 1)) - sum(from(first));
        }

        boolean live(int i) {
            return sum(i + 1) - sum(i) == 1;
        }

        void drop(int number) {
            int i = from(number);
            if (i < starts.length && starts[i] == number && live(i)) add(i, -1);
        }

        boolean boundAt(int number) {
            var scope = bound.floorEntry(number);
            return scope != null && number <= scope.getValue();
        }
    }

    /** A place to bind at: a node, and what is bound around it, the outermost first. */
    private static final class Scope {
        final Node node;
        final Place place;
        final List<Node> units = new ArrayList<>();

        Scope(Node node, Place place) {
            this.node = node;
            this.place = place;
        }
    }

    /** A stretch of terms evaluated one after another; {@code open} until something but a trivial term was. */
    private static final class Region {
        final List<Scope> scopes = new ArrayList<>();
        boolean open = true;
        /** The outermost scope that may still be bound at: a unit is not bound before one that is evaluated before it. */
        int from;
    }

    private record Root(Node node, boolean scope) {
    }

    private final Map<Node, Place> places = new IdentityHashMap<>();
    private final Map<Node, Spine> spines = new IdentityHashMap<>();
    /** The class of an atom or a unit: one number for all that are the same. */
    private final Map<Node, Integer> classes = new IdentityHashMap<>();
    private final Map<Integer, Occurrences> units = new HashMap<>();
    private final Map<Node, Scope> scopes = new IdentityHashMap<>();
    private final ArrayDeque<Root> roots = new ArrayDeque<>();
    private final TreeSet<Integer> sites = new TreeSet<>();
    /** The bits of each constant, which is encoded once. */
    private final Map<Node, Long> constants = new IdentityHashMap<>();
    /** How many nodes may still be looked at to decide what pays: a number that depends on the program only. */
    private long looks;
    /** The machine steps of the call that {@link #bits} priced last, the builtin's own cost left out. */
    private int steps;

    private final boolean preferPrefixes;

    private LeadingUnits(boolean preferPrefixes) {
        this.preferPrefixes = preferPrefixes;
    }

    static CompactPhase.Walked run(Node program) {
        return run(program, false);
    }

    static CompactPhase.Walked run(Node program, boolean preferPrefixes) {
        var rule = new LeadingUnits(preferPrefixes);
        rule.describe(program);
        rule.roots.add(new Root(program, true));
        while (!rule.roots.isEmpty()) {
            var root = rule.roots.remove();
            var region = new Region();
            if (root.scope()) region.scopes.add(rule.scope(root.node()));
            rule.walk(root.node(), region).run();
        }
        if (rule.sites.isEmpty()) return new CompactPhase.Walked(program, List.of());
        return new CompactPhase.Walked(rule.rebuild(program, true, new HashMap<>()).run(), List.copyOf(rule.sites));
    }

    private Scope scope(Node node) {
        return scopes.computeIfAbsent(node, n -> new Scope(n, places.get(n)));
    }

    // --- What each node is ---

    private void describe(Node program) {
        var binders = new IdentityHashMap<Node.Binder, Integer>();
        var aliases = new IdentityHashMap<Node.Binder, Spine>();
        var keys = new HashMap<String, Integer>();
        place(program, 0, new int[1], binders).run();
        classify(program, aliases, binders, keys).run();
        units.values().forEach(occurrences -> occurrences.index(places));
        looks = LOOKS + LOOKS_PER_NODE * (long) places.size();
    }

    private Trampoline<Void> place(Node node, int depth, int[] next, Map<Node.Binder, Integer> binders) {
        return Trampoline.defer(() -> {
            var place = new Place();
            place.start = next[0]++;
            place.depth = depth;
            places.put(node, place);
            if (node instanceof Node.Lam lam) binders.put(lam.binder(), place.start);
            if (node instanceof Node.Var(var binder)) place.reads = binders.get(binder);
            return Trampoline.each(children(node), child -> place(child, node instanceof Node.Lam ? depth + 1 : depth, next, binders)
                    .map(_ -> {
                        place.reads = Math.max(place.reads, places.get(child).reads);
                        return null;
                    })).map(_ -> {
                        place.end = next[0] - 1;
                        return null;
                    });
        });
    }

    /** The children in pre-order. */
    private static List<Node> children(Node node) {
        return switch (node) {
            case Node.Lam(_, var body) -> List.of(body);
            case Node.Apply(var function, var argument) -> List.of(function, argument);
            case Node.Force(var inner) -> List.of(inner);
            case Node.Delay(var inner) -> List.of(inner);
            case Node.Constr(_, var fields) -> fields;
            case Node.Case(var scrutinee, var branches) -> {
                var children = new ArrayList<Node>(branches.size() + 1);
                children.add(scrutinee);
                children.addAll(branches);
                yield children;
            }
            case Node.Var _, Node.Const _, Node.Builtin _, Node.Error _ -> List.of();
        };
    }

    /** Finds spines, atoms and units, a let's value before its body, so that its alias is known there. */
    private Trampoline<Void> classify(Node node, Map<Node.Binder, Spine> aliases, Map<Node.Binder, Integer> binders,
                                      Map<String, Integer> keys) {
        return Trampoline.defer(() -> switch (node) {
            case Node.Var(var binder) -> {
                classes.put(node, number(keys, "variable " + binders.get(binder)));
                if (aliases.containsKey(binder)) spines.put(node, aliases.get(binder));
                yield Trampoline.done(null);
            }
            case Node.Const(var value) -> {
                var flat = UplcFlatEncoder.encodeProgram(Program.plutusV3(Term.const_(value)));
                constants.put(node, constantBits(flat));
                classes.put(node, number(keys, "constant " + new String(flat, StandardCharsets.ISO_8859_1)));
                yield Trampoline.done(null);
            }
            case Node.Builtin(var fun) -> {
                spines.put(node, new Spine(fun, 0, 0, List.of()));
                yield Trampoline.done(null);
            }
            case Node.Force(var inner) -> classify(inner, aliases, binders, keys).map(_ -> {
                var spine = spines.get(inner);
                if (spine != null && spine.count() == 0) spines.put(node, new Spine(spine.fun(), spine.forces() + 1, 0, List.of()));
                return null;
            });
            case Node.Apply(Node.Lam(var binder, var body), var value) -> classify(value, aliases, binders, keys).then(_ -> {
                if (Node.makesAlias(value)) aliases.put(binder, spines.get(value));
                return classify(body, aliases, binders, keys);
            });
            case Node.Apply(var function, var argument) -> classify(function, aliases, binders, keys)
                    .then(_ -> classify(argument, aliases, binders, keys)).map(_ -> {
                        applied(node, spines.get(function), classes.get(argument), keys);
                        return null;
                    });
            default -> Trampoline.each(children(node), child -> classify(child, aliases, binders, keys)).map(_ -> null);
        });
    }

    private void applied(Node node, Spine function, Integer argument, Map<String, Integer> keys) {
        var signature = function == null ? null : BuiltinSemantics.find(function.fun());
        // Past its arguments a call is none of the builtin's, and an application of what it gave.
        if (signature == null || function.count() >= signature.valueArity()) return;
        var arguments = new ArrayList<Integer>();
        if (function.classes() == null || argument == null) arguments = null;
        else {
            arguments.addAll(function.classes());
            arguments.add(argument);
        }
        var spine = new Spine(function.fun(), function.forces(), function.count() + 1, arguments);
        spines.put(node, spine);
        if (arguments == null || LOGGING.contains(spine.fun()) || spine.forces() != signature.typeArity()
                || spine.count() != signature.valueArity()) return;
        int unit = number(keys, "unit " + spine.fun() + " " + arguments);
        classes.put(node, unit);
        units.computeIfAbsent(unit, _ -> new Occurrences()).nodes.add(node);
    }

    /**
     * The number of a key. A constant's is its FLAT encoding, of its type and its value: an eligible program's constants are
     * what their encodings decode to, so two are equal if and only if those are. It is no display text, and needs no stack to
     * compare. The other keys are numbers.
     */
    private static int number(Map<String, Integer> keys, String key) {
        return keys.computeIfAbsent(key, _ -> keys.size());
    }

    private Occurrences unit(Node node) {
        return node instanceof Node.Apply ? units.get(classes.getOrDefault(node, -1)) : null;
    }

    // --- Where units are bound ---

    /**
     * Walks what is evaluated from {@code node}'s start, and whether that is trivial once the units that were bound are read
     * from their bindings. What the region does not reach is left for later, as a root of its own.
     */
    private Trampoline<Boolean> walk(Node node, Region region) {
        return Trampoline.defer(() -> {
            if (!region.open) {
                roots.add(new Root(node, false));
                return Trampoline.done(false);
            }
            return evaluated(node, region).map(trivial -> {
                if (!trivial) region.open = false;
                return trivial;
            });
        });
    }

    private Trampoline<Boolean> evaluated(Node node, Region region) {
        return Trampoline.defer(() -> switch (node) {
            case Node.Var _, Node.Const _, Node.Builtin _ -> Trampoline.done(true);
            case Node.Error _ -> Trampoline.done(false);
            case Node.Lam(_, var body) -> later(body);
            case Node.Delay(var inner) -> later(inner);
            case Node.Force(var inner) -> walk(inner, region).map(_ -> {
                var spine = spines.get(node);
                var signature = spine == null ? null : BuiltinSemantics.find(spine.fun());
                return signature != null && spine.forces() <= signature.typeArity();
            });
            case Node.Apply(Node.Lam(_, var body), var value) -> walk(value, region).then(_ -> {
                if (!region.open) {
                    roots.add(new Root(body, true));
                    return Trampoline.done(false);
                }
                region.scopes.add(scope(body));
                return walk(body, region).map(_ -> {
                    region.scopes.removeLast();
                    return false; // a let is not trivial, so nothing after it leads
                });
            });
            case Node.Apply(var function, var argument) -> {
                var unit = unit(node);
                if (unit != null && unit.boundAt(places.get(node).start)) yield Trampoline.done(true);
                // ADR-082. The entire unit already leads. Bind it intact before a smaller
                // binding can make the rest of the projection too cheap to qualify.
                if (preferPrefixes && unit != null && projection(node) && bind(node, unit, region)) {
                    yield Trampoline.done(true);
                }
                yield walk(function, region).then(f -> walk(argument, region).map(a -> {
                    if (unit != null) return bind(node, unit, region);
                    var spine = spines.get(node);
                    var signature = spine == null ? null : BuiltinSemantics.find(spine.fun());
                    return f && a && signature != null && spine.forces() == signature.typeArity()
                            && spine.count() < signature.valueArity();
                }));
            }
            case Node.Constr(_, var fields) -> {
                var all = new boolean[] {true};
                yield Trampoline.each(fields, field -> walk(field, region).map(trivial -> all[0] &= trivial)).map(_ -> all[0]);
            }
            case Node.Case(var scrutinee, var branches) -> walk(scrutinee, region).map(_ -> {
                branches.forEach(branch -> roots.add(new Root(branch, true)));
                return false;
            });
        });
    }

    private boolean projection(Node node) {
        return switch (spines.get(node).fun()) {
            case TailList, HeadList, FstPair, SndPair, UnConstrData, UnIData, UnListData, UnMapData, UnBData -> true;
            default -> false;
        };
    }

    private Trampoline<Boolean> later(Node body) {
        roots.add(new Root(body, true));
        return Trampoline.done(true);
    }

    /**
     * Binds the unit that {@code node} is, which led the region when the walk came to it, at the outermost scope it may be
     * bound at; or leaves it, and then it is evaluated here. Where it does not pay at that scope it pays at none inside it,
     * which have no more occurrences.
     */
    private boolean bind(Node node, Occurrences unit, Region region) {
        var place = places.get(node);
        if (unit.count(0, Integer.MAX_VALUE - 1) < 2) return false;
        // The scopes start one inside another: the first that starts inside every lambda the unit reads from.
        int index = region.from;
        int end = region.scopes.size();
        while (index < end) {
            int middle = index + end >>> 1;
            if (region.scopes.get(middle).place.start <= place.reads) index = middle + 1;
            else end = middle;
        }
        if (index >= region.scopes.size()) return false;
        var scope = region.scopes.get(index);
        if (!pays(node, unit, scope)) return false;
        for (int i = unit.from(scope.place.start); i < unit.starts.length && unit.starts[i] <= scope.place.end; i++) {
            if (unit.live(i)) dropAll(unit.nodes.get(i));
        }
        if (unit.boundAt(scope.place.start)) throw new IllegalStateException("a unit bound twice around one term");
        unit.bound.put(scope.place.start, scope.place.end);
        scope.units.add(node);
        sites.add(place.start);
        region.from = index;
        // What it evaluates is evaluated at the scope's start now, so what comes after it here leads.
        region.open = true;
        return true;
    }

    /** The occurrence and the units in it are no longer there to be bound: the copy that is kept moves to the scope. */
    private void dropAll(Node occurrence) {
        var pending = new ArrayDeque<Node>();
        pending.push(occurrence);
        while (!pending.isEmpty()) {
            var node = pending.pop();
            var unit = unit(node);
            int start = places.get(node).start;
            if (unit != null && node != occurrence && unit.boundAt(start)) continue; // dropped when that was bound
            if (unit != null) unit.drop(start);
            children(node).forEach(pending::push);
        }
    }

    /**
     * Whether what the occurrences in the scope take exceeds the binding and the variables in their place: an estimate, since
     * a unit that is bound later can come between and make a variable a byte longer, and which is why {@link CompactPhase}
     * keeps what the rule made only if the whole program is smaller. Every occurrence is counted, since one that is deep under
     * lambdas can take more as a variable than written out.
     * <p>
     * All of these estimates together look at a number of nodes that is linear in the program. No program that a test
     * builds reaches that bound; where one did, the calls that are left would stay. The bound changes what is bound, never
     * what a program does, and a walk that is cut short counts fewer steps, so the four-step rule of I5 still holds.
     */
    private boolean pays(Node node, Occurrences unit, Scope scope) {
        if (unit.count(scope.place.start, scope.place.end) < 2) return false;
        long saved = -2L * TAG_BITS - bits(node, node);
        for (int i = unit.from(scope.place.start); i < unit.starts.length && unit.starts[i] <= scope.place.end; i++) {
            if (--looks <= 0) return false;
            if (!unit.live(i)) continue;
            var occurrence = unit.nodes.get(i);
            // Its own bits: through an alias it takes fewer than written out.
            int lambdas = places.get(occurrence).depth - scope.place.depth + scope.units.size() + 1;
            saved += bits(occurrence, occurrence) - variableBits(lambdas);
            if (occurrence != node && steps < PAID_STEPS) return false;
        }
        return looks > 0 && saved > 0;
    }

    /** About the FLAT bits of a unit, the units in it that are bound read from their bindings; of no use if no look is left. */
    private long bits(Node node, Node root) {
        long bits = 0;
        steps = 0;
        var pending = new ArrayDeque<Node>();
        pending.push(node);
        while (!pending.isEmpty() && --looks > 0) {
            steps++;
            var next = pending.pop();
            var unit = unit(next);
            if (next != root && unit != null && unit.boundAt(places.get(next).start)) {
                bits += variableBits(1);
                continue;
            }
            bits += switch (next) {
                case Node.Var _ -> variableBits(1);
                case Node.Builtin _ -> BUILTIN_BITS;
                case Node.Const _ -> constants.get(next);
                default -> TAG_BITS;
            };
            children(next).forEach(pending::push);
        }
        return bits;
    }

    private static long constantBits(byte[] flat) {
        // Less the version and the padding, of which there is at least a bit.
        return Math.max(TAG_BITS, 8L * (flat.length - 4));
    }

    private static int variableBits(int index) {
        int groups = 1;
        for (int rest = index >>> 7; rest > 0; rest >>>= 7) groups++;
        return TAG_BITS + 8 * groups;
    }

    // --- The program with its units bound ---

    /** {@code node}, with the units that {@code readable} binds read from their bindings; at a scope, inside its own. */
    private Trampoline<Node> rebuild(Node node, boolean atScope, Map<Integer, Node.Binder> readable) {
        return Trampoline.defer(() -> {
            var scope = atScope ? scopes.get(node) : null;
            if (scope == null || scope.units.isEmpty()) return inside(node, readable);
            var binders = new ArrayList<Node.Binder>();
            return Trampoline.each(scope.units, unit -> inside(unit, readable).map(value -> {
                var binder = new Node.Binder("#unit");
                binders.add(binder);
                readable.put(classes.get(unit), binder);
                return value;
            })).then(values -> inside(node, readable).map(body -> {
                for (int i = values.size() - 1; i >= 0; i--) {
                    body = new Node.Apply(new Node.Lam(binders.get(i), body), values.get(i));
                    readable.remove(classes.get(scope.units.get(i)));
                }
                return body;
            }));
        });
    }

    private Trampoline<Node> inside(Node node, Map<Integer, Node.Binder> readable) {
        return Trampoline.defer(() -> {
            if (unit(node) != null && readable.containsKey(classes.get(node))) {
                return Trampoline.done(new Node.Var(readable.get(classes.get(node))));
            }
            return switch (node) {
                case Node.Var _, Node.Const _, Node.Builtin _, Node.Error _ -> Trampoline.done(node);
                case Node.Lam(var binder, var body) -> rebuild(body, true, readable).map(b -> (Node) new Node.Lam(binder, b));
                case Node.Delay(var inner) -> rebuild(inner, true, readable).map(i -> (Node) new Node.Delay(i));
                case Node.Force(var inner) -> rebuild(inner, false, readable).map(i -> (Node) new Node.Force(i));
                case Node.Apply(var function, var argument) -> rebuild(function, false, readable)
                        .then(f -> rebuild(argument, false, readable).map(a -> (Node) new Node.Apply(f, a)));
                case Node.Constr(var tag, var fields) -> Trampoline.each(fields, field -> rebuild(field, false, readable))
                        .map(f -> (Node) new Node.Constr(tag, f));
                case Node.Case(var scrutinee, var branches) -> rebuild(scrutinee, false, readable)
                        .then(s -> Trampoline.each(branches, branch -> rebuild(branch, true, readable))
                                .map(b -> (Node) new Node.Case(s, b)));
            };
        });
    }
}

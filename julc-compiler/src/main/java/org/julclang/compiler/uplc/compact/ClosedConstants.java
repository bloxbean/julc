package org.julclang.compiler.uplc.compact;

import org.julclang.core.BuiltinSemantics;
import org.julclang.core.Constant;
import org.julclang.core.DefaultFun;
import org.julclang.core.DefaultUni;
import org.julclang.core.NamedDeBruijn;
import org.julclang.core.PlutusData;
import org.julclang.core.Program;
import org.julclang.core.Term;
import org.julclang.core.cbor.PlutusDataCborEncoder;
import org.julclang.core.flat.UplcFlatEncoder;
import org.julclang.core.recursion.Trampoline;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * ADR-079 D9, {@code pv11.o24.closed-constant-sharing}: closed constants are made at compile time and shared. It runs once
 * and last (D10), in two walks.
 * <ul>
 *   <li><b>FOLD.</b> {@code mkNilData ()}, {@code mkNilPairData ()}, and {@code constrData t fs} with {@code t} a constant
 *       in {@code 0..2^31-1} and {@code fs} a constant list of {@code Data}, become the constant they make, where that
 *       constant's FLAT bits are at most the call's wherever it stands. The three succeed on these arguments, and make
 *       nothing but the constant, so the program means the same; it makes them at compile time, which is I3's exception
 *       for D9. Outside that range of tags the call stays, under a {@code delay} too: {@code constrData} fails on a tag that
 *       is not a {@code Word64}.</li>
 *   <li><b>SHARE.</b> A closed value that occurs twice or more, a constant, {@code lam}, {@code delay} or builtin forced
 *       exactly its type arity, is bound once at the root, by ADR-076 D2's argument: binding a closed value at the root and
 *       reading it through a variable is a beta-expansion, and evaluating such a value cannot fail, trace or diverge. A
 *       saturated application is never shared: it would run on paths that never read it. At most {@value #MAX_SHARED}
 *       values, chosen one at a time by the bits they save, counted afresh after each; smaller values are bound outside
 *       larger ones, so a shared {@code lam} reads a shared constant it contains through its variable. The result is kept
 *       only if its FLAT encoding is smaller.</li>
 * </ul>
 * <b>Cost (I5).</b> A shared value adds {@code 2 + v} steps once per run, an application, a lambda and the value's own, and
 * each read of it takes one step where the value took {@code v}: at most three more for a constant, {@code lam} or
 * {@code delay}. A fold saves the call's steps wherever it ran.
 */
final class ClosedConstants {

    static final String RULE = "pv11.o24.closed-constant-sharing";

    /** The values one program shares, at most. */
    static final int MAX_SHARED = 64;

    /** The largest tag that a fold accepts: wider ones stay a call. */
    static final long MAX_TAG = Integer.MAX_VALUE;

    private static final int TAG_BITS = 4;
    private static final int BUILTIN_BITS = TAG_BITS + 7;
    /** The binders' names: one for each, so that the program's text names each read's binder (ADR-060). */
    private static final String BINDER = "#shared";

    private ClosedConstants() {
    }

    // --- FOLD ---

    /** The program with each foldable call made its constant, and the pre-order numbers of those calls. */
    static CompactPhase.Walked fold(Node program) {
        Term term = Node.term(program);
        var sites = new ArrayList<Integer>();
        Term folded = fold(term, new int[1], sites).run();
        return sites.isEmpty() ? new CompactPhase.Walked(program, List.of()) : new CompactPhase.Walked(Node.of(folded), sites);
    }

    private static Trampoline<Term> fold(Term term, int[] next, List<Integer> sites) {
        return Trampoline.defer(() -> {
            int number = next[0]++;
            var constant = folded(term);
            if (constant != null) {
                sites.add(number);
                next[0] += nodes(term) - 1;
                return Trampoline.done(Term.const_(constant));
            }
            return switch (term) {
                case Term.Lam(var name, var body) -> fold(body, next, sites).map(b -> (Term) new Term.Lam(name, b));
                case Term.Apply(var function, var argument) -> fold(function, next, sites)
                        .then(f -> fold(argument, next, sites).map(a -> (Term) Term.apply(f, a)));
                case Term.Force(var inner) -> fold(inner, next, sites).map(i -> (Term) Term.force(i));
                case Term.Delay(var inner) -> fold(inner, next, sites).map(i -> (Term) Term.delay(i));
                case Term.Constr(var tag, var fields) -> Trampoline.each(fields, f -> fold(f, next, sites))
                        .map(f -> (Term) new Term.Constr(tag, f));
                case Term.Case(var scrutinee, var branches) -> fold(scrutinee, next, sites)
                        .then(s -> Trampoline.each(branches, b -> fold(b, next, sites)).map(b -> (Term) new Term.Case(s, b)));
                case Term.Var _, Term.Const _, Term.Builtin _, Term.Error _ -> Trampoline.done(term);
            };
        });
    }

    /** The constant that {@code term} makes, if it is a call that is folded here; null otherwise. */
    static Constant folded(Term term) {
        Constant made = made(term);
        if (made == null) return null;
        // Where it stands decides the padding before a byte string; the constant at its longest against the call at its
        // shortest.
        return bits(made, true) + TAG_BITS <= callBits(term) ? made : null;
    }

    /** What a foldable call makes, whatever it costs in bits; null for anything else. */
    static Constant made(Term term) {
        if (term instanceof Term.Apply(Term.Builtin(var fun), Term.Const(Constant.UnitConst _))) {
            if (fun == DefaultFun.MkNilData) return new Constant.ListConst(DefaultUni.DATA, List.of());
            if (fun == DefaultFun.MkNilPairData) {
                return new Constant.ListConst(DefaultUni.pairOf(DefaultUni.DATA, DefaultUni.DATA), List.of());
            }
            return null;
        }
        if (term instanceof Term.Apply(Term.Apply(Term.Builtin(var fun), Term.Const(Constant.IntegerConst(var tag))),
                Term.Const(Constant.ListConst(var type, var values)))
                && fun == DefaultFun.ConstrData && tag.signum() >= 0 && tag.compareTo(BigInteger.valueOf(MAX_TAG)) <= 0
                && type instanceof DefaultUni.Data) {
            var fields = new ArrayList<PlutusData>(values.size());
            for (var value : values) {
                if (!(value instanceof Constant.DataConst(var data))) return null;
                fields.add(data);
            }
            return new Constant.DataConst(new PlutusData.ConstrData(tag.intValueExact(), fields));
        }
        return null;
    }

    /** The FLAT bits of a foldable call at its shortest: the padding before each byte string is one bit. */
    static long callBits(Term term) {
        return switch (term) {
            case Term.Apply(var function, var argument) -> TAG_BITS + callBits(function) + callBits(argument);
            case Term.Builtin _ -> BUILTIN_BITS;
            case Term.Const(var constant) -> TAG_BITS + bits(constant, false);
            default -> throw new IllegalArgumentException("not a foldable call: " + term);
        };
    }

    /** The FLAT bits of a constant's type and value; the padding before a byte string at its longest or at its shortest. */
    static long bits(Constant constant, boolean longest) {
        return typeBits(constant.type()) + valueBits(constant, longest);
    }

    /** Each tag of the type is four bits after a bit that says one follows, and a bit ends them. */
    private static long typeBits(DefaultUni type) {
        return 5L * tags(type) + 1;
    }

    private static int tags(DefaultUni type) {
        return switch (type) {
            case DefaultUni.Apply(var function, var argument) -> 1 + tags(function) + tags(argument);
            default -> 1;
        };
    }

    private static long valueBits(Constant constant, boolean longest) {
        return switch (constant) {
            case Constant.IntegerConst(var value) -> integerBits(value);
            case Constant.UnitConst _ -> 0;
            case Constant.BoolConst _ -> 1;
            case Constant.DataConst(var data) -> byteStringBits(PlutusDataCborEncoder.encode(data).length, longest);
            case Constant.ListConst(_, var values) -> {
                long bits = 1;
                for (var value : values) bits += 1 + valueBits(value, longest);
                yield bits;
            }
            default -> throw new IllegalArgumentException("not a constant of a foldable call: " + constant);
        };
    }

    /** Zigzag, then seven bits a group, each in a byte. */
    private static long integerBits(BigInteger value) {
        var zigzag = value.signum() >= 0 ? value.shiftLeft(1) : value.shiftLeft(1).negate().subtract(BigInteger.ONE);
        int bitLength = zigzag.bitLength();
        return 8L * (bitLength == 0 ? 1 : 1 + (bitLength - 1) / 7);
    }

    /** Padding to a byte, one to eight bits; then chunks of at most 255 bytes, each after its length; then a zero byte. */
    private static long byteStringBits(int length, boolean longest) {
        long chunks = (length + 254L) / 255;
        return (longest ? 8 : 1) + 8 * chunks + 8L * length + 8;
    }

    // --- SHARE ---

    /** The program with the closed values it repeats bound once at its root, and the pre-order numbers of the reads. */
    static CompactPhase.Walked share(Node program) {
        Term term = Node.term(program);
        var index = Index.of(term);
        if (index == null) return new CompactPhase.Walked(program, List.of());
        var chosen = choose(index);
        if (chosen.isEmpty()) return new CompactPhase.Walked(program, List.of());
        // Smaller values outside larger ones: a value can contain only smaller ones, so each reads only binders outside it.
        chosen.sort(Comparator.<Integer>comparingInt(id -> index.size[index.first.get(id)]).thenComparingInt(index.first::get));
        var slots = new HashMap<Integer, Integer>();
        for (int i = 0; i < chosen.size(); i++) slots.put(chosen.get(i), i);
        var sites = new ArrayList<Integer>();
        Term body = rebuild(index, 0, 0, slots, chosen.size(), -1, sites).run();
        for (int slot = chosen.size() - 1; slot >= 0; slot--) {
            int node = index.first.get(chosen.get(slot));
            Term value = rebuild(index, node, 0, slots, slot, node, sites).run();
            body = Term.apply(Term.lam(BINDER + (slot + 1), body), value);
        }
        if (encodedSize(body) >= encodedSize(term)) return new CompactPhase.Walked(program, List.of());
        // The reads, each once and in pre-order: a mark for each node, read off in one pass.
        var marked = new boolean[index.term.length];
        for (int site : sites) marked[site] = true;
        var reads = new ArrayList<Integer>();
        for (int node = 0; node < marked.length; node++) if (marked[node]) reads.add(node);
        return new CompactPhase.Walked(Node.of(body), reads);
    }

    /**
     * The values to share: each round counts the reads of every candidate in the program as it would be with the values
     * chosen so far shared, and takes the one that saves the most bits, if any saves some.
     */
    private static List<Integer> choose(Index index) {
        var chosen = new ArrayList<Integer>();
        var isChosen = new HashSet<Integer>();
        while (chosen.size() < MAX_SHARED) {
            // Each node's bits with the values chosen so far read through their variables.
            long[] bits = new long[index.term.length];
            for (int node = bits.length - 1; node >= 0; node--) {
                if (isChosen.contains(index.id[node])) {
                    // A read where it stands: its index counts the lambdas around it and the binders at the root.
                    bits[node] = variableBits(index.depth[node] + chosen.size());
                    continue;
                }
                bits[node] = index.local[node];
                for (int child : index.children[node]) bits[node] += bits[child];
            }
            var reads = new LinkedHashMap<Integer, List<Integer>>();
            census(index, 0, isChosen, reads, true);
            for (int id : chosen) census(index, index.first.get(id), isChosen, reads, false);
            int best = -1;
            long bestSaved = 0;
            for (var entry : reads.entrySet()) {
                if (entry.getValue().size() < 2) continue;
                int node = index.first.get(entry.getKey());
                long valueBits = bits[node];
                long saved = -(2L * TAG_BITS + valueBits);
                for (int depth : entry.getValue()) saved += valueBits - variableBits(depth + chosen.size() + 1);
                if (saved > bestSaved || saved == bestSaved && best >= 0 && saved > 0 && node < index.first.get(best)) {
                    best = entry.getKey();
                    bestSaved = saved;
                }
            }
            if (best < 0) break;
            chosen.add(best);
            isChosen.add(best);
        }
        return chosen;
    }

    /**
     * The reads of each candidate under {@code root}, with the lambdas around each, not entering a value that is chosen:
     * that is one read of its variable. The root of a chosen value is its binding, which is not a read of itself.
     */
    private static void census(Index index, int root, Set<Integer> chosen, Map<Integer, List<Integer>> reads,
                               boolean whole) {
        var pending = new ArrayDeque<int[]>();
        if (whole) {
            pending.push(new int[] {root, 0});
        } else {
            for (int child : index.children[root]) pending.push(new int[] {child, index.term[root] instanceof Term.Lam ? 1 : 0});
        }
        while (!pending.isEmpty()) {
            var visit = pending.pop();
            int node = visit[0];
            int depth = visit[1];
            int id = index.id[node];
            if (chosen.contains(id)) continue;
            if (index.candidate[node]) reads.computeIfAbsent(id, _ -> new ArrayList<>()).add(depth);
            int inner = index.term[node] instanceof Term.Lam ? depth + 1 : depth;
            for (int child : index.children[node]) pending.push(new int[] {child, inner});
        }
    }

    /**
     * {@code node}'s term with each read of a chosen value made a variable: {@code slots} gives each its binder, and
     * {@code inside} binders are between the program's root and {@code node}'s term, the innermost being slot
     * {@code inside - 1}. The node {@code binding} is the value being bound, which is not a read of itself.
     */
    private static Trampoline<Term> rebuild(Index index, int node, int depth, Map<Integer, Integer> slots, int inside,
                                            int binding, List<Integer> sites) {
        return Trampoline.defer(() -> {
            Integer slot = node == binding ? null : slots.get(index.id[node]);
            if (slot != null) {
                if (slot >= inside) throw new IllegalStateException("a shared value read outside its binder");
                if (sites != null) sites.add(node);
                return Trampoline.done(Term.var(new NamedDeBruijn(BINDER + (slot + 1), depth + inside - slot)));
            }
            var term = index.term[node];
            var children = index.children[node];
            return switch (term) {
                case Term.Lam(var name, _) -> rebuild(index, children[0], depth + 1, slots, inside, binding, sites)
                        .map(b -> (Term) new Term.Lam(name, b));
                case Term.Apply _ -> rebuild(index, children[0], depth, slots, inside, binding, sites)
                        .then(f -> rebuild(index, children[1], depth, slots, inside, binding, sites).map(a -> (Term) Term.apply(f, a)));
                case Term.Force _ -> rebuild(index, children[0], depth, slots, inside, binding, sites).map(i -> (Term) Term.force(i));
                case Term.Delay _ -> rebuild(index, children[0], depth, slots, inside, binding, sites).map(i -> (Term) Term.delay(i));
                case Term.Constr(var tag, _) -> Trampoline.each(boxed(children), c -> rebuild(index, c, depth, slots, inside, binding, sites))
                        .map(f -> (Term) new Term.Constr(tag, f));
                case Term.Case _ -> rebuild(index, children[0], depth, slots, inside, binding, sites)
                        .then(s -> Trampoline.each(boxed(children).subList(1, children.length),
                                c -> rebuild(index, c, depth, slots, inside, binding, sites)).map(b -> (Term) new Term.Case(s, b)));
                case Term.Var _, Term.Const _, Term.Builtin _, Term.Error _ -> Trampoline.done(term);
            };
        });
    }

    private static List<Integer> boxed(int[] values) {
        var list = new ArrayList<Integer>(values.length);
        for (int value : values) list.add(value);
        return list;
    }

    /**
     * The program's nodes in pre-order, each with its children, its size, its FLAT bits, whether it is a closed value that
     * may be shared, and an identity that two nodes share exactly when their terms are equal up to names.
     */
    private static final class Index {
        Term[] term;
        int[][] children;
        int[] id;
        int[] size;
        long[] bits;
        boolean[] candidate;
        /** A node's own bits, without its children's. */
        long[] local;
        /** The lambdas around each node. */
        int[] depth;
        /** For a builtin under forces, how many there are; -1 for any other term. */
        int[] forces;
        /** For a builtin under forces, the builtin. */
        DefaultFun[] bottoms;
        /** The first node, in pre-order, of each identity. */
        final Map<Integer, Integer> first = new HashMap<>();

        /** The index of a closed program, or null if it is open. */
        static Index of(Term root) {
            var terms = new ArrayList<Term>();
            var kids = new ArrayList<int[]>();
            // Pre-order, children in order, as Node numbers them.
            var pending = new ArrayDeque<Term>();
            var parents = new ArrayDeque<int[]>();
            pending.push(root);
            parents.push(new int[] {-1, -1});
            while (!pending.isEmpty()) {
                Term term = pending.pop();
                int[] parent = parents.pop();
                int node = terms.size();
                terms.add(term);
                var children = children(term);
                kids.add(new int[children.size()]);
                if (parent[0] >= 0) kids.get(parent[0])[parent[1]] = node;
                for (int i = children.size() - 1; i >= 0; i--) {
                    pending.push(children.get(i));
                    parents.push(new int[] {node, i});
                }
            }
            var index = new Index();
            int n = terms.size();
            index.term = terms.toArray(Term[]::new);
            index.children = kids.toArray(int[][]::new);
            index.id = new int[n];
            index.size = new int[n];
            index.bits = new long[n];
            index.candidate = new boolean[n];
            index.forces = new int[n];
            index.local = new long[n];
            index.depth = new int[n];
            // Parents come before their children in pre-order.
            for (int node = 0; node < n; node++) {
                for (int child : index.children[node]) index.depth[child] = index.depth[node] + (index.term[node] instanceof Term.Lam ? 1 : 0);
            }
            index.bottoms = new DefaultFun[n];
            int[] reach = new int[n];
            var ids = new HashMap<List<Object>, Integer>();
            // Children come after their parent in pre-order, so backwards every child is done before its parent.
            for (int node = n - 1; node >= 0; node--) {
                Term term = index.term[node];
                int[] children = index.children[node];
                var key = new ArrayList<Object>();
                key.add(term.getClass().getSimpleName());
                int size = 1;
                long bits = TAG_BITS;
                int free = 0;
                for (int child : children) {
                    key.add(index.id[child]);
                    size += index.size[child];
                    bits += index.bits[child];
                    free = Math.max(free, reach[child]);
                }
                switch (term) {
                    case Term.Var(var name) -> {
                        key.add(name.index());
                        free = name.index();
                        bits = variableBits(name.index());
                    }
                    case Term.Lam _ -> free = Math.max(0, free - 1);
                    case Term.Const(var constant) -> {
                        byte[] flat = UplcFlatEncoder.encodeProgram(Program.plutusV3(term));
                        key.add(new String(flat, StandardCharsets.ISO_8859_1));
                        // Less the version and the padding after it.
                        bits = Math.max(TAG_BITS, 8L * (flat.length - 3) - 8);
                    }
                    case Term.Builtin(var fun) -> {
                        key.add(fun.ordinal());
                        bits = BUILTIN_BITS;
                    }
                    case Term.Constr(var tag, _) -> {
                        key.add(tag);
                        // The tag in 7-bit groups, a byte each, and a bit before each field and after the last.
                        bits += 8L * ((64 - Long.numberOfLeadingZeros(tag | 1) + 6) / 7) + children.length + 1;
                    }
                    case Term.Case _ -> bits += children.length; // a bit before each branch and after the last
                    case Term.Apply _, Term.Force _, Term.Delay _, Term.Error _ -> { }
                }
                reach[node] = free;
                index.size[node] = size;
                index.bits[node] = bits;
                long childBits = 0;
                for (int child : children) childBits += index.bits[child];
                index.local[node] = bits - childBits;
                index.id[node] = ids.computeIfAbsent(key, _ -> ids.size());
                index.first.putIfAbsent(index.id[node], node);
                // The builtin at the bottom of a chain of forces, and how many: read from the child, so each node is looked at once.
                switch (term) {
                    case Term.Builtin(var fun) -> {
                        index.forces[node] = 0;
                        index.bottoms[node] = fun;
                    }
                    case Term.Force _ -> {
                        boolean chain = index.forces[children[0]] >= 0;
                        index.forces[node] = chain ? index.forces[children[0]] + 1 : -1;
                        index.bottoms[node] = chain ? index.bottoms[children[0]] : null;
                    }
                    default -> index.forces[node] = -1;
                }
                index.candidate[node] = free == 0 && shareable(term, index.forces[node], index.bottoms[node]);
            }
            // The program has to be closed: a binder at its root would capture a free variable.
            if (reach[0] != 0) return null;
            // Pre-order first occurrences: the backward pass recorded the last; record the first instead.
            index.first.clear();
            for (int node = 0; node < n; node++) index.first.putIfAbsent(index.id[node], node);
            return index;
        }

        private static List<Term> children(Term term) {
            return switch (term) {
                case Term.Lam(_, var body) -> List.of(body);
                case Term.Apply(var function, var argument) -> List.of(function, argument);
                case Term.Force(var inner) -> List.of(inner);
                case Term.Delay(var inner) -> List.of(inner);
                case Term.Constr(_, var fields) -> fields;
                case Term.Case(var scrutinee, var branches) -> {
                    var children = new ArrayList<Term>(branches.size() + 1);
                    children.add(scrutinee);
                    children.addAll(branches);
                    yield children;
                }
                case Term.Var _, Term.Const _, Term.Builtin _, Term.Error _ -> List.of();
            };
        }
    }

    /**
     * A value whose evaluation cannot fail, trace or diverge: a constant, {@code lam}, {@code delay}, or a builtin under exactly
     * as many forces as its type arity ({@code forces} of them over {@code builtin}, or -1 if the term is no such chain).
     */
    static boolean shareable(Term term, int forces, DefaultFun builtin) {
        if (term instanceof Term.Const || term instanceof Term.Lam || term instanceof Term.Delay) return true;
        if (forces < 0 || builtin == null) return false;
        var signature = BuiltinSemantics.find(builtin);
        return signature != null && signature.typeArity() == forces;
    }

    /** The FLAT bits of a variable of de Bruijn index {@code index}: the tag, then the index in 7-bit groups. */
    private static int variableBits(int index) {
        int groups = 1;
        for (long rest = index >>> 7; rest > 0; rest >>>= 7) groups++;
        return TAG_BITS + 8 * groups;
    }

    private static int nodes(Term root) {
        int nodes = 0;
        var pending = new ArrayDeque<Term>();
        pending.push(root);
        while (!pending.isEmpty()) {
            nodes++;
            Index.children(pending.pop()).forEach(pending::push);
        }
        return nodes;
    }

    private static int encodedSize(Term term) {
        return UplcFlatEncoder.encodeProgram(Program.plutusV3(term)).length;
    }
}

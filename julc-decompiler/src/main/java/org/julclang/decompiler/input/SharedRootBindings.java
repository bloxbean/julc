package org.julclang.decompiler.input;

import org.julclang.core.BuiltinSemantics;
import org.julclang.core.Constant;
import org.julclang.core.NamedDeBruijn;
import org.julclang.core.Program;
import org.julclang.core.flat.UplcFlatEncoder;
import org.julclang.core.Term;
import org.julclang.core.recursion.Trampoline;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * Undoes JuLC's closed-value sharing before a script is decompiled: ADR-076 D2 (O17), which binds a repeated forced
 * builtin and the fixpoint combinator, and ADR-079 D9, which also binds repeated constants, {@code lam}s and
 * {@code delay}s. Each binds the value once, at the script's root, so the root of such a script is a chain
 * {@code [(\s1. [(\s2. ... [(\sk. body) vk] ...) v2]) v1]} before the validator's own lambdas. The decompiler reads a
 * validator's parameters from those lambdas, so this substitutes each root binding back into the body, which gives the
 * term as it was before the sharing, exactly: the transformation was a beta-expansion by values.
 *
 * <h2>What is peeled</h2>
 * A binding {@code [(\s. rest) v]} at the root, outermost first, where {@code v} is one of D9's kinds (a constant, a
 * {@code lam}, a {@code delay}, or a builtin forced exactly its type arity, which may be none), and {@code v} is closed
 * apart from references to the bindings peeled before it. A D9 value may read an earlier one: a shared {@code lam} can
 * read a shared constant. The first binding that is not of this form ends the chain, and it is left as it is, with the
 * rest of the term.
 *
 * <h2>Sequential substitution, without capture</h2>
 * The values are resolved in order: {@code r1 = v1}, and {@code ri} is {@code vi} with {@code r1 .. r(i-1)} in place of
 * the binders it reads. By induction every {@code ri} is closed: {@code vi} reads nothing but {@code s1 .. s(i-1)}, and
 * each of those is replaced by a closed term. A closed term has no free de Bruijn index, so putting it under any number
 * of binders needs no shifting, and none of those binders can capture anything in it. That is why the substitution
 * below copies each value as it is, wherever the variable stood. The only indices it changes are those of the body that
 * reach past the whole chain, which a closed script does not have, and which lose the {@code k} binders peeled.
 *
 * <h2>The bound</h2>
 * Sharing a value that reads an earlier one twice halves the term at every link, so undoing it doubles it: 64 such links
 * would give 2^64 nodes. The size of the result is computed before anything is built, from the size of each resolved
 * value, and the chain is refused when it would exceed {@link #limit}: {@code max(2^20, 32 x the script's nodes)}. A
 * script in a transaction is at most 16,384 bytes, and FLAT spends at least 4 bits on a term node's tag, so such a script
 * has at most 32,768 nodes; 2^20 lets every one of them grow 32 times, where JuLC's sharing gains a few tens of percent
 * (ADR-076, ADR-079's corpus), so no script JuLC compiled from an ordinary term is near it. The factor of 32 keeps the
 * same allowance for a larger script read from elsewhere. The limit also keeps the decompiler's later passes, which walk
 * the result as a tree, linear in it. A refused script raises {@link UnsupportedScriptException}: the decompiler never
 * shows a structure or a signature from a chain it has not peeled.
 */
public final class SharedRootBindings {

    /** The smallest limit, in term nodes, on the program that substitution gives. */
    static final long MIN_LIMIT = 1L << 20;

    /** The depth that {@link #inline}'s result may have at least, whatever the script's own. */
    static final long MIN_DEPTH = 2_048;

    /** The growth allowed, in term nodes, of a script larger than {@code MIN_LIMIT / GROWTH} nodes. */
    static final long GROWTH = 32;

    private SharedRootBindings() {
    }

    /**
     * Whether {@code term} is the Z combinator as JuLC writes it, {@code \f. (\x. f (\v. x x v)) (\x. f (\v. x x v))},
     * compared by de Bruijn indices only: a script decoded from FLAT names its lambdas afresh. O17 shares it; as a
     * closed {@code lam} it is one of the values peeled.
     */
    static boolean isZ(Term term) {
        return term instanceof Term.Lam(_, Term.Apply(var left, var right)) && isZBranch(left) && isZBranch(right);
    }

    /** {@code \x. f (\v. x x v)} under the binder of {@code f}: {@code \ [2 (\ [[2 2] 1])]}. */
    private static boolean isZBranch(Term term) {
        return term instanceof Term.Lam(_, Term.Apply(Term.Var(var f), Term.Lam(_,
                Term.Apply(Term.Apply(Term.Var(var x1), Term.Var(var x2)), Term.Var(var v1)))))
                && f.index() == 2 && x1.index() == 2 && x2.index() == 2 && v1.index() == 1;
    }

    /** The root chain: its values, outermost first, and the body under the last binder. */
    private record Chain(List<Term> values, Term body) {
    }

    private static Chain peel(Term term) {
        var values = new ArrayList<Term>();
        while (term instanceof Term.Apply(Term.Lam(_, var body), var value)
                && (isSharedValue(value) && reach(value) <= values.size() || isAlias(value, values.size()))) {
            values.add(value);
            term = body;
        }
        return new Chain(values, term);
    }

    /**
     * {@code program} with its shared root bindings substituted back; {@code program} itself if it has none.
     *
     * @throws UnsupportedScriptException if the program that substitution gives would exceed the bound
     */
    public static Program inline(Program program) {
        var chain = peel(program.term());
        if (chain.values().isEmpty()) return program;
        long limit = limit(program.term());
        var sizes = new long[chain.values().size()];
        for (int i = 0; i < sizes.length; i++) sizes[i] = size(chain.values().get(i), i, sizes, limit);
        if (size(chain.body(), sizes.length, sizes, limit) > limit) {
            throw new UnsupportedScriptException("The script binds " + sizes.length + " shared values at its root that "
                    + "read each other so often that substituting them back would give a term of weight above " + limit
                    + " (a node each, and a literal its bytes). The decompiler does not support this script; its"
                    + " disassembly is available.");
        }
        // The lifter that reads the result recurses on its depth, so a chain of values nested in each other is bounded too.
        long depthLimit = Math.max(MIN_DEPTH, 2L * depth(program.term(), 0, new long[0]));
        var depths = new long[sizes.length];
        for (int i = 0; i < depths.length; i++) depths[i] = depth(chain.values().get(i), i, depths);
        if (depth(chain.body(), depths.length, depths) > depthLimit) {
            throw new UnsupportedScriptException("The script binds " + depths.length + " shared values at its root that "
                    + "nest so deeply that substituting them back would give a term deeper than " + depthLimit
                    + ". The decompiler does not support this script; its disassembly is available.");
        }
        var resolved = new ArrayList<Term>(); // outermost first; read innermost first, as de Bruijn index 1 is the last
        for (Term value : chain.values()) resolved.add(substitute(value, 0, resolved.reversed()).run());
        return new Program(program.major(), program.minor(), program.patch(),
                substitute(chain.body(), 0, resolved.reversed()).run());
    }

    /**
     * How many leading lambdas {@link #inline}'s result has, computed without substituting, so that it is exact also
     * where {@code inline} refuses the script. Substitution keeps every lambda, and changes the term under the leading
     * ones only where that term is a root binder, into the binder's resolved value: so the count goes on in that value.
     */
    public static int estimatedArity(Program program) {
        var chain = peel(program.term());
        int arity = 0;
        Term term = chain.body();
        int binders = chain.values().size(); // the root binders that the term at depth 0 can read
        while (true) {
            int depth = 0;
            while (term instanceof Term.Lam(_, var body)) {
                arity++;
                depth++;
                term = body;
            }
            if (!(term instanceof Term.Var(var name))) return arity;
            int reach = name.index() - depth;
            if (reach < 1 || reach > binders) return arity;
            binders -= reach; // the binder read, outermost first; its value reads the ones before it
            term = chain.values().get(binders);
        }
    }

    /**
     * The depth of {@code term} once each of the {@code binders} root binders it reads is replaced by its value, of
     * {@code depths[i]} for the {@code i}-th, outermost first.
     */
    private static long depth(Term term, int binders, long[] depths) {
        long deepest = 0;
        record Visit(Term term, int lambdas, long level) {}
        var stack = new ArrayDeque<Visit>();
        stack.push(new Visit(term, 0, 1));
        while (!stack.isEmpty()) {
            var visit = stack.pop();
            long level = visit.level();
            int lambdas = visit.lambdas();
            if (visit.term() instanceof Term.Var(var name)) {
                int reach = name.index() - lambdas;
                deepest = Math.max(deepest, reach >= 1 && reach <= binders ? level - 1 + depths[binders - reach] : level);
                continue;
            }
            deepest = Math.max(deepest, level);
            switch (visit.term()) {
                case Term.Lam(_, var body) -> stack.push(new Visit(body, lambdas + 1, level + 1));
                case Term.Apply(var function, var argument) -> {
                    stack.push(new Visit(function, lambdas, level + 1));
                    stack.push(new Visit(argument, lambdas, level + 1));
                }
                case Term.Force(var inner) -> stack.push(new Visit(inner, lambdas, level + 1));
                case Term.Delay(var inner) -> stack.push(new Visit(inner, lambdas, level + 1));
                case Term.Constr constr -> constr.fields().forEach(f -> stack.push(new Visit(f, lambdas, level + 1)));
                case Term.Case match -> {
                    stack.push(new Visit(match.scrutinee(), lambdas, level + 1));
                    match.branches().forEach(b -> stack.push(new Visit(b, lambdas, level + 1)));
                }
                default -> { }
            }
        }
        return deepest;
    }

    /** The bound on the size of {@link #inline}'s result for a script whose term is {@code term}. */
    static long limit(Term term) {
        long nodes = size(term, 0, new long[0], Long.MAX_VALUE / GROWTH);
        return Math.max(MIN_LIMIT, GROWTH * nodes);
    }

    /**
     * A binding whose value is a variable of a binding peeled before it: an alias of that value, as D9 leaves where it
     * shares the value of a {@code let} at the root, which is then closed in the same way.
     */
    private static boolean isAlias(Term value, int peeled) {
        return value instanceof Term.Var(var name) && name.index() >= 1 && name.index() <= peeled;
    }

    private static boolean isSharedValue(Term value) {
        if (value instanceof Term.Const || value instanceof Term.Lam || value instanceof Term.Delay) return true;
        int forces = 0;
        Term inner = value;
        while (inner instanceof Term.Force(var next)) {
            forces++;
            inner = next;
        }
        if (!(inner instanceof Term.Builtin(var fun))) return false;
        var signature = BuiltinSemantics.find(fun);
        return signature != null && signature.typeArity() == forces;
    }

    /** The bytes of a literal as FLAT writes it, less the program's header. */
    private static long literalBytes(Constant constant) {
        return Math.max(0, UplcFlatEncoder.encodeProgram(Program.plutusV3(Term.const_(constant))).length - 4);
    }

    private record Frame(Term term, int depth) {
    }

    /** How far past its own binders {@code term} reads: the largest {@code index - depth} of its variables, or 0. */
    private static int reach(Term term) {
        int reach = 0;
        var stack = new ArrayDeque<Frame>();
        stack.push(new Frame(term, 0));
        while (!stack.isEmpty()) {
            var frame = stack.pop();
            int depth = frame.depth();
            switch (frame.term()) {
                // An index below one binds nothing: such a script is malformed, and nothing in it is closed.
                case Term.Var(var name) -> reach = name.index() < 1 ? Integer.MAX_VALUE : Math.max(reach, name.index() - depth);
                case Term.Lam(_, var body) -> stack.push(new Frame(body, depth + 1));
                case Term.Apply(var function, var argument) -> {
                    stack.push(new Frame(function, depth));
                    stack.push(new Frame(argument, depth));
                }
                case Term.Force(var inner) -> stack.push(new Frame(inner, depth));
                case Term.Delay(var inner) -> stack.push(new Frame(inner, depth));
                case Term.Constr constr -> constr.fields().forEach(f -> stack.push(new Frame(f, depth)));
                case Term.Case match -> {
                    stack.push(new Frame(match.scrutinee(), depth));
                    match.branches().forEach(b -> stack.push(new Frame(b, depth)));
                }
                case Term.Const _, Term.Builtin _, Term.Error _ -> { }
            }
        }
        return reach;
    }

    /**
     * The number of nodes of {@code term} once each of the {@code binders} root binders it can read is replaced by its
     * resolved value, of {@code sizes[i]} nodes for the {@code i}-th binder, outermost first; or a number above
     * {@code cap} as soon as it exceeds it, so that it neither overflows nor walks more than the term.
     */
    private static long size(Term term, int binders, long[] sizes, long cap) {
        long size = 0;
        var stack = new ArrayDeque<Frame>();
        stack.push(new Frame(term, 0));
        while (!stack.isEmpty() && size <= cap) {
            var frame = stack.pop();
            int depth = frame.depth();
            size += switch (frame.term()) {
                case Term.Var(var name) -> {
                    int reach = name.index() - depth;
                    yield reach >= 1 && reach <= binders ? sizes[binders - reach] : 1;
                }
                case Term.Lam(_, var body) -> {
                    stack.push(new Frame(body, depth + 1));
                    yield 1;
                }
                case Term.Apply(var function, var argument) -> {
                    stack.push(new Frame(function, depth));
                    stack.push(new Frame(argument, depth));
                    yield 1;
                }
                case Term.Force(var inner) -> {
                    stack.push(new Frame(inner, depth));
                    yield 1;
                }
                case Term.Delay(var inner) -> {
                    stack.push(new Frame(inner, depth));
                    yield 1;
                }
                case Term.Constr constr -> {
                    constr.fields().forEach(f -> stack.push(new Frame(f, depth)));
                    yield 1;
                }
                case Term.Case match -> {
                    stack.push(new Frame(match.scrutinee(), depth));
                    match.branches().forEach(b -> stack.push(new Frame(b, depth)));
                    yield 1;
                }
                // A literal is copied whole where it is read, and printed whole: its bytes count.
                case Term.Const(var constant) -> 1 + literalBytes(constant);
                case Term.Builtin _, Term.Error _ -> 1;
            };
        }
        return size;
    }

    /**
     * Each variable that reaches past the {@code depth} lambdas inside {@code term} replaced by its resolved value, or,
     * past all of them, moved out over the binders peeled. The values are closed, so they are copied as they are.
     */
    private static Trampoline<Term> substitute(Term term, int depth, List<Term> values) {
        return Trampoline.defer(() -> switch (term) {
            case Term.Var(var name) -> {
                int reach = name.index() - depth;
                if (reach < 1) yield Trampoline.done(term);
                if (reach <= values.size()) yield Trampoline.done(values.get(reach - 1));
                yield Trampoline.done(Term.var(new NamedDeBruijn(name.name(), name.index() - values.size())));
            }
            case Term.Lam(var name, var body) -> substitute(body, depth + 1, values).map(b -> (Term) Term.lam(name, b));
            case Term.Apply(var function, var argument) -> substitute(function, depth, values)
                    .then(f -> substitute(argument, depth, values).map(a -> (Term) Term.apply(f, a)));
            case Term.Force(var inner) -> substitute(inner, depth, values).map(i -> (Term) Term.force(i));
            case Term.Delay(var inner) -> substitute(inner, depth, values).map(i -> (Term) Term.delay(i));
            case Term.Constr constr -> Trampoline.each(constr.fields(), f -> substitute(f, depth, values))
                    .map(fields -> (Term) new Term.Constr(constr.tag(), fields));
            case Term.Case match -> substitute(match.scrutinee(), depth, values).then(s -> Trampoline.each(
                    match.branches(), b -> substitute(b, depth, values)).map(b -> (Term) new Term.Case(s, b)));
            case Term.Const _, Term.Builtin _, Term.Error _ -> Trampoline.done(term);
        });
    }
}

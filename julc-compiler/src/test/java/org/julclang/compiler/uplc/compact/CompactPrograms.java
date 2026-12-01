package org.julclang.compiler.uplc.compact;

import org.julclang.core.Constant;
import org.julclang.core.DefaultFun;
import org.julclang.core.DefaultUni;
import org.julclang.core.PlutusData;
import org.julclang.core.Term;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Random closed UPLC for the rules of ADR-079 (V5): programs that trace, fail and get stuck, some of them ill typed, with
 * recursion, constructors with tags past 32 bits, over-forced builtins, operands at and past the PV11 limits, constants whose
 * display texts collide, and results that are functions, thunks and constructors. Each program binds three forced builtins at
 * its root, as O17's output does, and some of its bindings are read once, some often, some never, so that every side
 * condition of a rule has programs it decides.
 * <p>
 * A program depends on its seed alone.
 */
final class CompactPrograms {

    /** What a binder holds. A root binder is an alias of a forced builtin. */
    private enum Kind { INT, BOOL, DATA, LIST, FUNCTION, HEAD, TAIL, NULL, THUNK, UNFORCED_HEAD }

    private static final Kind[] VALUES = {Kind.INT, Kind.BOOL, Kind.DATA, Kind.LIST, Kind.FUNCTION, Kind.THUNK};
    private static final List<Kind> ROOT = List.of(Kind.HEAD, Kind.TAIL, Kind.NULL);
    private static final BigInteger INTEGER_LIMIT = BigInteger.ONE.shiftLeft(262_143);
    private static final int BYTES_LIMIT = 65_536;
    private static final long[] TAGS = {0, 1, 1L << 32, -1};
    /** Strings of which two lists print alike: what separates elements in a record's text is in them. */
    private static final String[] STRINGS = {"", "a", "a], StringConst[value=b", "b], StringConst[value=a], StringConst[value=b"};

    private final Random random;
    private final boolean limits;
    private int traces;

    private CompactPrograms(long seed, boolean limits) {
        this.random = new Random(seed);
        this.limits = limits;
    }

    /** The program of {@code seed}. One in sixteen has operands past a limit, which are slow to evaluate. */
    static Term program(long seed) {
        var programs = new CompactPrograms(seed, Math.floorMod(seed, 16) == 0);
        Term body = programs.term(new ArrayList<>(ROOT), programs.pick(VALUES), 4 + programs.random.nextInt(4));
        for (int i = ROOT.size() - 1; i >= 0; i--) body = Term.apply(Term.lam("root", body), builtin(ROOT.get(i)));
        return body;
    }

    /** Programs written for a side condition that random ones seldom meet; a rule must keep these too. */
    static List<Term> directed() {
        var programs = new ArrayList<Term>();
        Term unit = constant(Constant.unit());
        Term head = builtin(Kind.HEAD);
        Term one = data(1);
        Term ones = cons(one, nil());
        Term twos = cons(data(2), nil());
        Term yes = bool(true);
        Term no = bool(false);
        // Units that differ in their forces only.
        programs.add(let(ones, new Term.Constr(0, List.of(call(head, Term.var(1)), call(head, Term.var(1)),
                call(Term.force(head), Term.var(1))))));
        // A value read once by a binding that is itself read twice: counts taken before a substitution are stale.
        programs.add(let(Term.lam("p", Term.lam("q", add(Term.var(1), Term.var(2)))), let(trace("m", integer(1)),
                let(Term.var(1), call(Term.var(3), Term.var(1), Term.var(1))))));
        // Not a Boolean: a list chooses a branch and applies it to its head and tail.
        for (var branches : List.of(List.of(no, yes), List.of(yes, no))) {
            programs.add(let(ones, new Term.Case(new Term.Case(Term.var(1), branches),
                    List.of(Term.lam("h", Term.lam("t", integer(7))), Term.lam("h", Term.lam("t", integer(8)))))));
        }
        // The same read of two lists under binders of one name.
        programs.add(let(ones, let(twos, cons(call(head, Term.var(2)), cons(call(head, Term.var(1)),
                cons(call(head, Term.var(2)), cons(call(head, Term.var(1)), nil())))))));
        programs.add(add(let(ones, unInt(call(head, Term.var(1)))), let(twos, unInt(call(head, Term.var(1))))));
        // A read that dominates others but does not lead: a trace comes before it fails.
        programs.add(let(nil(), new Term.Constr(0, List.of(trace("first", integer(0)), call(head, Term.var(1)),
                call(head, Term.var(1)), call(head, Term.var(1))))));
        programs.add(Term.lam("l", trace("first", integer(0))));
        // A tag wider than 32 bits selects no branch.
        for (long tag : TAGS) programs.add(new Term.Case(new Term.Constr(tag, List.of()), List.of(integer(1), Term.error())));
        // Bindings that nothing reads, of every kind of value that fails, traces or does neither.
        for (var value : List.of(Term.error(), trace("unread", unit), call(head, nil()), Term.force(Term.force(head)),
                call(DefaultFun.DivideInteger, integer(1), integer(0)), call(integer(1), integer(1)), Term.force(integer(1)),
                new Term.Case(integer(5), List.of(unit)), new Term.Constr(0, List.of(Term.error())),
                call(call(DefaultFun.AddInteger, integer(1)), integer(2)), call(DefaultFun.AddInteger, Term.error()),
                Term.delay(Term.error()), Term.lam("x", Term.error()), call(DefaultFun.AddInteger, integer(1)),
                call(Term.builtin(DefaultFun.HeadList), nil()), call(DefaultFun.AddInteger, unit, unit))) {
            programs.add(let(value, unit));
            programs.add(Term.lam("ctx", let(value, unit)));
        }
        // An argument that fails after a function that traces, fails, or is stuck.
        for (var function : List.of(trace("f", Term.lam("x", Term.var(1))), Term.error(), call(head, nil()),
                Term.force(integer(1)), Term.lam("x", unit), call(DefaultFun.AddInteger, integer(1)))) {
            programs.add(Term.apply(function, Term.error()));
        }
        // A value that is read once, but more than one time or at another moment than it is bound.
        for (var value : List.of(trace("v", integer(3)), call(DefaultFun.DivideInteger, integer(1), integer(0)), Term.error())) {
            programs.add(let(value, Term.lam("x", Term.var(2))));
            programs.add(let(value, Term.delay(Term.var(1))));
            programs.add(let(value, let(Term.lam("x", Term.var(2)), add(call(Term.var(1), unit), call(Term.var(1), unit)))));
            programs.add(let(value, add(trace("before", integer(1)), Term.var(1))));
            programs.add(let(value, add(Term.var(1), trace("after", integer(1)))));
            programs.add(let(value, new Term.Constr(0, List.of(trace("before", integer(1)), Term.var(1)))));
            programs.add(let(value, new Term.Case(trace("before", yes), List.of(unit, Term.var(1)))));
            programs.add(let(value, new Term.Case(Term.var(1), List.of(unit, unit, unit, trace("three", unit)))));
            programs.add(let(value, let(trace("before", unit), Term.var(2))));
            programs.add(let(value, let(unit, Term.var(2))));
            programs.add(let(value, call(Term.lam("f", Term.lam("g", unit)), trace("before", unit), Term.var(1))));
            programs.add(let(value, Term.apply(Term.var(1), trace("after", unit))));
        }
        // Operand limits: the checks they make are the only effect of these calls.
        for (int size : new int[] {BYTES_LIMIT, BYTES_LIMIT + 1}) {
            Term bytes = constant(Constant.byteString(new byte[size]));
            programs.add(let(bytes, new Term.Case(call(DefaultFun.EqualsByteString, Term.var(1), Term.var(1)),
                    List.of(Term.error(), unit))));
            programs.add(let(call(DefaultFun.DecodeUtf8, bytes), unit));
        }
        for (var value : List.of(INTEGER_LIMIT, INTEGER_LIMIT.subtract(BigInteger.ONE), INTEGER_LIMIT.negate(),
                INTEGER_LIMIT.negate().subtract(BigInteger.ONE))) {
            Term wide = constant(Constant.integer(value));
            programs.add(let(call(DefaultFun.LessThanInteger, wide, integer(0)), unit));
            programs.add(let(wide, add(Term.var(1), integer(0))));
        }
        // constrData takes a Word64, and a list of Data.
        for (var tag : List.of(BigInteger.valueOf(-1), BigInteger.ZERO, BigInteger.ONE.shiftLeft(64))) {
            programs.add(call(DefaultFun.ConstrData, constant(Constant.integer(tag)), nil()));
            programs.add(Term.delay(call(DefaultFun.ConstrData, constant(Constant.integer(tag)), nil())));
        }
        programs.addAll(undecodable());
        return programs;
    }

    /**
     * Programs of which the ledger's deserializer refuses a part that never runs. A rule that drops that part makes a script
     * that the ledger accepts, so none may touch them.
     */
    static List<Term> undecodable() {
        var dead = new ArrayList<Term>();
        dead.add(new Term.Constr(0, java.util.Collections.nCopies(1_025, integer(0))));
        for (var type : List.of(new DefaultUni.ProtoList(), new DefaultUni.ProtoPair(), new DefaultUni.ProtoArray(),
                DefaultUni.listOf(new DefaultUni.ProtoList()), new DefaultUni.Apply(DefaultUni.INTEGER, DefaultUni.INTEGER),
                new DefaultUni.Bls12_381_G1_Element(), DefaultUni.listOf(new DefaultUni.Bls12_381_MlResult()))) {
            dead.add(constant(new Constant.ListConst(type, List.of())));
        }
        DefaultUni deep = DefaultUni.INTEGER;
        for (int i = 0; i < 32; i++) deep = DefaultUni.listOf(deep);
        dead.add(constant(new Constant.ListConst(deep, List.of())));
        dead.add(constant(new Constant.Bls12_381_G1Element(java.util.HexFormat.of().parseHex(
                "97f1d3a73197d7942695638c4fa9ac0fc3688c4f9774b905a14e3a3f171bac586c55e83ff97a1aeffb3af00adb22c6bb"))));
        dead.add(constant(new Constant.ListConst(DefaultUni.DATA, List.of(Constant.integer(BigInteger.ZERO)))));
        dead.add(constant(Constant.string("\uD800")));
        dead.add(constant(value(33, BigInteger.ONE)));
        dead.add(constant(value(28, BigInteger.ZERO)));
        dead.add(constant(value(28, BigInteger.ONE.shiftLeft(127))));
        dead.add(constant(new Constant.ListConst(new DefaultUni.ProtoValue(), List.of(value(33, BigInteger.ONE)))));
        dead.add(constant(new Constant.ValueConst(List.of(new Constant.ValueConst.ValueEntry(new byte[1], List.of())))));
        var token = new Constant.ValueConst.TokenEntry(new byte[0], BigInteger.ONE);
        dead.add(constant(new Constant.ValueConst(List.of(
                new Constant.ValueConst.ValueEntry(new byte[] {2}, List.of(token)),
                new Constant.ValueConst.ValueEntry(new byte[] {1}, List.of(token))))));
        dead.add(Term.var(1));
        // A builtin that the target has not, which its FLAT encoding is read with all the same.
        dead.add(Term.builtin(DefaultFun.MultiIndexArray));
        return dead.stream().map(part -> (Term) new Term.Case(bool(true), List.of(part, integer(1)))).toList();
    }

    static Constant value(int keyBytes, BigInteger quantity) {
        return new Constant.ValueConst(List.of(new Constant.ValueConst.ValueEntry(new byte[keyBytes],
                List.of(new Constant.ValueConst.TokenEntry(new byte[0], quantity)))));
    }

    // --- Random terms ---

    /** A term meant to be of {@code kind}, with {@code scope}'s binders, the innermost last. */
    private Term term(List<Kind> scope, Kind kind, int depth) {
        if (chance(30)) return Term.error();
        if (chance(16)) kind = pick(VALUES); // ill typed
        Kind wanted = kind;
        if (depth <= 0 || chance(6)) return leaf(scope, wanted);
        return switch (random.nextInt(28)) {
            case 0, 1 -> trace(message(), term(scope, wanted, depth - 1));
            case 2, 3, 4, 5, 6, 7 -> {
                Kind bound = pick(VALUES);
                yield let(term(scope, bound, depth - 1), term(push(scope, bound), wanted, depth - 1));
            }
            case 8 -> {
                Term unforced = variable(scope, Kind.UNFORCED_HEAD);
                // Sometimes a force of an alias, which is none itself.
                yield unforced != null && chance(2)
                        ? let(Term.force(unforced), term(push(scope, Kind.HEAD), wanted, depth - 1))
                        : let(Term.builtin(DefaultFun.HeadList), term(push(scope, Kind.UNFORCED_HEAD), wanted, depth - 1));
            }
            case 9, 10, 11 -> choice(scope, wanted, depth);
            case 12 -> new Term.Case(term(scope, pick(VALUES), depth - 1), List.of(term(scope, wanted, depth - 1)));
            case 13 -> new Term.Case(term(scope, Kind.LIST, depth - 1), List.of(
                    Term.lam("h", Term.lam("t", term(push(push(scope, Kind.DATA), Kind.LIST), wanted, depth - 1))),
                    term(scope, wanted, depth - 1)));
            case 14 -> Term.force(Term.delay(term(scope, wanted, depth - 1)));
            case 15 -> Term.force(call(Term.force(Term.builtin(DefaultFun.IfThenElse)), term(scope, Kind.BOOL, depth - 1),
                    Term.delay(term(scope, wanted, depth - 1)), Term.delay(term(scope, wanted, depth - 1))));
            case 16 -> constr(scope, wanted, depth);
            case 17 -> Term.force(term(scope, Kind.THUNK, depth - 1));
            case 18 -> call(chance(4) ? variableOr(scope, pick(VALUES), depth) : term(scope, Kind.FUNCTION, depth - 1),
                    term(scope, Kind.INT, depth - 1));
            case 19 -> recursion(scope, wanted, depth);
            case 20 -> unread(scope, wanted, depth);
            case 21, 22 -> repeated(scope, wanted, depth);
            default -> operation(scope, wanted, depth);
        };
    }

    private Term leaf(List<Kind> scope, Kind kind) {
        Term variable = variable(scope, kind);
        if (variable != null && !chance(3)) return variable;
        return switch (kind) {
            case INT -> integer(random.nextInt(4) - 1);
            case BOOL -> bool(random.nextBoolean());
            case DATA -> data(random.nextInt(3));
            case LIST -> chance(2) ? nil() : cons(data(random.nextInt(2)), nil());
            case THUNK -> Term.delay(integer(random.nextInt(3)));
            case FUNCTION -> chance(3) ? call(DefaultFun.AddInteger, integer(1)) : Term.lam("z", add(Term.var(1), integer(1)));
            case HEAD, TAIL, NULL, UNFORCED_HEAD -> builtin(kind);
        };
    }

    /** A {@code case} on a Boolean, or on a {@code case} that gives one, with literals and failures among its branches. */
    private Term choice(List<Kind> scope, Kind kind, int depth) {
        Term condition = switch (random.nextInt(6)) {
            case 0 -> new Term.Case(term(scope, Kind.BOOL, depth - 1), List.of(bool(random.nextBoolean()), bool(random.nextBoolean())));
            case 1 -> new Term.Case(term(scope, chance(3) ? pick(VALUES) : Kind.BOOL, depth - 1),
                    random.nextBoolean() ? List.of(bool(random.nextBoolean()), term(scope, Kind.BOOL, depth - 2))
                            : List.of(term(scope, Kind.BOOL, depth - 2), bool(random.nextBoolean())));
            case 2 -> new Term.Case(variableOr(scope, pick(VALUES), depth), List.of(bool(false), bool(true)));
            default -> term(scope, chance(8) ? pick(VALUES) : Kind.BOOL, depth - 1);
        };
        Term one = chance(6) ? Term.error() : term(scope, kind, depth - 1);
        Term other = chance(6) ? Term.error() : term(scope, kind, depth - 1);
        return new Term.Case(condition, chance(20) ? List.of(one, other, one) : List.of(one, other));
    }

    private Term variableOr(List<Kind> scope, Kind kind, int depth) {
        Term variable = variable(scope, kind);
        return variable != null ? variable : term(scope, kind, depth - 1);
    }

    private Term constr(List<Kind> scope, Kind kind, int depth) {
        if (chance(2)) {
            return new Term.Case(new Term.Constr(TAGS[random.nextInt(TAGS.length)], List.of()),
                    List.of(term(scope, kind, depth - 1), term(scope, kind, depth - 1)));
        }
        if (chance(3)) {
            // Three fields, of which some are trivial, for what may lead the last; what they hold decides nothing.
            Kind bound = pick(VALUES);
            var body = push(scope, bound);
            Term fields = new Term.Constr(0, List.of(chance(2) ? integer(0) : term(body, pick(VALUES), depth - 1),
                    chance(2) ? integer(1) : term(body, pick(VALUES), depth - 1), variableOr(body, bound, depth)));
            return let(term(scope, bound, depth - 1), new Term.Case(fields,
                    List.of(Term.lam("p", Term.lam("q", Term.lam("r", TestTerms.shift(leaf(body, kind), 3)))))));
        }
        Kind first = pick(VALUES);
        Kind second = pick(VALUES);
        var inner = push(push(scope, first), second);
        return new Term.Case(new Term.Constr(0, List.of(term(scope, first, depth - 1), term(scope, second, depth - 1))),
                List.of(Term.lam("p", Term.lam("q", term(inner, kind, depth - 1)))));
    }

    /** A function that counts down, through the combinator O17 shares, bound and perhaps called. */
    private Term recursion(List<Kind> scope, Kind kind, int depth) {
        Term body = new Term.Case(call(DefaultFun.LessThanEqualsInteger, Term.var(1), integer(0)), List.of(
                add(chance(2) ? integer(1) : trace(message(), integer(1)),
                        Term.apply(Term.var(2), call(DefaultFun.SubtractInteger, Term.var(1), integer(2)))),
                integer(0)));
        return let(Term.apply(TestTerms.Z, Term.lam("g", Term.lam("n", body))),
                term(push(scope, Kind.FUNCTION), kind, depth - 1));
    }

    /** A binding that nothing reads, of a value that may fail, trace, or be over-forced. */
    private Term unread(List<Kind> scope, Kind kind, int depth) {
        Term rest = TestTerms.shift(term(scope, kind, depth - 1), 1);
        Term value = switch (random.nextInt(8)) {
            case 5 -> call(Term.builtin(DefaultFun.MkCons), leaf(scope, Kind.DATA));
            case 6 -> call(Term.force(Term.builtin(DefaultFun.IfThenElse)), leaf(scope, Kind.BOOL), leaf(scope, Kind.INT));
            case 0 -> Term.force(builtin(Kind.HEAD));
            case 1 -> trace(message(), integer(0));
            case 2 -> new Term.Constr(0, List.of(trace(message(), integer(0)), integer(1)));
            case 3 -> call(DefaultFun.DivideInteger, integer(6), integer(random.nextInt(3) - 1));
            case 4 -> call(DefaultFun.AddInteger, term(scope, Kind.INT, depth - 2));
            default -> term(scope, pick(VALUES), depth - 1);
        };
        return let(value, rest);
    }

    /** A record of reads of one list, some of them made again, some under a function or a thunk, some behind an effect. */
    private Term repeated(List<Kind> scope, Kind kind, int depth) {
        var inner = push(scope, Kind.LIST);
        var reads = new ArrayList<Term>();
        for (int i = 2 + random.nextInt(4); i > 0; i--) reads.add(read(inner, 1));
        Term record = new Term.Constr(0, reads);
        Term result = record;
        if (!chance(3)) {
            Term taken = leaf(inner, kind);
            taken = TestTerms.shift(taken, reads.size());
            for (int i = 0; i < reads.size(); i++) taken = Term.lam("r", taken);
            result = new Term.Case(record, List.of(taken));
        }
        return let(term(scope, Kind.LIST, depth - 1), result);
    }

    private Term read(List<Kind> scope, int list) {
        Term read = switch (random.nextInt(5)) {
            case 0 -> call(list(scope, Kind.HEAD), Term.var(list));
            case 1 -> call(list(scope, Kind.TAIL), Term.var(list));
            case 2 -> call(list(scope, Kind.HEAD), call(list(scope, Kind.TAIL), Term.var(list)));
            case 3 -> call(list(scope, Kind.NULL), Term.var(list));
            default -> call(builtin(Kind.HEAD), Term.var(list));
        };
        return switch (random.nextInt(9)) {
            case 0 -> Term.lam("z", TestTerms.shift(read, 1));
            case 1 -> Term.delay(read);
            case 2 -> trace(message(), read);
            case 3 -> let(integer(0), TestTerms.shift(read, 1));
            case 4 -> call(DefaultFun.IData, unInt(read));
            default -> read;
        };
    }

    private Term operation(List<Kind> scope, Kind kind, int depth) {
        return switch (kind) {
            case INT -> switch (random.nextInt(limits ? 7 : 6)) {
                case 0, 1 -> call(DefaultFun.AddInteger, term(scope, Kind.INT, depth - 1), term(scope, Kind.INT, depth - 1));
                case 2 -> call(DefaultFun.DivideInteger, term(scope, Kind.INT, depth - 1), term(scope, Kind.INT, depth - 1));
                case 3 -> call(Term.force(Term.force(Term.builtin(DefaultFun.FstPair))), constant(new Constant.PairConst(
                        Constant.integer(random.nextInt(3)), Constant.integer(2))));
                case 6 -> call(random.nextBoolean() ? DefaultFun.AddInteger : DefaultFun.LessThanInteger,
                        constant(Constant.integer(random.nextBoolean() ? INTEGER_LIMIT : INTEGER_LIMIT.subtract(BigInteger.ONE))),
                        term(scope, Kind.INT, depth - 1));
                default -> call(DefaultFun.UnIData, term(scope, Kind.DATA, depth - 1));
            };
            case BOOL -> switch (random.nextInt(limits ? 7 : 6)) {
                case 0, 1 -> call(list(scope, Kind.NULL), term(scope, Kind.LIST, depth - 1));
                case 2 -> call(DefaultFun.LessThanInteger, term(scope, Kind.INT, depth - 1), term(scope, Kind.INT, depth - 1));
                case 3 -> call(DefaultFun.EqualsString, string(), string());
                case 6 -> {
                    Term bytes = constant(Constant.byteString(new byte[BYTES_LIMIT + random.nextInt(2)]));
                    yield call(DefaultFun.EqualsByteString, bytes, bytes);
                }
                default -> call(DefaultFun.EqualsInteger, term(scope, Kind.INT, depth - 1), term(scope, Kind.INT, depth - 1));
            };
            case DATA -> switch (random.nextInt(4)) {
                case 0, 1 -> call(list(scope, Kind.HEAD), term(scope, Kind.LIST, depth - 1));
                case 2 -> call(DefaultFun.ConstrData, tag(), switch (random.nextInt(6)) {
                    case 0 -> constant(new Constant.ListConst(DefaultUni.DATA, List.of(Constant.integer(0))));
                    case 1, 2, 3 -> nil();
                    default -> term(scope, Kind.LIST, depth - 1);
                });
                default -> call(DefaultFun.IData, term(scope, Kind.INT, depth - 1));
            };
            case LIST -> switch (random.nextInt(5)) {
                case 0, 1 -> call(list(scope, Kind.TAIL), term(scope, Kind.LIST, depth - 1));
                case 3 -> chance(3) ? call(DefaultFun.MkNilData, chance(2) ? integer(0) : constant(Constant.unit()))
                        : cons(term(scope, Kind.DATA, depth - 1), term(scope, Kind.LIST, depth - 1));
                case 2 -> call(Term.force(Term.force(Term.builtin(DefaultFun.SndPair))),
                        call(DefaultFun.UnConstrData, term(scope, Kind.DATA, depth - 1)));
                default -> cons(term(scope, Kind.DATA, depth - 1), term(scope, Kind.LIST, depth - 1));
            };
            case THUNK -> Term.delay(term(scope, pick(VALUES), depth - 1));
            case FUNCTION -> chance(4) ? call(DefaultFun.AddInteger, term(scope, Kind.INT, depth - 1))
                    : Term.lam("z", term(push(scope, Kind.INT), Kind.INT, depth - 1));
            case HEAD, TAIL, NULL, UNFORCED_HEAD -> builtin(kind);
        };
    }

    /** A list builtin, written out, through its root binder, or forced wrongly. */
    private Term list(List<Kind> scope, Kind which) {
        Term builtin = chance(4) ? builtin(which) : variable(scope, which);
        if (which == Kind.HEAD && chance(5)) {
            Term unforced = variable(scope, Kind.UNFORCED_HEAD);
            if (unforced != null) return Term.force(unforced);
        }
        return chance(14) ? Term.force(builtin) : builtin;
    }

    private Term variable(List<Kind> scope, Kind kind) {
        var indexes = new ArrayList<Integer>();
        for (int i = 0; i < scope.size(); i++) {
            if (scope.get(i) == kind) indexes.add(scope.size() - i);
        }
        return indexes.isEmpty() ? null : Term.var(indexes.get(random.nextInt(indexes.size())));
    }

    private Term string() {
        return constant(Constant.string(STRINGS[random.nextInt(STRINGS.length)]));
    }

    /** Most messages are unlike any other, so that a lost, repeated or moved trace is seen. */
    private String message() {
        return "t" + (chance(4) ? 0 : ++traces);
    }

    private boolean chance(int in) {
        return random.nextInt(in) == 0;
    }

    private Kind pick(Kind[] kinds) {
        return kinds[random.nextInt(kinds.length)];
    }

    private static List<Kind> push(List<Kind> scope, Kind kind) {
        var inner = new ArrayList<>(scope);
        inner.add(kind);
        return inner;
    }

    // --- Terms ---

    private static Term builtin(Kind kind) {
        return switch (kind) {
            case HEAD -> Term.force(Term.builtin(DefaultFun.HeadList));
            case TAIL -> Term.force(Term.builtin(DefaultFun.TailList));
            case NULL -> Term.force(Term.builtin(DefaultFun.NullList));
            case UNFORCED_HEAD -> Term.builtin(DefaultFun.HeadList);
            default -> throw new IllegalArgumentException(kind.name());
        };
    }

    /** {@code [(\x. body) value]}; {@code body} reads the value as its variable 1. */
    static Term let(Term value, Term body) {
        return Term.apply(Term.lam("x", body), value);
    }

    static Term call(Term function, Term... arguments) {
        for (var argument : arguments) function = Term.apply(function, argument);
        return function;
    }

    static Term call(DefaultFun function, Term... arguments) {
        return call(Term.builtin(function), arguments);
    }

    static Term trace(String message, Term result) {
        return call(Term.force(Term.builtin(DefaultFun.Trace)), constant(Constant.string(message)), result);
    }

    static Term add(Term one, Term other) {
        return call(DefaultFun.AddInteger, one, other);
    }

    /** A tag of constrData: small, or at and past what its Word64 and D9's 31 bits hold. */
    private Term tag() {
        if (!chance(4)) return integer(random.nextInt(3));
        var wide = List.of(BigInteger.valueOf(-1), BigInteger.ONE.shiftLeft(31).subtract(BigInteger.ONE), BigInteger.ONE.shiftLeft(31),
                BigInteger.ONE.shiftLeft(32), BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE), BigInteger.ONE.shiftLeft(64));
        return constant(Constant.integer(wide.get(random.nextInt(wide.size()))));
    }

    private static Term unInt(Term data) {
        return call(DefaultFun.UnIData, data);
    }

    static Term nil() {
        return call(DefaultFun.MkNilData, constant(Constant.unit()));
    }

    static Term cons(Term head, Term tail) {
        return call(Term.force(Term.builtin(DefaultFun.MkCons)), head, tail);
    }

    static Term integer(long value) {
        return constant(Constant.integer(value));
    }

    static Term bool(boolean value) {
        return constant(Constant.bool(value));
    }

    static Term data(long value) {
        return constant(Constant.data(new PlutusData.IntData(BigInteger.valueOf(value))));
    }

    static Term constant(Constant constant) {
        return Term.const_(constant);
    }
}

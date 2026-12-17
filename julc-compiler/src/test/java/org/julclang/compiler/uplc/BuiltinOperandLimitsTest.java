package org.julclang.compiler.uplc;

import org.julclang.compiler.CompilationContext;
import org.julclang.compiler.CompilerOptions;
import org.julclang.compiler.CompilerTestVm;
import org.julclang.compiler.JulcCompiler;
import org.julclang.compiler.OptimizationLevel;
import org.julclang.compiler.pir.ArrayLiteralFoldPass;
import org.julclang.compiler.pir.PirHelpers;
import org.julclang.compiler.pir.PirTerm;
import org.julclang.compiler.pir.PirType;
import org.julclang.compiler.pir.ValueLiteralFoldPass;
import org.julclang.core.BuiltinSemantics;
import org.julclang.core.Constant;
import org.julclang.core.DefaultFun;
import org.julclang.core.DefaultUni;
import org.julclang.core.PlutusData;
import org.julclang.core.Program;
import org.julclang.core.Term;
import org.julclang.stdlib.StdlibRegistry;
import org.julclang.vm.EvalOptions;
import org.julclang.vm.EvalResult;
import org.julclang.vm.JulcVm;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Plutus V3 at PV11 rejects some operands by their size: integers outside 2^262143, byte strings over 65,536 bytes, indices
 * and shifts that are no Int64. The VM is the oracle here, not {@link BuiltinSemantics}: whatever a call does when it runs, it
 * must still do after the optimizer. See adr/evidence/079/operand-limits.md for the pinned Plutus definitions.
 */
class BuiltinOperandLimitsTest {

    private static final JulcVm VM = CompilerTestVm.pv11();
    /** Without the builtin trace, which prints every operand in decimal. */
    private static final EvalOptions OPTIONS = EvalOptions.DEFAULT.withBuiltinTrace(false);
    /** A polymorphic builtin accepts hundreds of the lists of {@link #ordinary}; a few are enough. */
    private static final int MAX_LISTS = 12;
    private static final BigInteger INTEGER_LIMIT = BigInteger.ONE.shiftLeft(262_143);
    private static final BigInteger INT64_LIMIT = BigInteger.ONE.shiftLeft(63);

    /** Ordinary values of every kind, and the values on both sides of every limit. */
    static List<Constant> operands() {
        var out = new ArrayList<Constant>();
        for (var limit : List.of(INTEGER_LIMIT, INT64_LIMIT)) {
            out.add(Constant.integer(limit));
            out.add(Constant.integer(limit.subtract(BigInteger.ONE)));
            out.add(Constant.integer(limit.negate()));
            out.add(Constant.integer(limit.negate().subtract(BigInteger.ONE)));
        }
        // The end of constrData's Word64 and of replicateByte's length, the ends of CONSTR_TAG, and small values.
        for (var i : List.of(BigInteger.ONE.shiftLeft(64), BigInteger.ONE.shiftLeft(31))) {
            out.add(Constant.integer(i));
            out.add(Constant.integer(i.subtract(BigInteger.ONE)));
        }
        for (int i : new int[]{8_193, 8_192, 3, 0, -1}) out.add(Constant.integer(i));
        for (int length : new int[]{0, 3, 65_536, 65_537}) out.add(Constant.byteString(new byte[length]));
        for (int length : new int[]{3, 65_537}) out.add(Constant.string("a".repeat(length)));
        out.add(Constant.bool(true));
        out.add(Constant.unit());
        out.add(Constant.data(PlutusData.integer(1)));
        out.add(new Constant.ListConst(DefaultUni.DATA, List.of()));
        out.add(new Constant.ListConst(DefaultUni.pairOf(DefaultUni.DATA, DefaultUni.DATA), List.of()));
        out.add(new Constant.PairConst(Constant.data(PlutusData.integer(1)), Constant.data(PlutusData.integer(2))));
        return out;
    }

    static Term call(DefaultFun fun, List<Term> args) {
        Term call = Term.builtin(fun);
        for (int i = 0; i < BuiltinSemantics.find(fun).typeArity(); i++) call = Term.force(call);
        for (var arg : args) call = Term.apply(call, arg);
        return call;
    }

    /** One of the two terms, by a conditional the passes leave alone. */
    static Term choice(boolean condition, Term then, Term otherwise) {
        return Term.force(call(DefaultFun.IfThenElse,
                List.of(Term.const_(Constant.bool(condition)), Term.delay(then), Term.delay(otherwise))));
    }

    static Term discard(Term term) {
        return Term.apply(Term.lam("_", Term.const_(Constant.unit())), term);
    }

    static EvalResult run(Term term) {
        return VM.evaluate(Program.plutusV3(term), OPTIONS);
    }

    static void assertSameOutcome(String what, Term term) {
        var before = run(term);
        var after = run(new UplcOptimizer().optimize(term));
        assertEquals(before.isSuccess(), after.isSuccess(), what);
        assertEquals(before.traces(), after.traces(), what);
        if (before instanceof EvalResult.Success expected && expected.resultTerm() instanceof Term.Const
                && after instanceof EvalResult.Success actual) {
            assertEquals(expected.resultTerm(), actual.resultTerm(), what);
        }
    }

    /** One operand at a time takes every value, and the others an ordinary one the call accepts. */
    @ParameterizedTest
    @EnumSource(DefaultFun.class)
    void aCallKeepsItsOutcomeAtEveryLimit(DefaultFun fun) {
        int arity = BuiltinSemantics.find(fun).valueArity();
        for (var base : ordinary(fun)) {
            for (int position = 0; position < arity; position++) {
                for (var operand : operands()) {
                    var args = new ArrayList<Term>(base.stream().map(Term::const_).toList());
                    args.set(position, Term.const_(operand));
                    var call = call(fun, args);
                    var what = fun + ", operand " + position + ", " + name(operand);
                    assertSameOutcome(what + ", used", call);
                    assertSameOutcome(what + ", unused", discard(call));
                }
            }
        }
    }

    /** The result of every call, over the largest operands it accepts, as an operand of every builtin. */
    @Test
    void aNestedCallKeepsItsOutcome() {
        record Producer(Term call, Class<?> kind) {}
        var producers = new ArrayList<Producer>();
        var seen = new HashSet<String>();
        for (var fun : DefaultFun.values()) {
            int arity = BuiltinSemantics.find(fun).valueArity();
            // A polymorphic builtin returns one of its operands, which is an operand already.
            if (arity > 3 || BuiltinSemantics.find(fun).typeArity() > 0) continue;
            for (var args : tuples(arity)) {
                var call = call(fun, args.stream().map(Term::const_).toList());
                if (run(call) instanceof EvalResult.Success result && result.resultTerm() instanceof Term.Const(var c)
                        && (c instanceof Constant.IntegerConst(var i) && i.bitLength() > 62
                        || c instanceof Constant.ByteStringConst(var b) && b.length >= 65_536
                        || c instanceof Constant.StringConst(var s) && s.length() >= 65_536)
                        && seen.add(fun + name(c))) {
                    producers.add(new Producer(call, c.getClass()));
                    // Over conditionals it does not fold, so its result type decides what is made of it.
                    producers.add(new Producer(call(fun, args.stream().map(Term::const_).map(arg -> choice(true, arg, arg)).toList()), c.getClass()));
                }
            }
        }
        assertTrue(producers.size() > 15, "the producers must reach the limits: " + producers.size());
        for (var fun : DefaultFun.values()) {
            // A multiplication by every large scalar takes most of the time; the other tests have each once.
            if (fun == DefaultFun.Bls12_381_G1_scalarMul || fun == DefaultFun.Bls12_381_G2_scalarMul) continue;
            int arity = BuiltinSemantics.find(fun).valueArity();
            for (var base : ordinary(fun).stream().limit(2).toList()) {
                for (int position = 0; position < arity; position++) {
                    for (var producer : producers) {
                        // An operand of another kind fails before and after, and takes most of the time.
                        if (sized(base.get(position)) && producer.kind() != base.get(position).getClass()) continue;
                        var args = new ArrayList<Term>(base.stream().map(Term::const_).toList());
                        args.set(position, producer.call());
                        assertSameOutcome(fun + " of a call, operand " + position, discard(call(fun, args)));
                        // A conditional between them: its type is what both branches have.
                        var other = Term.const_(base.get(position));
                        args.set(position, choice(true, producer.call(), other));
                        assertSameOutcome(fun + " of a conditional, operand " + position, discard(call(fun, args)));
                        args.set(position, choice(false, other, producer.call()));
                        assertSameOutcome(fun + " of a conditional, operand " + position, discard(call(fun, args)));
                    }
                }
            }
        }
    }

    /** The producers' operands: the largest each kind accepts. */
    private static List<List<Constant>> tuples(int arity) {
        var kinds = List.of(Constant.integer(INTEGER_LIMIT.subtract(BigInteger.ONE)), Constant.integer(3),
                Constant.integer(INT64_LIMIT.subtract(BigInteger.ONE)), Constant.byteString(ones(65_536)),
                Constant.byteString(ones(65_537)), Constant.string("a".repeat(65_537)), Constant.bool(true));
        return tuples(arity, kinds);
    }

    /**
     * The lists of small operands {@code fun} accepts, found by trying: those of {@link #particular} for a builtin that takes
     * no list of simple values; none for a builtin that is in neither.
     */
    static List<List<Constant>> ordinary(DefaultFun fun) {
        int arity = BuiltinSemantics.find(fun).valueArity();
        var kinds = List.of(Constant.integer(2), Constant.byteString(new byte[3]), Constant.string("abc"),
                Constant.bool(true), Constant.unit(), Constant.data(PlutusData.integer(1)),
                new Constant.ListConst(DefaultUni.DATA, List.of()),
                new Constant.ListConst(DefaultUni.pairOf(DefaultUni.DATA, DefaultUni.DATA), List.of()),
                new Constant.PairConst(Constant.data(PlutusData.integer(1)), Constant.data(PlutusData.integer(2))));
        List<List<Constant>> lists = new ArrayList<>(particular(fun));
        lists.addAll(arity > 3 ? List.of(Collections.nCopies(arity, (Constant) Constant.data(PlutusData.integer(1))))
                : tuples(arity, kinds));
        return lists.stream()
                .filter(args -> run(call(fun, args.stream().map(Term::const_).toList())).isSuccess()).limit(MAX_LISTS).toList();
    }

    /** Operands for the builtins that need a key, a point, an array or a Value. */
    private static List<List<Constant>> particular(DefaultFun fun) {
        var two = Constant.integer(2);
        var bytes = Constant.byteString(new byte[3]);
        var value = new Constant.ValueConst(List.of());
        // The generator of secp256k1, compressed, and a signature of two small numbers: well-formed, and not valid.
        var key = HexFormat.of().parseHex("0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798");
        var signature = new byte[64];
        signature[31] = signature[63] = 1;
        return switch (fun) {
            case VerifyEd25519Signature -> List.of(List.of(Constant.byteString(new byte[32]), bytes, Constant.byteString(new byte[64])));
            case VerifyEcdsaSecp256k1Signature ->
                    List.of(List.of(Constant.byteString(key), Constant.byteString(new byte[32]), Constant.byteString(signature)));
            case VerifySchnorrSecp256k1Signature ->
                    List.of(List.of(Constant.byteString(Arrays.copyOfRange(key, 1, 33)), bytes, Constant.byteString(signature)));
            case InsertCoin -> List.of(List.of(bytes, bytes, two, value));
            case LookupCoin -> List.of(List.of(bytes, bytes, value));
            case ScaleValue -> List.of(List.of(two, value), List.of(two, new Constant.ValueConst(List.of(
                    new Constant.ValueConst.ValueEntry(new byte[3], List.of(
                            new Constant.ValueConst.TokenEntry(new byte[3], BigInteger.ONE)))))));
            case IndexArray -> List.of(List.of(new Constant.ArrayConst(DefaultUni.INTEGER, List.of(two)), Constant.integer(0)));
            case Bls12_381_G1_scalarMul -> List.of(List.of(two, point(DefaultFun.Bls12_381_G1_hashToGroup)));
            case Bls12_381_G2_scalarMul -> List.of(List.of(two, point(DefaultFun.Bls12_381_G2_hashToGroup)));
            case Bls12_381_G1_uncompress -> List.of(List.of(
                    result(call(DefaultFun.Bls12_381_G1_compress, List.of(Term.const_(point(DefaultFun.Bls12_381_G1_hashToGroup)))))));
            case Bls12_381_G2_uncompress -> List.of(List.of(
                    result(call(DefaultFun.Bls12_381_G2_compress, List.of(Term.const_(point(DefaultFun.Bls12_381_G2_hashToGroup)))))));
            default -> List.of();
        };
    }

    private static Constant point(DefaultFun hash) {
        var bytes = Term.const_(Constant.byteString(new byte[3]));
        return result(call(hash, List.of(bytes, bytes)));
    }

    private static Constant result(Term call) {
        return ((Term.Const) assertInstanceOf(EvalResult.Success.class, run(call)).resultTerm()).value();
    }

    private static List<List<Constant>> tuples(int arity, List<? extends Constant> kinds) {
        List<List<Constant>> out = List.of(List.of());
        for (int i = 0; i < arity; i++) {
            var next = new ArrayList<List<Constant>>();
            for (var prefix : out) {
                for (var kind : kinds) {
                    var args = new ArrayList<>(prefix);
                    args.add(kind);
                    next.add(args);
                }
            }
            out = next;
        }
        return out;
    }

    private static byte[] ones(int length) {
        var bytes = new byte[length];
        Arrays.fill(bytes, (byte) 0xff);
        return bytes;
    }

    static boolean sized(Constant c) {
        return c instanceof Constant.IntegerConst || c instanceof Constant.ByteStringConst || c instanceof Constant.StringConst;
    }

    static String name(Constant c) {
        return switch (c) {
            case Constant.IntegerConst(var i) -> "an integer of " + i.bitLength() + " bits, sign " + i.signum();
            case Constant.ByteStringConst(var b) -> b.length + " bytes";
            case Constant.StringConst(var s) -> s.length() + " characters";
            default -> c.getClass().getSimpleName();
        };
    }

    /** The term issue #358 reports: it fails when it runs. */
    @Test
    void anIndexThatIsNoInt64IsNotDropped() {
        var big = Term.const_(Constant.integer(BigInteger.ONE.shiftLeft(32)));
        var term = discard(call(DefaultFun.SliceByteString, List.of(
                call(DefaultFun.MultiplyInteger, List.of(big, big)), Term.const_(Constant.integer(1)),
                Term.const_(Constant.byteString(new byte[1])))));
        assertFalse(run(term).isSuccess());
        assertFalse(run(new UplcOptimizer().optimize(term)).isSuccess());
    }

    @Test
    void aComparisonOverTheLimitIsNotFolded() {
        for (var fun : List.of(DefaultFun.LessThanInteger, DefaultFun.LessThanEqualsInteger)) {
            var term = call(fun, List.of(Term.const_(Constant.integer(INTEGER_LIMIT)), Term.const_(Constant.integer(0))));
            assertFalse(run(new UplcOptimizer().optimize(term)).isSuccess(), fun.name());
        }
    }

    /** EqualsInteger has no limit, so it still folds. */
    @Test
    void whatHasNoLimitStillFolds() {
        var big = Term.const_(Constant.integer(INTEGER_LIMIT));
        assertEquals(Term.const_(Constant.bool(true)),
                new UplcOptimizer().optimize(call(DefaultFun.EqualsInteger, List.of(big, big))));
    }

    /** The largest operands a builtin accepts do not keep it from being folded or dropped. */
    @Test
    void whatIsAtItsLimitIsStillOptimized() {
        for (var integer : List.of(INTEGER_LIMIT.subtract(BigInteger.ONE), INTEGER_LIMIT.negate())) {
            var most = Term.const_(Constant.integer(integer));
            assertInstanceOf(Term.Const.class, new UplcOptimizer().optimize(
                    call(DefaultFun.LessThanInteger, List.of(most, Term.const_(Constant.integer(0))))));
        }
        var unit = Term.const_(Constant.unit());
        var longest = Term.const_(Constant.byteString(new byte[65_536]));
        assertEquals(unit, new UplcOptimizer().optimize(discard(call(DefaultFun.Sha2_256, List.of(longest)))));
        for (var index : List.of(INT64_LIMIT.subtract(BigInteger.ONE), INT64_LIMIT.negate())) {
            var last = Term.const_(Constant.integer(index));
            assertEquals(unit, new UplcOptimizer().optimize(
                    discard(call(DefaultFun.SliceByteString, List.of(last, last, longest)))));
        }
        // A hash fits wherever bytes are limited, and a length wherever an Int64 is taken.
        assertEquals(unit, new UplcOptimizer().optimize(discard(call(DefaultFun.Sha2_256,
                List.of(call(DefaultFun.Sha2_256, List.of(longest)))))));
        var length = call(DefaultFun.LengthOfByteString, List.of(Term.const_(Constant.byteString(new byte[70_000]))));
        assertEquals(unit, new UplcOptimizer().optimize(discard(
                call(DefaultFun.SliceByteString, List.of(length, length, longest)))));
    }

    /** The array fold reads an element's UTF-8 only where the builtin does. */
    @Test
    void theArrayFoldKeepsADecodeThatFails() {
        for (int length : new int[]{65_536, 65_537}) {
            PirTerm element = new PirTerm.Const(Constant.data(PlutusData.bytes("a".repeat(length).getBytes())));
            PirTerm nil = apply(DefaultFun.MkNilData, new PirTerm.Const(Constant.unit()));
            PirTerm read = apply(DefaultFun.IndexArray, apply(DefaultFun.ListToArray, apply(DefaultFun.MkCons, element, nil)),
                    new PirTerm.Const(Constant.integer(0)));
            PirTerm decoded = apply(DefaultFun.DecodeUtf8, apply(DefaultFun.UnBData, read));
            var folded = new ArrayLiteralFoldPass(CompilationContext.pv11Defaults(), null).lower(decoded).term();
            assertNotEquals(decoded, folded, "the array itself folds");
            assertEquals(length == 65_536, folded instanceof PirTerm.Const, length + " bytes");
        }
    }

    /** Drop's count is checked against zero, and no constant count passes that check unless the comparison accepts it. */
    @Test
    void aCountPastTheLimitFailsAtEveryLevel() {
        var source = """
                import java.math.BigInteger;
                import org.julclang.core.types.JulcList;
                class T {
                    static BigInteger run(JulcList<BigInteger> xs) {
                        JulcList<BigInteger> unused = xs.drop(new BigInteger("%s").longValue());
                        return BigInteger.ONE;
                    }
                }
                """;
        for (var level : OptimizationLevel.values()) {
            for (boolean past : new boolean[]{false, true}) {
                // 2^262143 - 1 has 78,913 digits, the least number past it as many.
                var count = past ? INTEGER_LIMIT : BigInteger.valueOf(3);
                var program = new JulcCompiler(StdlibRegistry.defaultRegistry(),
                        new CompilerOptions().setOptimizationLevel(level)).compileMethod(source.formatted(count), "run").program();
                assertEquals(!past, VM.evaluateWithArgs(program, List.of(PlutusData.list())).isSuccess(), level + " " + past);
            }
        }
    }

    /** A literal operand past {@code valueData}'s limit is left to fail, as the builtin does. */
    @Test
    void theValueFoldKeepsAnEncodeThatFails() {
        for (int size : new int[]{40_000, 40_001}) {
            var tokens = new ArrayList<Constant.ValueConst.TokenEntry>();
            for (int i = 0; i < size; i++) {
                tokens.add(new Constant.ValueConst.TokenEntry(new byte[]{(byte) (i >> 8), (byte) i}, BigInteger.ONE.shiftLeft(62)));
            }
            var value = new Constant.ValueConst(List.of(new Constant.ValueConst.ValueEntry(new byte[28], tokens)));
            var term = apply(DefaultFun.ValueData, new PirTerm.Const(value));
            var folded = new ValueLiteralFoldPass(CompilationContext.pv11Defaults(), null).lower(term).term();
            assertEquals(size == 40_000, folded instanceof PirTerm.Const, size + " tokens");
            assertEquals(size == 40_000, run(call(DefaultFun.ValueData, List.of(Term.const_(value)))).isSuccess());
        }
    }

    private static PirTerm apply(DefaultFun fun, PirTerm... args) {
        PirTerm call = new PirTerm.Builtin(fun);
        for (var arg : args) call = new PirTerm.App(call, arg);
        return call;
    }

    /** Programs a developer can write. They fail where nothing is optimized, so they fail at every level. */
    @Test
    void sourceProgramsFailAtEveryLevel() {
        String digits = "9".repeat(60_000); // 199,316 bits
        var unused = """
                import java.math.BigInteger;
                class T {
                    static BigInteger run(BigInteger x) {
                        BigInteger big = new BigInteger("%s").multiply(new BigInteger("%s"));
                        boolean unused = big.compareTo(BigInteger.ZERO) < 0;
                        return x;
                    }
                }
                """.formatted(digits, digits);
        var decided = """
                import java.math.BigInteger;
                class T {
                    static BigInteger run(BigInteger x) {
                        BigInteger big = new BigInteger("%s").multiply(new BigInteger("%s"));
                        return big.compareTo(BigInteger.ZERO) > 0 ? x : BigInteger.ZERO;
                    }
                }
                """.formatted(digits, digits);
        var slice = """
                import java.math.BigInteger;
                import org.julclang.stdlib.Builtins;
                class T {
                    static BigInteger run(BigInteger x) {
                        long index = 4611686018427387904L + 4611686018427387904L;
                        byte[] unused = Builtins.sliceByteString(index, 1, new byte[]{1});
                        return x;
                    }
                }
                """;
        // Its UTF-8 is read back with decodeUtf8, which takes at most 65,536 bytes.
        var element = """
                import java.math.BigInteger;
                import org.julclang.core.types.JulcArray;
                class T {
                    static BigInteger run(BigInteger x) {
                        JulcArray<String> array = JulcArray.of("%s");
                        return array.get(0).equals("a") ? BigInteger.ZERO : x;
                    }
                }
                """.formatted("a".repeat(65_537));
        for (var source : List.of(unused, decided, slice, element)) {
            for (var level : OptimizationLevel.values()) {
                var program = new JulcCompiler(StdlibRegistry.defaultRegistry(),
                        new CompilerOptions().setOptimizationLevel(level)).compileMethod(source, "run").program();
                var result = VM.evaluateWithArgs(program, List.of(PlutusData.integer(1)));
                assertFalse(result.isSuccess(), level + ":\n" + source.lines().skip(4).toList());
            }
        }
    }

    /** Which constant arithmetic is read in place, and so must not fail: the operand is bound if it is not. */
    @Test
    void constantArithmeticIsReadInPlaceOnlyWhereItCannotFail() {
        var one = integer(BigInteger.ONE);
        var long1 = integer(BigInteger.ONE.shiftLeft(100_000));
        var past = integer(INTEGER_LIMIT);
        assertTrue(inPlace(apply(DefaultFun.SubtractInteger, integer(BigInteger.ZERO), one)));
        assertTrue(inPlace(apply(DefaultFun.AddInteger, long1, long1)));
        assertFalse(inPlace(apply(DefaultFun.MultiplyInteger, long1, long1)));
        assertFalse(inPlace(apply(DefaultFun.AddInteger, apply(DefaultFun.MultiplyInteger, long1, long1), one)));
        assertFalse(inPlace(apply(DefaultFun.AddInteger, past, one)));
        assertFalse(inPlace(apply(DefaultFun.AddInteger, one, past)));
        // 2^(2^18), by 2^18 leaves that are one term.
        PirTerm shared = integer(BigInteger.TWO);
        for (int i = 0; i < 18; i++) shared = apply(DefaultFun.MultiplyInteger, shared, shared);
        assertFalse(inPlace(shared));
    }

    private static PirTerm integer(BigInteger value) {
        return new PirTerm.Const(Constant.integer(value));
    }

    private static boolean inPlace(PirTerm operand) {
        return !(PirHelpers.readOnce(operand, new PirType.IntegerType(), read -> read) instanceof PirTerm.Let);
    }

    /** A left operand that fails does so before the right one traces, though constant arithmetic is otherwise not bound. */
    @Test
    void constantArithmeticPastTheLimitFailsInItsOrder() {
        String digits = "9".repeat(60_000);
        var source = """
                import java.math.BigInteger;
                import org.julclang.stdlib.lib.ContextsLib;
                class T {
                    static BigInteger traced(BigInteger x) {
                        ContextsLib.trace("second");
                        return x;
                    }
                    static boolean run(BigInteger x) {
                        return new BigInteger("%s").multiply(new BigInteger("%s")).add(BigInteger.ONE)
                                .compareTo(traced(x)) > 0;
                    }
                }
                """.formatted(digits, digits);
        for (var level : OptimizationLevel.values()) {
            var program = new JulcCompiler(StdlibRegistry.defaultRegistry(),
                    new CompilerOptions().setOptimizationLevel(level)).compileMethod(source, "run").program();
            var result = VM.evaluateWithArgs(program, List.of(PlutusData.integer(1)));
            assertFalse(result.isSuccess(), level.toString());
            assertEquals(List.of(), result.traces(), level.toString());
        }
    }
}

package org.julclang.compiler.uplc.compact;

import org.julclang.compiler.CompilationContext;
import org.julclang.compiler.CompilerOptions;
import org.julclang.compiler.OptimizationLevel;
import org.julclang.core.Constant;
import org.julclang.core.DefaultFun;
import org.julclang.core.DefaultUni;
import org.julclang.core.PlutusData;
import org.julclang.core.Program;
import org.julclang.core.Term;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ADR-079's eligible program, at both sides of each limit. The limits are Plutus's, at {@code f92b7d7d}: 32 tags of a
 * constant's type and 1,024 fields of a {@code constr} ({@code mbHeader}, {@code mbConstr}), 32 bytes of a Value's key
 * ({@code maxKeyLen}) and a signed 128-bit quantity ({@code Quantity}).
 */
class LedgerEligibilityTest {

    private static final CompilationContext CONTEXT =
            CompilationContext.resolve(new CompilerOptions().setOptimizationLevel(OptimizationLevel.PV11_COMPACT));
    private static final Term ONE = Term.const_(Constant.integer(1));

    @Test
    void theLimitsAreTheTargets() {
        var limits = CONTEXT.resolvedTarget().featureProfile().decodeLimits();
        assertEquals(32, limits.constantTypeHeader());
        assertEquals(1_024, limits.constructorFields());
        assertEquals(32, LedgerEligibility.MAX_VALUE_KEY_BYTES);
        assertEquals(127, LedgerEligibility.MAX_VALUE_QUANTITY_BITS);
    }

    @Test
    void everyAllowedConstantIsEligible() {
        eligible(Constant.integer(1));
        eligible(Constant.integer(BigInteger.ONE.shiftLeft(262_143).negate()));
        eligible(Constant.byteString(new byte[65_537]));
        eligible(Constant.byteString(new byte[0]));
        eligible(Constant.string("é😀"));
        eligible(Constant.unit());
        eligible(Constant.bool(true));
        eligible(Constant.data(new PlutusData.ConstrData(2, List.of(new PlutusData.IntData(BigInteger.TEN),
                new PlutusData.BytesData(new byte[100])))));
        eligible(new Constant.ListConst(DefaultUni.DATA, List.of()));
        eligible(new Constant.ListConst(DefaultUni.INTEGER, List.of(Constant.integer(1), Constant.integer(2))));
        eligible(new Constant.PairConst(Constant.integer(1), new Constant.ListConst(DefaultUni.DATA, List.of())));
        eligible(new Constant.ListConst(DefaultUni.pairOf(DefaultUni.DATA, DefaultUni.DATA), List.of()));
        eligible(new Constant.ArrayConst(DefaultUni.DATA, List.of(Constant.data(new PlutusData.IntData(BigInteger.ONE)))));
        eligible(value(entry(new byte[32], token(new byte[32], BigInteger.ONE.shiftLeft(127).subtract(BigInteger.ONE)))));
        eligible(value(entry(new byte[0], token(new byte[0], BigInteger.ONE.shiftLeft(127).negate()))));
        eligible(value());
        eligible(value(entry(new byte[] {1}, token(new byte[] {1}, BigInteger.ONE), token(new byte[] {(byte) 0x80}, BigInteger.ONE)),
                entry(new byte[] {(byte) 0x80}, token(new byte[0], BigInteger.ONE))));
        eligible(new Constant.ListConst(new DefaultUni.ProtoValue(), List.of(value())));
    }

    @Test
    void aValueThatPlutusDoesNotDecodeIsNot() {
        var one = token(new byte[0], BigInteger.ONE);
        for (var value : List.of(value(entry(new byte[33], one)), value(entry(new byte[1], token(new byte[33], BigInteger.ONE))),
                value(entry(new byte[1], token(new byte[0], BigInteger.ZERO))), value(entry(new byte[1])),
                value(entry(new byte[1], token(new byte[0], BigInteger.ONE.shiftLeft(127)))),
                value(entry(new byte[1], token(new byte[0], BigInteger.ONE.shiftLeft(127).negate().subtract(BigInteger.ONE)))),
                value(entry(new byte[] {2}, one), entry(new byte[] {1}, one)), value(entry(new byte[1], one), entry(new byte[1], one)),
                value(entry(new byte[] {(byte) 0x80}, one), entry(new byte[] {1}, one)),
                value(entry(new byte[1], token(new byte[] {2}, BigInteger.ONE), token(new byte[] {1}, BigInteger.ONE))),
                value(entry(new byte[1], one, one)))) {
            ineligible(value, "a Value constant that Plutus does not decode");
            ineligible(new Constant.ListConst(new DefaultUni.ProtoValue(), List.of(value)), "a Value constant that Plutus does not decode");
            ineligible(new Constant.PairConst(Constant.unit(), value), "a Value constant that Plutus does not decode");
            ineligible(new Constant.ArrayConst(new DefaultUni.ProtoValue(), List.of(value)), "a Value constant that Plutus does not decode");
        }
    }

    @Test
    void aTypeWithoutLiteralsOrOfAnotherKindIsNot() {
        var reason = "a constant of an ill-kinded type or of a type with no literals";
        var g1 = new Constant.Bls12_381_G1Element(new byte[48]);
        ineligible(g1, reason);
        ineligible(new Constant.Bls12_381_G2Element(new byte[96]), reason);
        ineligible(new Constant.Bls12_381_MlResult(new byte[576]), reason);
        ineligible(new Constant.PairConst(Constant.integer(1), g1), reason);
        for (DefaultUni type : List.of(new DefaultUni.ProtoList(), new DefaultUni.ProtoPair(), new DefaultUni.ProtoArray(),
                new DefaultUni.Apply(new DefaultUni.ProtoPair(), DefaultUni.INTEGER), DefaultUni.listOf(new DefaultUni.ProtoList()),
                new DefaultUni.Apply(DefaultUni.INTEGER, DefaultUni.INTEGER), new DefaultUni.Apply(new DefaultUni.ProtoList(), new DefaultUni.ProtoPair()),
                new DefaultUni.Bls12_381_G1_Element(), new DefaultUni.Bls12_381_G2_Element(),
                DefaultUni.pairOf(DefaultUni.INTEGER, new DefaultUni.Bls12_381_MlResult()))) {
            ineligible(new Constant.ListConst(type, List.of()), reason);
            ineligible(new Constant.ArrayConst(type, List.of()), reason);
        }
    }

    @Test
    void anElementOfAnotherTypeIsNot() {
        ineligible(new Constant.ListConst(DefaultUni.DATA, List.of(Constant.integer(0))), "a list constant with an element of another type");
        ineligible(new Constant.ArrayConst(DefaultUni.DATA, List.of(Constant.integer(0))), "an array constant with an element of another type");
        ineligible(new Constant.ListConst(DefaultUni.listOf(DefaultUni.INTEGER),
                List.of(new Constant.ListConst(DefaultUni.BOOL, List.of()))), "a list constant with an element of another type");
    }

    @Test
    void theTypeHeaderLimit() {
        // A list type is two tags and integer one, so 15 lists of integers are 31 tags and 16 are 33.
        eligible(new Constant.ListConst(lists(14), List.of()));
        refused(Term.const_(new Constant.ListConst(lists(15), List.of())));
        assertTrue(problem(Term.const_(new Constant.ListConst(lists(500), List.of()))).isPresent());
    }

    @Test
    void theConstructorFieldLimit() {
        assertTrue(problem(new Term.Constr(0, Collections.nCopies(1_024, ONE))).isEmpty());
        refused(new Term.Constr(0, Collections.nCopies(1_025, ONE)));
        assertTrue(problem(new Term.Constr(-1, List.of())).isEmpty(), "a Word64 tag past 63 bits");
        assertTrue(problem(new Term.Case(ONE, Collections.nCopies(1_025, ONE))).isEmpty(), "branches have no limit");
    }

    /** What a decoder would read as something else: a lone surrogate, which UTF-8 has no form of. */
    @Test
    void aConstantThatChangesWhenItIsEncodedIsNot() {
        refused(Term.const_(Constant.string("\uD800")));
        refused(Term.const_(Constant.string("a\uDC00b")));
    }

    @Test
    void anOpenProgramIsNot() {
        for (var term : List.of(Term.var(1), Term.lam("x", Term.var(2)), Term.delay(Term.var(1)), Term.var(0),
                Term.lam("x", Term.var(0)), Term.apply(Term.lam("x", Term.var(1)), Term.var(1)))) {
            assertEquals("a free variable", problem(term).orElseThrow(), term.toString());
        }
        assertTrue(problem(Term.lam("x", Term.delay(Term.lam("y", Term.apply(Term.var(1), Term.var(2)))))).isEmpty());
    }

    @Test
    void aProgramOfAnotherVersionIsNot() {
        assertTrue(LedgerEligibility.problem(new Program(1, 0, 0, ONE), CONTEXT).isPresent());
    }

    /** Wherever the part stands that the ledger refuses, the whole program is ineligible: each rule could drop it. */
    @Test
    void aRefusedPartAnywhereMakesTheProgramIneligible() {
        Term bad = Term.const_(new Constant.Bls12_381_G1Element(new byte[48]));
        for (var term : List.of(Term.lam("x", bad), Term.delay(bad), Term.force(bad), Term.apply(bad, ONE), Term.apply(ONE, bad),
                new Term.Constr(0, List.of(ONE, bad)), new Term.Case(bad, List.of(ONE)), new Term.Case(ONE, List.of(ONE, bad)),
                Term.apply(Term.builtin(DefaultFun.Bls12_381_G1_neg), bad))) {
            assertTrue(problem(term).isPresent(), term.toString());
        }
    }

    /** I11: deep terms need no Java stack, and a deep Data constant is refused by a fixed depth. */
    @Test
    void deepProgramsAreDecidedWithoutTheStack() throws InterruptedException {
        Term deep = ONE;
        for (int i = 0; i < 100_000; i++) deep = Term.apply(Term.lam("x", deep), ONE);
        Term term = deep;
        PlutusData data = new PlutusData.IntData(BigInteger.ONE);
        for (int i = 0; i < 100_000; i++) data = new PlutusData.ListData(List.of(data));
        var constant = Constant.data(data);
        var failure = new Throwable[1];
        var thread = new Thread(null, () -> {
            try {
                assertTrue(problem(term).isEmpty());
                ineligible(constant, "a Data constant nested deeper than 256");
            } catch (Throwable e) {
                failure[0] = e;
            }
        }, "small stack", 256 << 10);
        thread.start();
        thread.join();
        if (failure[0] != null) throw new AssertionError(failure[0]);
        eligible(Constant.data(nested(256)));
        ineligible(Constant.data(nested(257)), "a Data constant nested deeper than 256");
    }

    private static PlutusData nested(int depth) {
        PlutusData data = new PlutusData.IntData(BigInteger.ONE);
        for (int i = 1; i < depth; i++) {
            data = switch (i % 3) {
                case 0 -> new PlutusData.ListData(List.of(data));
                case 1 -> new PlutusData.ConstrData(0, List.of(new PlutusData.IntData(BigInteger.TWO), data));
                default -> new PlutusData.MapData(List.of(new PlutusData.Pair(new PlutusData.IntData(BigInteger.TWO), data)));
            };
        }
        return data;
    }

    private static DefaultUni lists(int depth) {
        DefaultUni type = DefaultUni.INTEGER;
        for (int i = 0; i < depth; i++) type = DefaultUni.listOf(type);
        return type;
    }

    private static Constant.ValueConst value(Constant.ValueConst.ValueEntry... entries) {
        return new Constant.ValueConst(List.of(entries));
    }

    private static Constant.ValueConst.ValueEntry entry(byte[] policy, Constant.ValueConst.TokenEntry... tokens) {
        return new Constant.ValueConst.ValueEntry(policy, List.of(tokens));
    }

    private static Constant.ValueConst.TokenEntry token(byte[] name, BigInteger quantity) {
        return new Constant.ValueConst.TokenEntry(name, quantity);
    }

    private static java.util.Optional<String> problem(Term term) {
        return LedgerEligibility.problem(Program.plutusV3(term), CONTEXT);
    }

    private static void eligible(Constant constant) {
        assertEquals(java.util.Optional.empty(), problem(Term.const_(constant)), constant.type().toString());
    }

    private static void ineligible(Constant constant, String reason) {
        assertEquals(reason, problem(Term.const_(constant)).orElse("eligible"), constant.type().toString());
    }

    private static void refused(Term term) {
        assertTrue(problem(term).orElse("eligible").startsWith("its FLAT encoding"), problem(term).orElse("eligible"));
    }
}

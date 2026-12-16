package org.julclang.compiler.uplc.compact;

import org.julclang.compiler.CompactReport;
import org.julclang.compiler.CompilationContext;
import org.julclang.compiler.CompilerOptions;
import org.julclang.compiler.OptimizationLevel;
import org.julclang.core.Constant;
import org.julclang.core.DefaultFun;
import org.julclang.core.DefaultUni;
import org.julclang.core.PlutusData;
import org.julclang.core.Program;
import org.julclang.core.Term;
import org.julclang.core.flat.UplcFlatEncoder;
import org.julclang.core.flat.UplcFlatDecoder;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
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
                ineligible(constant, "a Data constant nested deeper than 64");
            } catch (Throwable e) {
                failure[0] = e;
            }
        }, "small stack", 256 << 10);
        thread.start();
        thread.join();
        if (failure[0] != null) throw new AssertionError(failure[0]);
        eligible(Constant.data(nested(64)));
        ineligible(Constant.data(nested(65)), "a Data constant nested deeper than 64");
    }

    /**
     * The public phase is given what any compilation made, so it must answer whatever a constant is nested in: on little
     * stack, and for types that share their parts in little time. It encodes no such program.
     */
    @Test
    void constantsNestedTooDeeplyAreReportedWithoutTheStack() throws InterruptedException {
        PlutusData data = new PlutusData.IntData(BigInteger.ONE);
        for (int i = 0; i < 60_000; i++) data = new PlutusData.ListData(List.of(data));
        Constant pairs = Constant.integer(1);
        for (int i = 0; i < 60_000; i++) pairs = new Constant.PairConst(pairs, Constant.unit());
        Constant shared = Constant.integer(1);
        DefaultUni sharedType = DefaultUni.INTEGER;
        for (int i = 0; i < 60; i++) {
            shared = new Constant.PairConst(shared, shared);
            sharedType = DefaultUni.pairOf(sharedType, sharedType);
        }
        Constant lists = Constant.integer(1);
        for (int i = 0; i < 60_000; i++) lists = new Constant.ListConst(DefaultUni.INTEGER, List.of(lists));
        Constant mixed = Constant.integer(1);
        for (int i = 0; i < 80; i++) {
            for (int j = 0; j < 40; j++) mixed = new Constant.PairConst(mixed, Constant.unit());
            mixed = new Constant.ListConst(DefaultUni.INTEGER, List.of(mixed));
        }
        Constant sharedLists = Constant.integer(1);
        for (int i = 0; i < 60; i++) sharedLists = new Constant.ListConst(DefaultUni.INTEGER, List.of(sharedLists, sharedLists));
        PlutusData sharedData = new PlutusData.IntData(BigInteger.ONE);
        for (int i = 0; i < 60; i++) sharedData = new PlutusData.ListData(List.of(sharedData, sharedData));
        var constants = List.of(mixed, sharedLists, Constant.data(sharedData), new Constant.ListConst(lists(60_000), List.of()), pairs, shared,
                new Constant.ListConst(sharedType, List.of()), new Constant.ListConst(DefaultUni.INTEGER, List.of(pairs)), lists,
                Constant.data(data), new Constant.ListConst(DefaultUni.DATA, List.of(Constant.data(data))));
        var failure = new Throwable[1];
        var thread = new Thread(null, () -> {
            try {
                for (var constant : constants) {
                    var program = Program.plutusV3(Term.apply(Term.lam("x", Term.var(1)), Term.const_(constant)));
                    var context = CompilationContext.resolve(new CompilerOptions().setOptimizationLevel(OptimizationLevel.PV11_COMPACT));
                    assertSame(program, CompactPhase.run(program, context));
                    var report = context.compactReport();
                    assertEquals(CompactReport.Emitted.PV11_SAFE, report.emitted());
                    assertTrue(report.ineligible().contains("nested") || report.ineligible().contains("too large"), report.ineligible());
                    assertNull(report.safe());
                    var candidate = CompactPhase.compare(Program.plutusV3(ONE), program, List.of(), context);
                    assertEquals(CompactReport.Emitted.PV11_SAFE, candidate.emitted());
                    assertNull(candidate.compact());
                    // Beside a free variable too, whichever is met first.
                    for (var open : List.of(Term.apply(Term.const_(constant), Term.var(1)), Term.apply(Term.var(1), Term.const_(constant)))) {
                        assertSame(open, CompactPhase.run(Program.plutusV3(open), context).term());
                        assertEquals(report.ineligible(), context.compactReport().ineligible());
                        assertNull(context.compactReport().safe());
                    }
                    var old = new Program(1, 0, 0, program.term());
                    assertSame(old, CompactPhase.run(old, context));
                    assertEquals("a program of another version", context.compactReport().ineligible());
                }
            } catch (Throwable e) {
                failure[0] = e;
            }
        }, "small stack", 256 << 10);
        thread.start();
        thread.join(60_000);
        assertTrue(!thread.isAlive(), "takes the time of the type written out");
        if (failure[0] != null) throw new AssertionError(failure[0]);
    }

    /** What is eligible is encoded, decoded and compared by what recurses, so all of that fits on a small stack too. */
    @Test
    void whatIsJustEligibleTakesLittleStack() throws InterruptedException {
        // The deepest types that Plutus decodes, around the deepest Data.
        Constant lists = Constant.data(nested(64));
        DefaultUni type = DefaultUni.DATA;
        for (int i = 0; i < 4; i++) {
            lists = new Constant.ListConst(type, List.of(lists, lists));
            type = DefaultUni.listOf(type);
        }
        Constant pairs = Constant.data(nested(64));
        for (int i = 0; i < 6; i++) pairs = new Constant.PairConst(pairs, Constant.data(nested(63)));
        Constant deep = Constant.data(nested(64));
        DefaultUni deepType = DefaultUni.DATA;
        for (int i = 0; i < 14; i++) {
            deep = new Constant.ListConst(deepType, List.of(deep));
            deepType = DefaultUni.listOf(deepType);
        }
        PlutusData narrow = new PlutusData.IntData(BigInteger.ZERO);
        for (int i = 1; i < 64; i++) narrow = new PlutusData.ListData(List.of(narrow));
        var constants = List.of(lists, pairs, deep, Constant.data(narrow), Constant.data(nested(64)), Constant.data(maps(64)),
                // Equal, and not the same object: what a rule compares is compared without the stack too.
                new Constant.PairConst(Constant.data(maps(64)), Constant.data(maps(64))));
        var failure = new Throwable[1];
        var thread = new Thread(null, () -> {
            try {
                for (var constant : constants) {
                    var context = CompilationContext.resolve(new CompilerOptions().setOptimizationLevel(OptimizationLevel.PV11_COMPACT));
                    CompactPhase.run(Program.plutusV3(Term.apply(Term.lam("x", Term.var(1)), Term.const_(constant))), context);
                    assertNull(context.compactReport().ineligible());
                }
                var context = CompilationContext.resolve(new CompilerOptions().setOptimizationLevel(OptimizationLevel.PV11_COMPACT));
                CompactPhase.run(Program.plutusV3(new Term.Constr(0, Collections.nCopies(4, Term.apply(
                        Term.builtin(DefaultFun.UnMapData), Term.const_(Constant.data(maps(64))))))), context);
                var apart = new java.util.ArrayList<Term>();
                for (int i = 0; i < 4; i++) {
                    apart.add(Term.apply(Term.apply(Term.builtin(DefaultFun.EqualsData), Term.const_(Constant.data(maps(64)))),
                            Term.const_(Constant.data(maps(64)))));
                }
                CompactPhase.run(Program.plutusV3(new Term.Constr(0, apart)), context);
                assertNull(context.compactReport().ineligible());
            } catch (Throwable e) {
                failure[0] = e;
            }
        }, "small stack", 256 << 10);
        thread.start();
        thread.join();
        if (failure[0] != null) throw new AssertionError(failure[0]);
    }

    private static PlutusData maps(int depth) {
        PlutusData data = new PlutusData.IntData(BigInteger.valueOf(42));
        for (int i = 1; i < depth; i++) data = new PlutusData.MapData(List.of(new PlutusData.Pair(new PlutusData.IntData(BigInteger.valueOf(i)), data)));
        return data;
    }

    /** Each of two terms that differ in one thing, whatever it is in, is told from the other; and each is the same as its copy. */
    @Test
    void theRoundTripComparesEverything() {
        var programs = new java.util.ArrayList<Term>();
        for (var constant : List.of(Constant.integer(1), Constant.integer(2), Constant.byteString(new byte[] {1}), Constant.byteString(new byte[0]),
                Constant.string("a"), Constant.string("b"), Constant.unit(), Constant.bool(true), Constant.bool(false),
                new Constant.ListConst(DefaultUni.INTEGER, List.of()), new Constant.ListConst(DefaultUni.DATA, List.of()),
                new Constant.ListConst(DefaultUni.listOf(DefaultUni.INTEGER), List.of()), new Constant.ListConst(DefaultUni.listOf(DefaultUni.DATA), List.of()),
                new Constant.ListConst(DefaultUni.arrayOf(DefaultUni.INTEGER), List.of()),
                new Constant.ListConst(DefaultUni.INTEGER, List.of(Constant.integer(1))), new Constant.ListConst(DefaultUni.INTEGER, List.of(Constant.integer(2))),
                new Constant.ListConst(DefaultUni.INTEGER, List.of(Constant.integer(1), Constant.integer(1))),
                new Constant.ArrayConst(DefaultUni.INTEGER, List.of(Constant.integer(1))), new Constant.ArrayConst(DefaultUni.INTEGER, List.of()),
                new Constant.ArrayConst(DefaultUni.DATA, List.of()),
                new Constant.PairConst(Constant.integer(1), Constant.integer(2)), new Constant.PairConst(Constant.integer(2), Constant.integer(1)),
                new Constant.PairConst(Constant.integer(1), Constant.integer(1)),
                value(entry(new byte[] {1}, token(new byte[0], BigInteger.ONE))), value(entry(new byte[] {1}, token(new byte[0], BigInteger.TWO))), value(),
                Constant.data(new PlutusData.IntData(BigInteger.ONE)), Constant.data(new PlutusData.IntData(BigInteger.TWO)),
                Constant.data(new PlutusData.BytesData(new byte[] {1})), Constant.data(new PlutusData.BytesData(new byte[] {2})),
                Constant.data(new PlutusData.ListData(List.of())), Constant.data(new PlutusData.MapData(List.of())),
                Constant.data(new PlutusData.ConstrData(0, List.of())), Constant.data(new PlutusData.ConstrData(1, List.of())),
                Constant.data(new PlutusData.ListData(List.of(maps(1)))), Constant.data(new PlutusData.ListData(List.of(maps(1), maps(1)))),
                Constant.data(new PlutusData.ConstrData(0, List.of(maps(1)))), Constant.data(new PlutusData.ConstrData(0, List.of(maps(2)))),
                Constant.data(maps(2)), Constant.data(maps(3)),
                Constant.data(new PlutusData.MapData(List.of(new PlutusData.Pair(maps(1), maps(1))))),
                Constant.data(new PlutusData.MapData(List.of(new PlutusData.Pair(maps(1), maps(2))))),
                Constant.data(new PlutusData.MapData(List.of(new PlutusData.Pair(maps(2), maps(1))))))) {
            programs.add(Term.const_(constant));
        }
        Term y = Term.lam("x", Term.lam("y", Term.var(1)));
        Term x = Term.lam("x", Term.lam("y", Term.var(2)));
        programs.addAll(List.of(x, y, Term.lam("x", Term.var(1)), Term.delay(x), Term.force(x), Term.apply(x, y), Term.apply(y, x),
                Term.apply(x, x), Term.error(),
                Term.builtin(DefaultFun.AddInteger), Term.builtin(DefaultFun.SubtractInteger), new Term.Constr(0, List.of()),
                new Term.Constr(1, List.of()), new Term.Constr(0, List.of(x)), new Term.Constr(0, List.of(y)), new Term.Constr(0, List.of(x, y)),
                new Term.Case(x, List.of()), new Term.Case(y, List.of()), new Term.Case(x, List.of(x)), new Term.Case(x, List.of(y)),
                new Term.Case(x, List.of(x, y)), Term.delay(y), Term.force(y)));
        for (int i = 0; i < programs.size(); i++) {
            for (int j = 0; j < programs.size(); j++) {
                var one = programs.get(i);
                assertEquals(i == j, SameTerm.same(one, programs.get(j)), one + " and " + programs.get(j));
            }
            var copy = UplcFlatDecoder.decodeProgram(UplcFlatEncoder.encodeProgram(Program.plutusV3(programs.get(i)))).term();
            assertTrue(SameTerm.same(programs.get(i), copy), copy.toString());
        }
        assertTrue(SameTerm.same(x, Term.lam("other", Term.lam("names", Term.var(2)))));
    }

    /** A part that stands at two depths is looked at once, and counts for the deeper one all the same. */
    @Test
    void aSharedPartCountsForWhereItStandsDeepest() {
        PlutusData shared = nested(40);
        PlutusData data = shared;
        for (int i = 0; i < 30; i++) data = new PlutusData.ListData(List.of(data));
        for (var fields : List.of(List.of(shared, data), List.of(data, shared))) {
            ineligible(Constant.data(new PlutusData.ListData(fields)), "a Data constant nested deeper than 64");
        }
        Constant part = Constant.integer(1);
        for (int i = 0; i < 40; i++) part = new Constant.ListConst(DefaultUni.INTEGER, List.of(part));
        Constant list = part;
        for (int i = 0; i < 30; i++) list = new Constant.ListConst(DefaultUni.INTEGER, List.of(list));
        for (var values : List.of(List.of(part, list), List.of(list, part))) {
            ineligible(new Constant.ListConst(DefaultUni.INTEGER, values), "a constant nested too deeply");
        }
        // The same through what is not a list: pairs, constructors and maps.
        Constant mixed = Constant.integer(1);
        for (int i = 0; i < 20; i++) mixed = new Constant.ListConst(DefaultUni.INTEGER, List.of(new Constant.PairConst(mixed, Constant.unit())));
        Constant around = mixed;
        for (int i = 0; i < 15; i++) around = new Constant.ListConst(DefaultUni.INTEGER, List.of(new Constant.PairConst(Constant.unit(), around)));
        ineligible(new Constant.ListConst(DefaultUni.INTEGER, List.of(mixed, around)), "a constant nested too deeply");
    }

    /** The size counts what a part holds, and as often as it stands there: 66,667 trees of units are 8 KB, and this leaf 64 MB. */
    @Test
    void theSizeOfAConstantIsOfWhatItHolds() {
        Constant tree = Constant.unit();
        for (int i = 0; i < 3; i++) tree = new Constant.PairConst(tree, tree);
        eligible(new Constant.ListConst(tree.type(), Collections.nCopies(66_667, tree)));
        PlutusData leaf = new PlutusData.BytesData(new byte[8_192]);
        for (int i = 0; i < 13; i++) leaf = new PlutusData.ListData(List.of(leaf, leaf));
        ineligible(Constant.data(leaf), "its constants are too large");
        for (var large : List.of(Constant.byteString(new byte[4_100_000]), Constant.string("a".repeat(4_100_000)),
                Constant.data(new PlutusData.BytesData(new byte[4_100_000])),
                value(entry(new byte[4_100_000], token(new byte[1], BigInteger.ONE))),
                value(entry(new byte[1], token(new byte[4_100_000], BigInteger.ONE))),
                value(entry(new byte[1], token(new byte[1], BigInteger.ONE.shiftLeft(33_000_000)))),
                Constant.string("\u20AC".repeat(1_400_000)), Constant.integer(BigInteger.ONE.shiftLeft(33_000_000)),
                Constant.data(new PlutusData.ConstrData(BigInteger.ONE.shiftLeft(33_000_000), List.of())),
                Constant.data(new PlutusData.IntData(BigInteger.ONE.shiftLeft(33_000_000))),
                new Constant.Bls12_381_G1Element(new byte[4_100_000]), new Constant.Bls12_381_G2Element(new byte[4_100_000]),
                new Constant.Bls12_381_MlResult(new byte[4_100_000]),
                new Constant.PairConst(Constant.unit(), Constant.byteString(new byte[4_100_000])),
                new Constant.PairConst(Constant.byteString(new byte[4_100_000]), Constant.unit()))) {
            ineligible(large, "its constants are too large");
        }
        // Payload that is no leaf's, and a table of tokens that stands under many policies.
        PlutusData tagged = new PlutusData.ConstrData(BigInteger.ONE.shiftLeft(65_535), List.of());
        for (int i = 0; i < 18; i++) tagged = new PlutusData.ListData(List.of(tagged, tagged));
        ineligible(Constant.data(tagged), "its constants are too large");
        var tokens = new java.util.ArrayList<Constant.ValueConst.TokenEntry>();
        for (int i = 0; i < 4_096; i++) tokens.add(token(new byte[] {(byte) (i >> 8), (byte) i}, BigInteger.ONE));
        var entries = new java.util.ArrayList<Constant.ValueConst.ValueEntry>();
        var table = List.copyOf(tokens); // one list, which each entry would copy otherwise
        for (int i = 0; i < 4_096; i++) entries.add(new Constant.ValueConst.ValueEntry(new byte[] {(byte) (i >> 8), (byte) i}, table));
        assertSame(entries.get(0).tokens(), entries.get(1).tokens());
        ineligible(new Constant.ValueConst(entries), "its constants are too large");
        // Two parts that are small enough alone, in everything that has two.
        Constant part = Constant.byteString(new byte[2_500_000]);
        PlutusData inside = new PlutusData.BytesData(new byte[2_500_000]);
        PlutusData one = new PlutusData.IntData(BigInteger.ONE);
        for (var two : List.of(new Constant.PairConst(part, part), new Constant.ListConst(DefaultUni.BYTESTRING, List.of(part, part)),
                new Constant.ArrayConst(DefaultUni.BYTESTRING, List.of(part, part)),
                Constant.data(new PlutusData.ConstrData(0, List.of(inside, inside))), Constant.data(new PlutusData.ListData(List.of(inside, inside))),
                Constant.data(new PlutusData.MapData(List.of(new PlutusData.Pair(inside, inside)))),
                Constant.data(new PlutusData.MapData(List.of(new PlutusData.Pair(inside, one), new PlutusData.Pair(one, inside)))),
                Constant.data(new PlutusData.MapData(List.of(new PlutusData.Pair(inside, one), new PlutusData.Pair(inside, one)))),
                Constant.data(new PlutusData.MapData(List.of(new PlutusData.Pair(one, inside), new PlutusData.Pair(one, inside)))))) {
            ineligible(two, "its constants are too large");
        }
        // A tree of pairs has a type as large as itself.
        Constant pairs = Constant.unit();
        for (int i = 0; i < 8; i++) pairs = new Constant.PairConst(pairs, pairs);
        ineligible(pairs, "a constant nested too deeply");
        // What stands in many places of the term is read there only until there is too much of it.
        Term shared = Term.const_(Constant.byteString(new byte[2_500_000]));
        for (int i = 0; i < 40; i++) shared = new Term.Constr(0, List.of(shared, shared));
        assertEquals("its constants are too large", problem(shared).orElseThrow());
        // A type is written wherever its constant stands.
        DefaultUni wide = DefaultUni.INTEGER;
        for (int i = 0; i < 100; i++) wide = DefaultUni.listOf(wide);
        var typed = Term.const_(new Constant.ListConst(wide, List.of()));
        assertEquals("its constants are too large", problem(new Term.Case(ONE, Collections.nCopies(262_144, typed))).orElseThrow());
        assertEquals("its constants are too large", problem(Term.const_(Constant.data(
                new PlutusData.ListData(Collections.nCopies(4_000_001, new PlutusData.IntData(BigInteger.ONE)))))).orElseThrow());
        // All of a program's constants together, since each is written where it stands.
        Term half = Term.const_(Constant.byteString(new byte[2_500_000]));
        var twice = Program.plutusV3(new Term.Constr(0, List.of(half, half)));
        assertEquals("its constants are too large", LedgerEligibility.problem(twice, CONTEXT).orElseThrow());
        var context = CompilationContext.resolve(new CompilerOptions().setOptimizationLevel(OptimizationLevel.PV11_COMPACT));
        CompactPhase.run(twice, context);
        assertNull(context.compactReport().safe());
    }

    /** I6: the smaller, PV11_SAFE's on a tie, and never an ineligible one; each is measured. */
    @Test
    void theSmallerEligibleProgramIsChosen() {
        var small = Program.plutusV3(Term.const_(Constant.unit()));
        var tied = Program.plutusV3(Term.const_(Constant.bool(true)));
        var other = Program.plutusV3(Term.const_(Constant.bool(false)));
        var large = Program.plutusV3(Term.lam("x", Term.const_(Constant.string("large"))));
        var open = Program.plutusV3(Term.var(1));
        assertEquals(CompactReport.Emitted.COMPACT, CompactPhase.compare(large, small, List.of(), CONTEXT).emitted());
        assertEquals(CompactReport.Emitted.PV11_SAFE, CompactPhase.compare(small, large, List.of(), CONTEXT).emitted());
        assertEquals(CompactReport.Emitted.PV11_SAFE, CompactPhase.compare(tied, other, List.of(), CONTEXT).emitted());
        var refused = CompactPhase.compare(large, open, List.of(), CONTEXT);
        assertEquals(CompactReport.Emitted.PV11_SAFE, refused.emitted());
        assertEquals("a free variable", refused.ineligible());
        assertEquals(CompactPhase.size(large), refused.safe());
        assertEquals(CompactPhase.size(open), refused.compact());
        assertEquals(CompactPhase.size(small), CompactPhase.compare(large, small, List.of(), CONTEXT).compact());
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

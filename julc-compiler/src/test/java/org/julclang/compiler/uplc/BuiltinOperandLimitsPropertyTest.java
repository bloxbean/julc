package org.julclang.compiler.uplc;

import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.EdgeCasesMode;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.ShrinkingMode;
import org.julclang.core.BuiltinSemantics;
import org.julclang.core.Constant;
import org.julclang.core.DefaultFun;
import org.julclang.core.Term;
import org.julclang.vm.EvalResult;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

import static org.julclang.compiler.uplc.BuiltinOperandLimitsTest.assertSameOutcome;
import static org.julclang.compiler.uplc.BuiltinOperandLimitsTest.call;
import static org.julclang.compiler.uplc.BuiltinOperandLimitsTest.choice;
import static org.julclang.compiler.uplc.BuiltinOperandLimitsTest.discard;
import static org.julclang.compiler.uplc.BuiltinOperandLimitsTest.name;
import static org.julclang.compiler.uplc.BuiltinOperandLimitsTest.operands;
import static org.julclang.compiler.uplc.BuiltinOperandLimitsTest.ordinary;
import static org.julclang.compiler.uplc.BuiltinOperandLimitsTest.run;
import static org.julclang.compiler.uplc.BuiltinOperandLimitsTest.sized;
import static org.julclang.core.DefaultFun.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The calls of {@link BuiltinOperandLimitsTest} in random surroundings. A random term almost never combines a limited builtin
 * with a value past its limit in a place where the difference shows (#358), so only the surroundings are random: in each try
 * every integer, byte string and string operand of the calls {@link BuiltinOperandLimitsTest#ordinary} finds takes every value
 * of its kind in {@link BuiltinOperandLimitsTest#operands}. The literal call, used and unused, is
 * {@link BuiltinOperandLimitsTest#aCallKeepsItsOutcomeAtEveryLimit}'s.
 * <p>
 * The VM, at the compiler's target, says which builtins take which operands. {@link BuiltinSemantics} is under test and gives
 * only the arities, which the cross-check test in {@code julc-vm-java} compares with the VM's.
 */
class BuiltinOperandLimitsPropertyTest {

    /** An operand of a builtin, the other operands it accepts, and the value the operand takes. */
    private record Target(DefaultFun fun, List<List<Constant>> bases, int position, Boundary value) {}

    /** A value at or past a limit, and the calls that succeed with it. */
    private record Boundary(Constant constant, List<Step> steps) {}

    private record Step(DefaultFun fun, List<Constant> args) {}

    /**
     * The builtins whose calls here have no integer, byte string or string operand: they take none, or only inside another
     * value or in a polymorphic position. Every other builtin must have targets, so one that loses its operands is noticed.
     */
    private static final Set<DefaultFun> WITHOUT_TARGETS = EnumSet.of(
            FstPair, SndPair, MkCons, HeadList, TailList, NullList, ChooseData, MapData, ListData, UnConstrData, UnMapData,
            UnListData, UnIData, UnBData, EqualsData, MkPairData, MkNilData, MkNilPairData, SerialiseData,
            Bls12_381_G1_add, Bls12_381_G1_neg, Bls12_381_G1_equal, Bls12_381_G1_compress, Bls12_381_G2_add,
            Bls12_381_G2_neg, Bls12_381_G2_equal, Bls12_381_G2_compress, Bls12_381_millerLoop, Bls12_381_mulMlResult,
            Bls12_381_finalVerify, LengthOfArray, ListToArray, Bls12_381_G1_multiScalarMul, Bls12_381_G2_multiScalarMul,
            UnionValue, ValueContains, ValueData, UnValueData, MultiIndexArray,
            // PV12 value operations take a Value and, for filtering, a list of policy IDs.
            Policies, AssetCount, KeepPolicies, DropPolicies);

    private static final List<Boundary> BOUNDARIES = boundaries();
    private static final List<Target> TARGETS = targets();

    @Property(tries = 30, shrinking = ShrinkingMode.OFF, edgeCases = EdgeCasesMode.NONE)
    void aCallKeepsItsOutcomeWhereverItStands(@ForAll("seeds") long seed) {
        var random = new Random(seed);
        for (var target : TARGETS) {
            var what = new StringBuilder("seed " + seed + ": ");
            assertSameOutcomeOf(target, random, what);
        }
    }

    @Provide
    Arbitrary<Long> seeds() {
        return Arbitraries.longs();
    }

    private static void assertSameOutcomeOf(Target target, Random random, StringBuilder what) {
        var base = pick(target.bases(), random);
        var args = new ArrayList<Term>(base.stream().map(Term::const_).toList());
        what.append(target.fun()).append(base.stream().map(BuiltinOperandLimitsTest::name).toList())
                .append(", operand ").append(target.position()).append(" ").append(name(target.value().constant()));
        Term value = value(target.value(), random, what);
        boolean bound = random.nextInt(4) == 0;
        args.set(target.position(), bound ? Term.var(1) : value);
        Term call = call(target.fun(), args);
        if (bound) {
            call = Term.apply(Term.lam("operand", call), value);
            what.append(", bound");
        }
        var place = pick(List.of(Place.values()), random);
        assertSameOutcome(what.append(", ").append(place).toString(), place.around(call));
    }

    /** The value as it is, or a call that gives it. */
    private static Term value(Boundary value, Random random, StringBuilder what) {
        if (random.nextInt(3) == 0) return Term.const_(value.constant());
        // Most often over conditionals, which are not folded, so what is made of the call rests on its declared result.
        boolean folded = random.nextInt(4) == 0;
        if (random.nextInt(5) == 0) {
            what.append(", a conditional");
            return unfolded(value.constant(), random);
        }
        var step = pick(value.steps(), random);
        what.append(", by ").append(step.fun()).append(folded ? "" : " of conditionals");
        return call(step.fun(), step.args().stream().map(arg -> folded ? Term.const_(arg) : unfolded(arg, random)).toList());
    }

    /** The constant, by a conditional the optimizer does not reduce. The other branch has a small value, or the same. */
    private static Term unfolded(Constant constant, Random random) {
        boolean condition = random.nextBoolean();
        var taken = Term.const_(constant);
        var other = random.nextBoolean() ? taken : Term.const_(small(constant));
        return condition ? choice(true, taken, other) : choice(false, other, taken);
    }

    private static Constant small(Constant constant) {
        return switch (constant) {
            case Constant.IntegerConst _ -> Constant.integer(1);
            case Constant.ByteStringConst _ -> Constant.byteString(new byte[1]);
            case Constant.StringConst _ -> Constant.string("a");
            default -> constant;
        };
    }

    /** Where the call stands, and what is made of its result. */
    private enum Place {
        RESULT, UNUSED, UNUSED_BEFORE_A_TRACE, UNUSED_AFTER_A_TRACE, DELAYED_AND_FORCED, UNUSED_FIELD, UNUSED_IN_A_FUNCTION,
        UNUSED_FORCED;

        Term around(Term call) {
            Term unit = Term.const_(Constant.unit());
            return switch (this) {
                case RESULT -> call;
                case UNUSED -> discard(call);
                case UNUSED_BEFORE_A_TRACE -> Term.apply(Term.lam("_", trace("after", unit)), call);
                case UNUSED_AFTER_A_TRACE -> Term.apply(Term.lam("_", discard(call)), trace("before", unit));
                case DELAYED_AND_FORCED -> Term.force(Term.delay(call));
                case UNUSED_FIELD -> new Term.Case(new Term.Constr(0, List.of(call, trace("field", unit))),
                        List.of(Term.lam("x", Term.lam("y", Term.var(1)))));
                case UNUSED_IN_A_FUNCTION ->
                        Term.apply(Term.lam("f", Term.apply(Term.var(1), unit)), Term.lam("z", discard(call)));
                case UNUSED_FORCED -> discard(Term.force(Term.delay(call)));
            };
        }

        private static Term trace(String message, Term value) {
            return call(DefaultFun.Trace, List.of(Term.const_(Constant.string(message)), value));
        }
    }

    /** Every operand that is an integer, a byte string or a string, with every value of its kind. The VM decides what is one. */
    private static List<Target> targets() {
        var out = new ArrayList<Target>();
        for (var fun : DefaultFun.values()) {
            var ordinary = ordinary(fun);
            for (int position = 0; position < BuiltinSemantics.find(fun).valueArity(); position++) {
                for (var boundary : BOUNDARIES) {
                    int at = position;
                    var bases = ordinary.stream().filter(base -> sized(base.get(at))
                            && base.get(at).getClass() == boundary.constant().getClass()).toList();
                    if (!bases.isEmpty()) out.add(new Target(fun, bases, position, boundary));
                }
            }
        }
        var without = EnumSet.allOf(DefaultFun.class);
        out.forEach(target -> without.remove(target.fun()));
        assertEquals(WITHOUT_TARGETS, without);
        return List.copyOf(out);
    }

    private static List<Boundary> boundaries() {
        var out = new ArrayList<Boundary>();
        for (var constant : operands()) {
            if (!sized(constant)) continue;
            // A producer that fails for its own operands would hide the call it feeds.
            var steps = steps(constant).stream().filter(step ->
                    run(call(step.fun(), step.args().stream().map(Term::const_).toList())) instanceof EvalResult.Success result
                            && result.resultTerm().equals(Term.const_(constant))).toList();
            assertFalse(steps.isEmpty(), "no call gives " + name(constant));
            out.add(new Boundary(constant, steps));
        }
        assertEquals(23, out.size());
        return List.copyOf(out);
    }

    /** Calls that may give the constant. {@link #boundaries} keeps those that do. */
    private static List<Step> steps(Constant constant) {
        var out = new ArrayList<Step>();
        switch (constant) {
            case Constant.IntegerConst(var i) -> {
                var one = Constant.integer(1);
                var less = Constant.integer(i.subtract(BigInteger.ONE));
                var more = Constant.integer(i.add(BigInteger.ONE));
                out.add(new Step(DefaultFun.AddInteger, List.of(less, one)));
                out.add(new Step(DefaultFun.AddInteger, List.of(more, Constant.integer(-1))));
                out.add(new Step(DefaultFun.SubtractInteger, List.of(more, one)));
                out.add(new Step(DefaultFun.SubtractInteger, List.of(less, Constant.integer(-1))));
                out.add(new Step(DefaultFun.MultiplyInteger, List.of(Constant.integer(i.shiftRight(1)), Constant.integer(2))));
                var bytes = Constant.byteString(i.toByteArray());
                out.add(new Step(DefaultFun.ByteStringToInteger, List.of(Constant.bool(true), bytes)));
                out.add(new Step(DefaultFun.FindFirstSetBit, List.of(Constant.byteString(new byte[1]))));
            }
            case Constant.ByteStringConst(var b) -> {
                var bytes = new byte[Math.max(0, b.length - 1)];
                out.add(new Step(DefaultFun.AppendByteString,
                        List.of(Constant.byteString(bytes), Constant.byteString(new byte[b.length - bytes.length]))));
                out.add(new Step(DefaultFun.ShiftByteString, List.of(constant, Constant.integer(0))));
                out.add(new Step(DefaultFun.RotateByteString, List.of(constant, Constant.integer(0))));
                out.add(new Step(DefaultFun.EncodeUtf8, List.of(Constant.string("\0".repeat(b.length)))));
                out.add(new Step(DefaultFun.SliceByteString, List.of(Constant.integer(0), Constant.integer(b.length), constant)));
            }
            case Constant.StringConst(var s) -> out.add(new Step(DefaultFun.AppendString,
                    List.of(Constant.string(s.substring(0, s.length() / 2)), Constant.string(s.substring(s.length() / 2)))));
            default -> { }
        }
        return out;
    }

    private static <T> T pick(List<T> from, Random random) {
        return from.get(random.nextInt(from.size()));
    }
}

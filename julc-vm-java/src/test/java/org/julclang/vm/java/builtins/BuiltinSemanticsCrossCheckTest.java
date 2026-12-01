package org.julclang.vm.java.builtins;

import org.julclang.core.BuiltinSemantics;
import org.julclang.core.Constant;
import org.julclang.core.DefaultFun;
import org.julclang.core.DefaultUni;
import org.julclang.core.PlutusData;
import org.julclang.core.Program;
import org.julclang.core.Term;
import org.julclang.vm.EvalResult;
import org.julclang.vm.JulcVm;
import org.julclang.vm.OptimizationCostProfiles;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Guards {@link BuiltinSemantics} (julc-core) against drift from the VM's
 * authoritative {@link BuiltinTable}. The compiler's optimizer relies on
 * BuiltinSemantics for soundness decisions — a wrong force count or a wrong
 * totality claim there is a miscompilation risk, so:
 * <ul>
 *   <li>every {@link DefaultFun} must have a BuiltinSemantics entry whose
 *       type/value arity exactly matches the VM signature, and</li>
 *   <li>every builtin claimed <b>total</b> must actually execute successfully,
 *       without emitting traces, on sample constants of its declared argument
 *       types, the largest and the least included, with a result of its declared type, and</li>
 *   <li>every limit a type carries must be one the VM enforces.</li>
 * </ul>
 */
class BuiltinSemanticsCrossCheckTest {

    @ParameterizedTest
    @EnumSource(DefaultFun.class)
    void semanticsMatchVmSignature(DefaultFun fun) {
        var sig = BuiltinSemantics.find(fun);
        assertNotNull(sig, "BuiltinSemantics has no entry for " + fun
                + " — add one (conservatively partial) so the optimizer knows its arities");

        var vmSig = BuiltinTable.getSignature(fun);
        assertEquals(vmSig.forceCount(), sig.typeArity(),
                "type arity (force count) mismatch for " + fun);
        assertEquals(vmSig.arity(), sig.valueArity(),
                "value arity mismatch for " + fun);
    }

    @Test
    void everyTotalBuiltinExecutesSuccessfullyOnTypicalValues() {
        assertTotalBuiltinsSucceed(SamplePool.TYPICAL);
    }

    @Test
    void everyTotalBuiltinExecutesSuccessfullyOnEdgeValues() {
        assertTotalBuiltinsSucceed(SamplePool.EDGE);
    }

    @Test
    void everyTotalBuiltinExecutesSuccessfullyAtTheLargestOperands() {
        assertTotalBuiltinsSucceed(SamplePool.LARGEST);
    }

    @Test
    void everyTotalBuiltinExecutesSuccessfullyAtTheLeastOperands() {
        assertTotalBuiltinsSucceed(SamplePool.LEAST);
    }

    /** A limit the table claims is one the VM has: a value past it, of the same kind, makes the call fail. */
    @Test
    void everyLimitIsTheVms() {
        var vm = pv11();
        for (var fun : DefaultFun.values()) {
            var sig = BuiltinSemantics.find(fun);
            if (!sig.total()) continue;
            for (int position = 0; position < sig.valueArity(); position++) {
                for (var past : past(sig.argTypes().get(position))) {
                    Term term = Term.builtin(fun);
                    for (int i = 0; i < sig.typeArity(); i++) term = Term.force(term);
                    for (int i = 0; i < sig.valueArity(); i++) {
                        term = Term.apply(term, Term.const_(i == position ? past : SamplePool.TYPICAL.sample(sig.argTypes().get(i))));
                    }
                    assertFalse(vm.evaluate(Program.plutusV3(term)).isSuccess(), fun + ", operand " + position);
                }
            }
        }
    }

    /** The values just past a type's limits. {@code CONSTR_TAG} is narrower than the VM's Word64 on purpose. */
    private static List<Constant> past(BuiltinSemantics.ArgType type) {
        return switch (type) {
            case BOUNDED_INTEGER -> List.of(Constant.integer(BigInteger.ONE.shiftLeft(262_143)),
                    Constant.integer(BigInteger.ONE.shiftLeft(262_143).negate().subtract(BigInteger.ONE)));
            case INT64 -> List.of(Constant.integer(BigInteger.ONE.shiftLeft(63)),
                    Constant.integer(BigInteger.ONE.shiftLeft(63).negate().subtract(BigInteger.ONE)));
            case BOUNDED_BYTESTRING -> List.of(Constant.byteString(new byte[65_537]));
            default -> List.of();
        };
    }

    /** PV11 is where the operand limits are; the default target, PV10, has fewer. */
    private static JulcVm pv11() {
        var vm = JulcVm.create("Java");
        var profile = OptimizationCostProfiles.PLUTUS_V3_PV11_COSTS_V1;
        vm.setCostModelParams(profile.costModelParameters(), profile.target());
        return vm;
    }

    private void assertTotalBuiltinsSucceed(SamplePool pool) {
        assertTotalBuiltinsSucceed(pool, JulcVm.create("Java"));
        assertTotalBuiltinsSucceed(pool, pv11());
    }

    private void assertTotalBuiltinsSucceed(SamplePool pool, JulcVm vm) {
        var failures = new ArrayList<String>();
        for (var fun : DefaultFun.values()) {
            var sig = BuiltinSemantics.find(fun);
            if (sig == null || !sig.total()) continue;

            Term term = Term.builtin(fun);
            for (int i = 0; i < sig.typeArity(); i++) {
                term = Term.force(term);
            }
            for (var argType : sig.argTypes()) {
                term = Term.apply(term, Term.const_(pool.sample(argType)));
            }
            var result = vm.evaluate(Program.plutusV3(term));
            if (!result.isSuccess()) {
                failures.add(fun + " (" + pool + "): " + result);
            } else if (!result.traces().isEmpty()) {
                failures.add(fun + " (" + pool + "): emitted traces " + result.traces()
                        + " — a log-emitting builtin must not be classified total");
            } else if (sig.resultType() != null && !(result instanceof EvalResult.Success success
                    && success.resultTerm() instanceof Term.Const(var constant)
                    && BuiltinSemantics.constantMatches(constant, sig.resultType()))) {
                failures.add(fun + " (" + pool + "): the result is no " + sig.resultType());
            }
        }
        assertTrue(failures.isEmpty(),
                "builtins claimed total by BuiltinSemantics failed to execute:\n"
                        + String.join("\n", failures));
    }

    /**
     * Sample constants per {@link BuiltinSemantics.ArgType}. TYPICAL uses
     * ordinary values; EDGE uses empty/negative/boundary values that a wrongly
     * classified builtin (clamping vs. erroring) would trip over.
     */
    enum SamplePool {
        TYPICAL {
            @Override
            Constant sample(BuiltinSemantics.ArgType t) {
                return switch (t) {
                    case INTEGER, BOUNDED_INTEGER, INT64 -> Constant.integer(7);
                    case CONSTR_TAG -> Constant.integer(3);
                    case BYTESTRING, BOUNDED_BYTESTRING -> Constant.byteString(new byte[]{1, 2, 3});
                    case STRING -> Constant.string("julc");
                    case BOOL -> Constant.bool(true);
                    case UNIT -> Constant.unit();
                    case DATA -> Constant.data(PlutusData.integer(42));
                    case LIST -> new Constant.ListConst(DefaultUni.INTEGER,
                            List.of(Constant.integer(1), Constant.integer(2)));
                    case LIST_DATA -> new Constant.ListConst(DefaultUni.DATA,
                            List.of(Constant.data(PlutusData.integer(1))));
                    case LIST_PAIR_DATA -> new Constant.ListConst(
                            DefaultUni.pairOf(DefaultUni.DATA, DefaultUni.DATA),
                            List.of(new Constant.PairConst(
                                    Constant.data(PlutusData.integer(1)),
                                    Constant.data(PlutusData.bytes(new byte[]{2})))));
                    case PAIR -> new Constant.PairConst(
                            Constant.data(PlutusData.integer(1)),
                            Constant.data(PlutusData.bytes(new byte[]{1})));
                    case ANY -> Constant.unit();
                };
            }
        },
        EDGE {
            @Override
            Constant sample(BuiltinSemantics.ArgType t) {
                return switch (t) {
                    case INTEGER, BOUNDED_INTEGER, INT64 -> Constant.integer(BigInteger.valueOf(-1234567890123L));
                    case CONSTR_TAG -> Constant.integer(0);
                    case BYTESTRING, BOUNDED_BYTESTRING -> Constant.byteString(new byte[0]);
                    case STRING -> Constant.string("");
                    case BOOL -> Constant.bool(false);
                    case UNIT -> Constant.unit();
                    case DATA -> Constant.data(PlutusData.list());
                    case LIST -> new Constant.ListConst(DefaultUni.INTEGER, List.of());
                    case LIST_DATA -> new Constant.ListConst(DefaultUni.DATA, List.of());
                    case LIST_PAIR_DATA -> new Constant.ListConst(
                            DefaultUni.pairOf(DefaultUni.DATA, DefaultUni.DATA), List.of());
                    case PAIR -> new Constant.PairConst(Constant.integer(0), Constant.integer(0));
                    case ANY -> Constant.string("");
                };
            }
        },
        /** The largest value of each limited type, and past every limit for a type that has none. */
        LARGEST {
            @Override
            Constant sample(BuiltinSemantics.ArgType t) {
                return switch (t) {
                    case INTEGER -> Constant.integer(BigInteger.ONE.shiftLeft(300_000));
                    case BOUNDED_INTEGER -> Constant.integer(BigInteger.ONE.shiftLeft(262_143).subtract(BigInteger.ONE));
                    case INT64 -> Constant.integer(Long.MAX_VALUE);
                    case CONSTR_TAG -> Constant.integer(Integer.MAX_VALUE);
                    case BYTESTRING -> Constant.byteString(new byte[70_000]);
                    case BOUNDED_BYTESTRING -> Constant.byteString(new byte[65_536]);
                    case STRING -> Constant.string("\u20ac".repeat(70_000));
                    case DATA -> Constant.data(PlutusData.bytes(new byte[70_000]));
                    default -> TYPICAL.sample(t);
                };
            }
        },
        LEAST {
            @Override
            Constant sample(BuiltinSemantics.ArgType t) {
                return switch (t) {
                    case INTEGER -> Constant.integer(BigInteger.ONE.shiftLeft(300_000).negate());
                    case BOUNDED_INTEGER -> Constant.integer(BigInteger.ONE.shiftLeft(262_143).negate());
                    case INT64 -> Constant.integer(Long.MIN_VALUE);
                    default -> EDGE.sample(t);
                };
            }
        };

        abstract Constant sample(BuiltinSemantics.ArgType t);
    }
}

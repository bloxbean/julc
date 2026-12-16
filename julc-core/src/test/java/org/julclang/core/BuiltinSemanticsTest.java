package org.julclang.core;

import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link BuiltinSemantics} constant classification.
 * <p>
 * {@link Constant.ListConst} does not enforce that its values match its
 * declared element type, so the data-typed list tags must validate list
 * <i>contents</i> — trusting {@code elemType()} alone would let the optimizer
 * certify an erroring {@code listData}/{@code mapData} application as pure
 * (see adr/issues/julc-dce-soundness-fix-plan.md §2.8).
 */
class BuiltinSemanticsTest {

    private static final DefaultUni PAIR_DD = DefaultUni.pairOf(DefaultUni.DATA, DefaultUni.DATA);

    private static Constant wellFormedDataList() {
        return new Constant.ListConst(DefaultUni.DATA,
                List.of(Constant.data(PlutusData.integer(1))));
    }

    private static Constant contentMismatchedDataList() {
        return new Constant.ListConst(DefaultUni.DATA, List.of(Constant.integer(1)));
    }

    private static Constant wellFormedPairDataList() {
        return new Constant.ListConst(PAIR_DD,
                List.of(new Constant.PairConst(
                        Constant.data(PlutusData.integer(1)),
                        Constant.data(PlutusData.bytes(new byte[]{2})))));
    }

    private static Constant contentMismatchedPairDataList() {
        return new Constant.ListConst(PAIR_DD,
                List.of(new Constant.PairConst(Constant.integer(1), Constant.integer(2))));
    }

    @Test
    void listDataMatchRequiresDataElements() {
        assertTrue(BuiltinSemantics.constantMatches(wellFormedDataList(), BuiltinSemantics.ArgType.LIST_DATA));
        assertFalse(BuiltinSemantics.constantMatches(contentMismatchedDataList(), BuiltinSemantics.ArgType.LIST_DATA));
        // empty list is trivially well-formed
        assertTrue(BuiltinSemantics.constantMatches(
                new Constant.ListConst(DefaultUni.DATA, List.of()), BuiltinSemantics.ArgType.LIST_DATA));
    }

    @Test
    void listPairDataMatchRequiresDataPairElements() {
        assertTrue(BuiltinSemantics.constantMatches(wellFormedPairDataList(), BuiltinSemantics.ArgType.LIST_PAIR_DATA));
        assertFalse(BuiltinSemantics.constantMatches(contentMismatchedPairDataList(), BuiltinSemantics.ArgType.LIST_PAIR_DATA));
    }

    @Test
    void plainListMatchIgnoresContents() {
        // LIST consumers (nullList, chooseList) never inspect elements, so a
        // content-mismatched list still matches plain LIST
        assertTrue(BuiltinSemantics.constantMatches(contentMismatchedDataList(), BuiltinSemantics.ArgType.LIST));
    }

    @Test
    void contentMismatchedListTagsAsPlainList() {
        assertEquals(BuiltinSemantics.ArgType.LIST_DATA,
                BuiltinSemantics.constantType(wellFormedDataList()));
        assertEquals(BuiltinSemantics.ArgType.LIST_PAIR_DATA,
                BuiltinSemantics.constantType(wellFormedPairDataList()));
        // the downgrade: list-ness holds, the data-typed claim does not
        assertEquals(BuiltinSemantics.ArgType.LIST,
                BuiltinSemantics.constantType(contentMismatchedDataList()));
        assertEquals(BuiltinSemantics.ArgType.LIST,
                BuiltinSemantics.constantType(contentMismatchedPairDataList()));
    }

    @Test
    void plainListDoesNotSatisfyListData() {
        // the downgraded tag must not certify into a data-typed position
        assertFalse(BuiltinSemantics.typeSatisfies(
                BuiltinSemantics.ArgType.LIST, BuiltinSemantics.ArgType.LIST_DATA));
        assertFalse(BuiltinSemantics.typeSatisfies(
                BuiltinSemantics.ArgType.LIST, BuiltinSemantics.ArgType.LIST_PAIR_DATA));
        assertTrue(BuiltinSemantics.typeSatisfies(
                BuiltinSemantics.ArgType.LIST, BuiltinSemantics.ArgType.LIST));
    }

    @Test
    void constantsTypeByTheLimitsTheyFit() {
        var typed = Map.of(
                Constant.integer(Long.MAX_VALUE), BuiltinSemantics.ArgType.INT64,
                Constant.integer(Long.MIN_VALUE), BuiltinSemantics.ArgType.INT64,
                Constant.integer(power(63)), BuiltinSemantics.ArgType.BOUNDED_INTEGER,
                Constant.integer(power(63).negate().subtract(BigInteger.ONE)), BuiltinSemantics.ArgType.BOUNDED_INTEGER,
                Constant.integer(power(262_143).subtract(BigInteger.ONE)), BuiltinSemantics.ArgType.BOUNDED_INTEGER,
                Constant.integer(power(262_143).negate()), BuiltinSemantics.ArgType.BOUNDED_INTEGER,
                Constant.integer(power(262_143)), BuiltinSemantics.ArgType.INTEGER,
                Constant.integer(power(262_143).negate().subtract(BigInteger.ONE)), BuiltinSemantics.ArgType.INTEGER,
                Constant.byteString(new byte[65_536]), BuiltinSemantics.ArgType.BOUNDED_BYTESTRING,
                Constant.byteString(new byte[65_537]), BuiltinSemantics.ArgType.BYTESTRING);
        typed.forEach((constant, type) -> {
            assertEquals(type, BuiltinSemantics.constantType(constant));
            // A constant matches exactly the types its own type refines, but for CONSTR_TAG, which is never a constant's own.
            for (var other : BuiltinSemantics.ArgType.values()) {
                if (other == BuiltinSemantics.ArgType.CONSTR_TAG || other == BuiltinSemantics.ArgType.ANY) continue;
                assertEquals(BuiltinSemantics.typeSatisfies(type, other), BuiltinSemantics.constantMatches(constant, other), other.name());
            }
        });
    }

    /** {@code typeSatisfies} is a partial order with ANY above all, and {@code commonType} the greater of two comparable types. */
    @Test
    void theTypesAreOrdered() {
        for (var a : BuiltinSemantics.ArgType.values()) {
            assertTrue(BuiltinSemantics.typeSatisfies(a, a));
            assertNull(BuiltinSemantics.commonType(a, null));
            assertNull(BuiltinSemantics.commonType(null, a));
            for (var b : BuiltinSemantics.ArgType.values()) {
                boolean below = BuiltinSemantics.typeSatisfies(a, b);
                boolean above = BuiltinSemantics.typeSatisfies(b, a);
                assertFalse(a != b && below && above, a + " and " + b);
                assertEquals(below ? b : above ? a : null, BuiltinSemantics.commonType(a, b), a + " and " + b);
                for (var c : BuiltinSemantics.ArgType.values()) {
                    if (below && BuiltinSemantics.typeSatisfies(b, c)) assertTrue(BuiltinSemantics.typeSatisfies(a, c));
                }
            }
        }
    }

    private static BigInteger power(int exponent) {
        return BigInteger.ONE.shiftLeft(exponent);
    }
}

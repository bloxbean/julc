package org.julclang.stdlib.lib;

import org.julclang.compiler.CompileResult;
import org.julclang.compiler.CompilerOptions;
import org.julclang.compiler.JulcCompiler;
import org.julclang.compiler.OptimizationLevel;
import org.julclang.core.PlutusData;
import org.julclang.core.PlutusData.BytesData;
import org.julclang.core.PlutusData.Pair;
import org.julclang.ledger.PolicyId;
import org.julclang.ledger.TokenName;
import org.julclang.ledger.Value;
import org.julclang.stdlib.StdlibRegistry;
import org.julclang.vm.EvalOptions;
import org.julclang.vm.EvalResult;
import org.julclang.vm.JulcVm;
import org.julclang.vm.TermExtractor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;

import static org.julclang.core.PlutusData.*;
import static org.junit.jupiter.api.Assertions.*;

class CompactValueLookupTest {
    private static final BytesData POLICY = new BytesData(new byte[28]);
    private static final BytesData TOKEN = new BytesData(new byte[]{1});
    private static final BytesData ADA = new BytesData(new byte[0]);
    private static final String SOURCE = """
            import java.math.BigInteger;
            import org.julclang.core.PlutusData;
            import org.julclang.ledger.Value;
            import org.julclang.stdlib.Builtins;
            import org.julclang.stdlib.lib.CompactLookupLib;

            class Lookup {
                static BigInteger amount(Value v, byte[] p, byte[] t) {
                    return CompactLookupLib.assetOf(v, Builtins.bData(p), Builtins.bData(t));
                }
                static boolean quantities(PlutusData.MapData tokens, BigInteger expected) {
                    return CompactLookupLib.allTokenAmountsEqual(tokens, expected);
                }
                static BigInteger ada(Value v) {
                    return CompactLookupLib.lovelaceOf(v);
                }
            }
            """;

    @Test
    void offChainLookup() {
        var value = Value.singleton(new PolicyId(POLICY.value()), new TokenName(TOKEN.value()), BigInteger.TEN)
                .merge(Value.lovelace(BigInteger.ONE));
        assertEquals(BigInteger.TEN, CompactLookupLib.assetOf(value, POLICY, TOKEN));
        assertEquals(BigInteger.ZERO, CompactLookupLib.assetOf(value, POLICY, ADA));
        assertEquals(BigInteger.ONE, CompactLookupLib.lovelaceOf(value));
        assertEquals(BigInteger.ZERO, CompactLookupLib.lovelaceOf(Value.zero()));
    }

    @ParameterizedTest
    @EnumSource(OptimizationLevel.class)
    void lookupOnlyDecodesTheFirstMatch(OptimizationLevel level) {
        var compiler = new JulcCompiler(StdlibRegistry.defaultRegistry(), new CompilerOptions().setOptimizationLevel(level));
        var amount = compiler.compileMethod(SOURCE, "amount");
        var ada = compiler.compileMethod(SOURCE, "ada");
        var vm = JulcVm.create();
        // Pass raw maps. Value.fromPlutusData would erase duplicates and reorder the keys.
        var badPolicy = new Pair(POLICY, integer(0));
        var badToken = new Pair(TOKEN, constr(0));
        var tokens = new Pair(POLICY, map(new Pair(ADA, constr(0)), new Pair(TOKEN, integer(-7)), badToken));
        var coins = new Pair(ADA, map(badToken, new Pair(ADA, integer(17))));
        var value = map(tokens, coins, badPolicy);
        assertAmount(-7, evaluate(vm, amount, value, POLICY, TOKEN));
        assertAmount(17, evaluate(vm, ada, value));
        assertAmount(0, evaluate(vm, ada, map(tokens)));
        for (var absent : List.of(map(), map(coins), map(new Pair(POLICY, map()), tokens))) {
            assertAmount(0, evaluate(vm, amount, absent, POLICY, TOKEN));
        }
        for (var invalid : List.of(map(badPolicy, tokens), map(new Pair(POLICY, map(badToken)), tokens))) {
            assertInstanceOf(EvalResult.Failure.class, evaluate(vm, amount, invalid, POLICY, TOKEN));
        }
        var entries = new ArrayList<Pair>();
        for (int i = 0; i < 128; i++) entries.add(new Pair(integer(i), constr(0)));
        entries.add(new Pair(TOKEN, integer(9)));
        var last = map(new Pair(POLICY, new PlutusData.MapData(entries)));
        assertAmount(9, evaluate(vm, amount, last, POLICY, TOKEN));
    }

    @Test
    void offChainAllQuantities() {
        var pair = new Pair(TOKEN, integer(-1));
        var tokens = new PlutusData.MapData(List.of(pair, pair));
        assertTrue(CompactLookupLib.allTokenAmountsEqual(tokens, BigInteger.valueOf(-1)));
        assertFalse(CompactLookupLib.allTokenAmountsEqual(tokens, BigInteger.ZERO));
        assertTrue(CompactLookupLib.allTokenAmountsEqual(new PlutusData.MapData(List.of()), BigInteger.ONE));
    }

    @ParameterizedTest
    @EnumSource(OptimizationLevel.class)
    void checksEveryQuantityEvenAfterAMismatch(OptimizationLevel level) {
        var compiler = new JulcCompiler(StdlibRegistry.defaultRegistry(), new CompilerOptions().setOptimizationLevel(level));
        var check = compiler.compileMethod(SOURCE, "quantities");
        var vm = JulcVm.create();
        var burn = new Pair(TOKEN, integer(-1));
        var mint = new Pair(TOKEN, integer(2));
        var invalid = new Pair(ADA, constr(0));
        for (var tokens : List.of(map(), map(burn), map(burn, burn))) {
            assertMatches(true, evaluate(vm, check, tokens, integer(-1)));
        }
        assertMatches(true, evaluate(vm, check, map(mint), integer(2)));
        for (var tokens : List.of(map(mint), map(burn, mint), map(mint, burn))) {
            assertMatches(false, evaluate(vm, check, tokens, integer(-1)));
        }
        for (var tokens : List.of(map(invalid), map(burn, invalid), map(mint, invalid))) {
            assertInstanceOf(EvalResult.Failure.class, evaluate(vm, check, tokens, integer(-1)));
        }
    }

    private static void assertMatches(boolean expected, EvalResult result) {
        var success = assertInstanceOf(EvalResult.Success.class, result);
        assertEquals(expected, TermExtractor.extractBoolean(success.resultTerm()));
    }

    private static EvalResult evaluate(JulcVm vm, CompileResult compiled, PlutusData... args) {
        return vm.evaluateWithArgs(compiled.program(), compiled.target().ledgerTarget(), List.of(args), null, EvalOptions.DEFAULT);
    }

    private static void assertAmount(long expected, EvalResult result) {
        var success = assertInstanceOf(EvalResult.Success.class, result);
        assertEquals(BigInteger.valueOf(expected), TermExtractor.extractInteger(success.resultTerm()));
    }
}

package org.julclang.compiler.size;

import org.julclang.compiler.*;
import org.julclang.core.Constant;
import org.julclang.core.PlutusData;
import org.julclang.core.Program;
import org.julclang.core.Term;
import org.julclang.core.flat.UplcFlatDecoder;
import org.julclang.core.flat.UplcFlatEncoder;
import org.julclang.stdlib.StdlibRegistry;
import org.julclang.vm.EvalResult;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.julclang.core.PlutusData.*;
import static org.junit.jupiter.api.Assertions.*;

class LoopInputLookupTest {
    private static final String RULE = "pv11.loop-input.v1";
    private static final String SOURCE = """
            import java.math.BigInteger;
            import org.julclang.core.PlutusData;
            import org.julclang.ledger.*;
            import org.julclang.stdlib.annotation.*;

            @MintingValidator
            public class Mint {
                @Param static PolicyId policy;
                @Param static TokenName token;
                @Entrypoint public static boolean validate(PlutusData r, ScriptContext ctx) {
                    return ctx.txInfo().mint().assetOf(policy, token).equals(BigInteger.ONE);
                }
            }
            """;
    private static final PlutusData POLICY = bytes(new byte[28]);
    private static final PlutusData TOKEN = bytes(new byte[]{7});
    private static final PlutusData OTHER = bytes(new byte[]{8});

    private static CompilerOptions options() {
        return new CompilerOptions().setOptimizationLevel(OptimizationLevel.PV11_COMPACT);
    }

    private static CompileResult compile(CompilerOptions options) {
        var result = new JulcCompiler(StdlibRegistry.defaultRegistry(), options).compile(SOURCE);
        assertFalse(result.hasErrors(), () -> result.diagnostics().toString());
        return result;
    }

    private static Program applied(CompileResult result) {
        var p = result.program().applyParams(List.of(POLICY, TOKEN));
        return UplcFlatDecoder.decodeProgram(UplcFlatEncoder.encodeProgram(p));
    }

    @Test
    void independentOptInAndDisable() {
        var normal = compile(options()).program();
        var selected = options().enableCompactExperiment(RULE);
        var result = compile(selected);
        assertTrue(result.compactReport().steps().stream().anyMatch(s -> s.rule().equals(RULE)));
        assertTrue(UplcFlatEncoder.encodeProgram(result.program()).length < UplcFlatEncoder.encodeProgram(normal).length);
        assertEquals(normal, compile(selected.disableOptimizationRule(RULE)).program());
        var disabled = options().disableOptimizationRule("pv11.o20.single-use-inline");
        assertEquals(compile(disabled).program(), compile(disabled.enableCompactExperiment(RULE)).program());
    }

    @Test
    void lookup() {
        replay("Java");
    }

    @Test
    @Tag("pair-case-backends")
    void lookupBackends() {
        replay("Truffle");
        replay("Scalus");
    }

    private static void replay(String engine) {
        var before = applied(compile(options()));
        var after = applied(compile(options().enableCompactExperiment(RULE)));
        assertTrue(UplcFlatEncoder.encodeProgram(after).length < UplcFlatEncoder.encodeProgram(before).length);
        var hit = new Pair(TOKEN, integer(1));
        var miss = new Pair(OTHER, constr(0));
        var wrong = new Pair(TOKEN, integer(2));
        var good = new Pair(POLICY, map(hit));
        var malformed = new Pair(POLICY, list());
        var longMap = new Pair[64];
        for (int i = 0; i < 63; i++) longMap[i] = new Pair(bytes(new byte[]{(byte) i, 0}), list());
        longMap[63] = good;
        for (var value : List.of(map(good), map(miss, good), map(good, malformed), map(longMap),
                map(new Pair(POLICY, map(miss, hit, wrong))))) {
            compare(engine, before, after, value, true);
        }
        for (var value : List.of(list(), map(), map(miss), map(malformed, good), map(new Pair(POLICY, map())),
                map(new Pair(POLICY, map(wrong, hit))), map(new Pair(POLICY, map(new Pair(TOKEN, list())))),
                map(new Pair(POLICY, map(new Pair(TOKEN, integer(-1))))))) {
            compare(engine, before, after, value, false);
        }
    }

    private static void compare(String engine, Program before, Program after, PlutusData mint, boolean expected) {
        var tx = constr(0, list(), list(), list(), integer(0), mint, list(), map(), constr(0),
                list(), map(), map(), bytes(new byte[32]), map(), list(), constr(1), constr(1));
        var ctx = constr(0, tx, constr(0), constr(0, POLICY));
        var vm = CompilerTestVm.pv11(engine);
        var old = vm.evaluateWithArgs(before, List.of(ctx));
        var result = vm.evaluateWithArgs(after, List.of(ctx));
        assertFalse(old instanceof EvalResult.BudgetExhausted || result instanceof EvalResult.BudgetExhausted);
        assertEquals(expected, old instanceof EvalResult.Success, engine);
        assertEquals(expected, result instanceof EvalResult.Success, engine);
        assertEquals(old.traces(), result.traces());
        if (result instanceof EvalResult.Success success) {
            assertEquals(Term.const_(Constant.unit()), success.resultTerm());
            assertTrue(success.consumed().cpuSteps() < old.budgetConsumed().cpuSteps());
            assertTrue(success.consumed().memoryUnits() < old.budgetConsumed().memoryUnits());
        } else if (!engine.equals("Scalus")) {
            assertEquals(((EvalResult.Failure) old).error(), ((EvalResult.Failure) result).error());
        }
    }
}

package org.julclang.compiler.size;

import org.julclang.compiler.CompilationContext;
import org.julclang.compiler.CompileResult;
import org.julclang.compiler.CompilerException;
import org.julclang.compiler.CompilerOptions;
import org.julclang.compiler.CompilerTestVm;
import org.julclang.compiler.JulcCompiler;
import org.julclang.compiler.OptimizationLevel;
import org.julclang.compiler.corpus.CorpusRecorder;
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

import java.util.Arrays;
import java.util.List;

import static org.julclang.core.PlutusData.*;
import static org.junit.jupiter.api.Assertions.*;

class StrictSignaturesTest {
    private static final String RULE = "pv11.direct-recursion.v1";
    private static final String SOURCE = """
            import org.julclang.core.PlutusData;
            import org.julclang.ledger.ScriptContext;
            import org.julclang.stdlib.annotation.*;
            import org.julclang.stdlib.lib.ContextsLib;

            @SpendingValidator
            public class Signer {
                @Param static byte[] signer;
                @Entrypoint public static boolean validate(PlutusData redeemer, ScriptContext ctx) {
                    return ContextsLib.signedBy(ctx.txInfo(), signer);
                }
            }
            """;
    private static final PlutusData KEY = bytes(new byte[28]);
    private static final PlutusData OTHER = bytes(new byte[]{1});

    private static CompilerOptions options() {
        return new CompilerOptions().setOptimizationLevel(OptimizationLevel.COMPACT);
    }

    private static CompileResult compile(CompilerOptions options) {
        var result = new JulcCompiler(StdlibRegistry.defaultRegistry(), options).compile(SOURCE);
        assertFalse(result.hasErrors(), () -> result.diagnostics().toString());
        return result;
    }

    private static byte[] flat(CompileResult result) {
        return UplcFlatEncoder.encodeProgram(result.program());
    }

    @Test
    void defaultIsCompactAndTriesDirectRecursion() {
        var defaults = new CompilerOptions();
        assertEquals(OptimizationLevel.COMPACT, defaults.getOptimizationLevel());
        assertArrayEquals(flat(compile(options())),
                flat(compile(defaults)));
        var ordinary = compile(options());
        assertTrue(ordinary.compactReport().steps().stream().anyMatch(step -> step.rule().equals(RULE)));
        assertTrue(defaults.getCompactExperiments().isEmpty());
        assertTrue(flat(ordinary).length < flat(compile(options().disableOptimizationRule(RULE))).length);
        for (var level : OptimizationLevel.values()) {
            if (level != OptimizationLevel.COMPACT) {
                assertThrows(IllegalArgumentException.class, () -> CompilationContext.resolve(
                        new CompilerOptions().setOptimizationLevel(level).enableCompactExperiment(RULE)));
            }
        }
    }

    @Test
    void legacyRequestIsIdempotentAndDisableTakesPrecedence() {
        var requested = options().enableCompactExperiment(RULE);
        var snapshot = CompilationContext.resolve(requested);
        var changed = compile(requested);
        assertTrue(changed.compactReport().steps().stream().anyMatch(step -> step.rule().equals(RULE)));
        assertArrayEquals(flat(changed), flat(compile(requested)));
        assertEquals(CorpusRecorder.Options.of(requested), CorpusRecorder.Options.of(snapshot));
        var recorded = CorpusRecorder.caseText("compile", null, "none", CorpusRecorder.Options.of(snapshot),
                null, List.of());
        assertTrue(recorded.contains("compactExperiments: " + RULE + "\n"));
        assertFalse(CorpusRecorder.caseText("compile", null, "none", CorpusRecorder.Options.of(options()),
                null, List.of()).contains("compactExperiments"));
        var off = compile(requested.disableOptimizationRule(RULE));
        assertTrue(snapshot.ruleEnabled(RULE));
        assertArrayEquals(flat(compile(options())), flat(changed));
        assertArrayEquals(flat(compile(options().disableOptimizationRule(RULE))), flat(off));
        assertTrue(off.compactReport().steps().stream().noneMatch(step -> step.rule().equals(RULE)));
        assertTrue(flat(changed).length < flat(off).length);
        var mapped = compile(options().enableCompactExperiment(RULE).setSourceMapEnabled(true));
        assertNull(mapped.compactReport());
        assertArrayEquals(flat(compile(options().setSourceMapEnabled(true))), flat(mapped));
        assertThrows(CompilerException.class, () -> CompilationContext.resolve(
                options().enableCompactExperiment("unknown")));
    }

    @Test
    void signatures() {
        replay("Java");
    }

    @Test
    @Tag("pair-case-backends")
    void alternateBackends() {
        replay("Truffle");
        replay("Scalus");
    }

    private static Program program(CompilerOptions options) {
        var program = compile(options).program().applyParams(List.of(KEY));
        var flat = UplcFlatEncoder.encodeProgram(program);
        var decoded = UplcFlatDecoder.decodeProgram(flat);
        assertArrayEquals(flat, UplcFlatEncoder.encodeProgram(decoded));
        return decoded;
    }

    private static void replay(String engine) {
        var before = program(options().disableOptimizationRule(RULE));
        var after = program(new CompilerOptions());
        var many = new PlutusData[64];
        Arrays.fill(many, OTHER);
        many[63] = KEY;
        for (var signers : List.of(list(KEY), list(OTHER, KEY), list(KEY, KEY), list(many))) {
            compare(engine, before, after, signers, true);
        }
        // A match does not short-circuit subsequent unBData or the PV11 equality operand limit.
        for (var signers : List.of(list(), list(OTHER), integer(0), list(integer(1), KEY),
                list(KEY, integer(1)))) {
            compare(engine, before, after, signers, false);
        }
        compare(engine, before, after, list(KEY, bytes(new byte[65_536])), true);
        // SCALUS_MISSING_CARDANO_BYTESTRING_BOUND_E in the VM conformance matrix.
        // The original and candidate must each enforce the limit on ledger-compatible engines.
        compare(engine, before, after, list(KEY, bytes(new byte[65_537])), engine.equals("Scalus"));
    }

    private static void compare(String engine, Program before, Program after, PlutusData signers, boolean expected) {
        var ref = constr(0, bytes(new byte[32]), integer(0));
        var tx = constr(0, list(), list(), list(), integer(0), map(), list(), map(), constr(0),
                signers, map(), map(), bytes(new byte[32]), map(), list(), constr(1), constr(1));
        var ctx = constr(0, tx, constr(0), constr(1, ref, constr(1)));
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

package org.julclang.decompiler;

import org.julclang.compiler.CompilerOptions;
import org.julclang.compiler.JulcCompiler;
import org.julclang.compiler.OptimizationLevel;
import org.julclang.compiler.codegen.SharedBindings;
import org.julclang.compiler.uplc.UplcOptimizer;
import org.julclang.core.Program;
import org.julclang.core.flat.UplcFlatEncoder;
import org.julclang.compiler.CompilationContext;
import org.julclang.compiler.uplc.compact.CompactPhase;
import org.julclang.core.Constant;
import org.julclang.core.PlutusData;
import org.julclang.core.Term;
import org.julclang.vm.OptimizationCostProfiles;
import org.julclang.decompiler.input.ScriptAnalyzer;
import org.julclang.decompiler.input.SharedRootBindings;
import org.julclang.decompiler.input.UnsupportedScriptException;
import org.julclang.vm.EvalResult;
import org.julclang.vm.JulcVm;
import org.julclang.stdlib.StdlibRegistry;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Random;
import java.util.HexFormat;
import java.util.List;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ADR-079 D1: the decompiler reads a script of the compact level with the parameters its validator takes, and decompiles it;
 * it never prints a signature from bindings it has not peeled.
 */
class CompactLevelDecompileTest {

    private static final String PARAMETERIZED = """
            import java.math.BigInteger;
            import org.julclang.ledger.*;
            import org.julclang.stdlib.annotation.*;
            @SpendingValidator
            class Limits {
                record Datum(BigInteger low, BigInteger high) {}
                @Param static BigInteger factor;
                @Param static byte[] owner;
                @Entrypoint
                static boolean validate(Datum datum, BigInteger redeemer, ScriptContext ctx) {
                    BigInteger scaled = redeemer.multiply(factor);
                    return scaled.compareTo(datum.low()) >= 0 && scaled.compareTo(datum.high()) < 0
                            && ctx.txInfo().signatories().contains(new PubKeyHash(owner));
                }
            }
            """;

    private static final String RECURSIVE = """
            import java.math.BigInteger;
            import org.julclang.core.types.JulcList;
            class Sums {
                static BigInteger sum(JulcList<BigInteger> xs, long n) {
                    if (n <= 0) return BigInteger.ZERO;
                    BigInteger acc = BigInteger.ZERO;
                    for (BigInteger x : xs) { acc = acc.add(x); }
                    return acc.add(sum(xs, n - 1));
                }
            }
            """;

    @Test
    void directRecursionPreservesTheMethodArgument() {
        String source = """
                import java.math.BigInteger;
                class Countdown {
                    static long down(long n) {
                        if (n <= 0) return 0;
                        return n + down(n - 1);
                    }
                    static BigInteger run(long limit) {
                        return BigInteger.valueOf(down(limit));
                    }
                }
                """;
        var defaults = new CompilerOptions();
        for (var options : List.of(new CompilerOptions().setOptimizationLevel(OptimizationLevel.SAFE),
                new CompilerOptions().disableOptimizationRule(CompactPhase.DIRECT_RECURSION_RULE), defaults)) {
            var result = new JulcCompiler(StdlibRegistry.defaultRegistry(), options).compileMethod(source, "run");
            assertEquals(options == defaults,
                    result.compactReport() != null && result.compactReport().steps().stream()
                            .anyMatch(s -> s.rule().equals(CompactPhase.DIRECT_RECURSION_RULE)));
            checkCountdown(result.program());
        }
    }

    private static void checkCountdown(Program program) {
        var hex = HexFormat.of().formatHex(wrapped(wrapped(UplcFlatEncoder.encodeProgram(program))));
        assertEquals(1, JulcDecompiler.disassemble(hex).stats().estimatedArity());
        assertEquals(1, SharedRootBindings.estimatedArity(program));
        assertNotNull(JulcDecompiler.decompile(hex));
        for (var variant : List.of(program, SharedRootBindings.inline(program))) {
            var success = vm().evaluateWithArgs(variant, List.of(PlutusData.integer(4)));
            assertEquals(Term.const_(Constant.integer(10)), ((EvalResult.Success) success).resultTerm());
        }
    }

    @Test
    void onlyGuardedHelpersCanBeSubstituted() {
        var fix = Term.lam("f", Term.apply(Term.var(1), Term.var(1)));
        var step = Term.lam("self", Term.lam("n", Term.var(1)));
        var entry = Term.lam("helper", Term.lam("arg", Term.apply(Term.var(2), Term.var(1))));
        var shared = Program.plutusV3(Term.apply(Term.lam("fix", Term.apply(Term.lam("step",
                Term.apply(entry, Term.apply(Term.var(2), Term.var(1)))), step)), fix));
        assertEquals(1, SharedRootBindings.estimatedArity(shared));
        assertEquals(1, ScriptAnalyzer.estimatedArity(SharedRootBindings.inline(shared)));
        var returned = Program.plutusV3(Term.apply(Term.lam("helper", Term.var(1)), Term.apply(fix, step)));
        assertEquals(1, SharedRootBindings.estimatedArity(returned));
        assertEquals(1, ScriptAnalyzer.estimatedArity(SharedRootBindings.inline(returned)));
        for (var unsafe : List.of(Term.apply(fix, fix), Term.apply(fix, Term.lam("self", Term.error())),
                Term.apply(Term.lam("f", Term.apply(Term.var(1), Term.error())), step),
                Term.apply(fix, Term.lam("self", Term.lam("n", Term.var(3)))))) {
            var program = Program.plutusV3(Term.apply(entry, unsafe));
            assertEquals(0, SharedRootBindings.estimatedArity(program));
            assertTrue(SharedRootBindings.inline(program) == program);
        }
    }

    @Test
    void theArityIsTheValidators() throws Exception {
        String counter = Files.readString(Path.of("..", "julc-compiler", "src", "test", "resources", "size", "PlainCounter.java.txt"));
        check(PARAMETERIZED, 3, (compiler, source) -> compiler.compile(source).program());
        check(counter, 1, (compiler, source) -> compiler.compile(source).program());
        check(RECURSIVE, 2, (compiler, source) -> compiler.compileMethod(source, "sum").program());
        // A known accepting application: sum([1, 2], 1) is 3.
        var sum = new JulcCompiler(StdlibRegistry.defaultRegistry()).compileMethod(RECURSIVE, "sum").program();
        var arguments = List.of(PlutusData.list(PlutusData.integer(1), PlutusData.integer(2)), PlutusData.integer(1));
        var before = vm().evaluateWithArgs(sum, arguments);
        var after = vm().evaluateWithArgs(SharedRootBindings.inline(sum), arguments);
        assertTrue(before instanceof EvalResult.Success, before::toString);
        assertEquals(((EvalResult.Success) before).resultTerm(), ((EvalResult.Success) after).resultTerm());
    }

    /**
     * A root application whose function D9 shares: the decompiler reads the arity of the script as it was, whatever stands
     * at its root (Codex's case: {@code f (delay f)}).
     */
    @Test
    void aSharedFunctionAtTheRootKeepsTheArity() {
        Term f = Term.lam("x", Term.lam("a", Term.lam("b", Term.const_(Constant.unit()))));
        var program = Program.plutusV3(Term.apply(f, Term.delay(f)));
        var compact = CompactPhase.run(program, CompilationContext.resolve(new CompilerOptions().setOptimizationLevel(OptimizationLevel.COMPACT)));
        assertTrue(UplcFlatEncoder.encodeProgram(compact).length < UplcFlatEncoder.encodeProgram(program).length);
        var hex = HexFormat.of().formatHex(wrapped(wrapped(UplcFlatEncoder.encodeProgram(compact))));
        var before = HexFormat.of().formatHex(wrapped(wrapped(UplcFlatEncoder.encodeProgram(program))));
        assertEquals(2, JulcDecompiler.disassemble(before).stats().estimatedArity(), "f's two parameters, as the decompiler reads them");
        assertEquals(2, JulcDecompiler.disassemble(hex).stats().estimatedArity());
    }

    /**
     * The same where D5 must keep the application, as {@code x} is read twice, so that it is D9 that shares {@code f}:
     * {@code [(\s. [s (delay s)]) f]}. Substituting {@code f} back leaves {@code [f (delay f)]} at the root, a binding
     * again, which is peeled again: the arity and the term that is lifted are those of the script before D9 (Codex's case).
     */
    @Test
    void aSharedFunctionThatSubstitutionAppliesAtTheRootKeepsTheArity() {
        Term f = Term.lam("x", Term.lam("a", Term.lam("b", new Term.Constr(0, List.of(Term.var(3), Term.var(3))))));
        var program = Program.plutusV3(Term.apply(f, Term.delay(f)));
        var context = CompilationContext.resolve(new CompilerOptions().setOptimizationLevel(OptimizationLevel.COMPACT));
        var compact = CompactPhase.run(program, context);
        // D9's SHARE did this, and nothing else did anything: f is bound at the root and read twice.
        assertEquals(List.of("pv11.o24.closed-constant-sharing"), context.compactReport().steps().stream().map(step -> step.rule()).toList());
        assertTrue(compact.term() instanceof Term.Apply(Term.Lam(_, Term.Apply(Term.Var first, Term.Delay(Term.Var second))), Term.Lam _)
                && first.name().index() == 1 && second.name().index() == 1, compact.term()::toString);
        assertEquals(17, UplcFlatEncoder.encodeProgram(program).length);
        assertEquals(15, UplcFlatEncoder.encodeProgram(compact).length);
        var before = HexFormat.of().formatHex(wrapped(wrapped(UplcFlatEncoder.encodeProgram(program))));
        var hex = HexFormat.of().formatHex(wrapped(wrapped(UplcFlatEncoder.encodeProgram(compact))));
        assertEquals(2, JulcDecompiler.disassemble(before).stats().estimatedArity(), "f's two parameters, as the decompiler reads them");
        assertEquals(2, JulcDecompiler.disassemble(hex).stats().estimatedArity());
        // The term that is lifted is the one the arity is read from, and the arity read without substituting agrees.
        var peeled = SharedRootBindings.inline(compact);
        assertEquals(2, ScriptAnalyzer.estimatedArity(peeled));
        assertArrayEquals(UplcFlatEncoder.encodeProgram(SharedRootBindings.inline(program)), UplcFlatEncoder.encodeProgram(peeled));
        assertEquals(2, SharedRootBindings.estimatedArity(compact));
        for (var options : List.of(DecompileOptions.structured(), DecompileOptions.typed(), DecompileOptions.defaults())) {
            var result = JulcDecompiler.decompile(hex, options);
            assertEquals(2, result.stats().estimatedArity());
            assertEquals(JulcDecompiler.decompile(before, options).hir(), result.hir());
        }
    }

    /**
     * Peeling what substitution leaves need not end: {@code [(\s. [s s]) (\x. [x x])]} gives itself for ever. The rounds
     * are bounded, the script is refused above disassembly, and its disassembly is still given.
     */
    @Test
    void roundsOfPeelingThatDoNotEndAreRefused() {
        Term omega = Term.lam("x", Term.apply(Term.var(1), Term.var(1)));
        var program = Program.plutusV3(Term.apply(Term.lam("s", Term.apply(Term.var(1), Term.var(1))), omega));
        assertThrows(UnsupportedScriptException.class, () -> SharedRootBindings.inline(program));
        assertThrows(UnsupportedScriptException.class, () -> JulcDecompiler.decompile(program, DecompileOptions.structured()));
        assertEquals(0, JulcDecompiler.decompile(program, DecompileOptions.disassembly()).stats().estimatedArity());
    }

    /**
     * A script as deployed can nest far deeper than the Java stack: 20,000 leading lambdas and two copies of 48 bytes are
     * about 10 KB. Its disassembly is given, with its statistics, and the levels above either read it or refuse it as a
     * script they do not support; none overflows the stack (Codex's case), through the facade and on a small stack.
     */
    @Test
    void aDeepScriptIsDisassembledOnASmallStack() throws InterruptedException {
        int lambdas = 20_000;
        var literal = Term.const_(Constant.byteString(new byte[48]));
        Term deep = new Term.Constr(0, List.of(literal, literal));
        for (int i = 0; i < lambdas; i++) deep = Term.lam("x", deep);
        var program = Program.plutusV3(deep);
        var compact = CompactPhase.run(program, CompilationContext.resolve(new CompilerOptions().setOptimizationLevel(OptimizationLevel.COMPACT)));
        assertTrue(compact.term() instanceof Term.Apply(Term.Lam _, Term.Const _), "D9 shares the literal");
        var failure = new Throwable[1];
        var thread = new Thread(null, () -> {
            try {
                for (var script : List.of(program, compact)) {
                    byte[] flat = UplcFlatEncoder.encodeProgram(script);
                    assertTrue(flat.length < 16_384, flat.length + " bytes");
                    var hex = HexFormat.of().formatHex(wrapped(wrapped(flat)));
                    var stats = JulcDecompiler.disassemble(hex).stats();
                    assertEquals(lambdas, stats.estimatedArity());
                    assertEquals(lambdas, stats.lamCount() - (script == compact ? 1 : 0));
                    assertTrue(stats.maxDepth() >= lambdas);
                    assertEquals(lambdas, JulcDecompiler.decompile(script, DecompileOptions.disassembly()).stats().estimatedArity());
                    // Above disassembly the lifter recurses: it reads the script, or the decompiler refuses it.
                    try {
                        assertNotNull(JulcDecompiler.decompile(hex, DecompileOptions.structured()).hir());
                    } catch (UnsupportedScriptException refused) {
                        assertTrue(refused.getMessage().contains("disassembly"), refused::getMessage);
                    }
                    try {
                        assertNotNull(JulcDecompiler.decompile(script, DecompileOptions.structured()).hir());
                    } catch (UnsupportedScriptException refused) {
                        assertTrue(refused.getMessage().contains("disassembly"), refused::getMessage);
                    }
                }
            } catch (Throwable e) {
                failure[0] = e;
            }
        }, "small stack", 256 << 10);
        thread.start();
        thread.join(120_000);
        assertTrue(!thread.isAlive(), "not done");
        if (failure[0] != null) throw new AssertionError(failure[0]);
    }

    /**
     * No level lets the stack's end out (Codex's case). {@code f = \\x. \\g. g (g ... (g x))}, sixty deep, applied to itself:
     * with {@code f} shared it is {@code [(\\s. [s s]) f]}, 131 bytes, and the second peel puts a copy of {@code f} under the other's sixty
     * calls. On a small stack every level, by either entry, reads the script or refuses it as one it does not support.
     */
    @Test
    void everyLevelReadsOrRefusesADeepScriptOnASmallStack() throws InterruptedException {
        Term calls = Term.var(2);
        for (int i = 0; i < 60; i++) calls = Term.apply(Term.var(1), calls);
        Term f = Term.lam("x", Term.lam("g", calls));
        // The script as D9 leaves it, written out: a script is read whoever made it.
        var compact = Program.plutusV3(Term.apply(Term.lam("s", Term.apply(Term.var(1), Term.var(1))), f));
        byte[] flat = UplcFlatEncoder.encodeProgram(compact);
        assertEquals(131, flat.length);
        var hex = HexFormat.of().formatHex(wrapped(wrapped(flat)));
        // A far deeper one, which no stack of this size reads: it must be refused, not overflow.
        Term deep = Term.var(2);
        for (int i = 0; i < 5_000; i++) deep = Term.apply(Term.var(1), deep);
        var deeper = Program.plutusV3(Term.lam("x", Term.lam("g", deep)));
        var failure = new Throwable[1];
        var refused = new int[1];
        var thread = new Thread(null, () -> {
            try {
                for (var options : List.of(DecompileOptions.disassembly(), DecompileOptions.structured(), DecompileOptions.typed(), DecompileOptions.defaults())) {
                    for (var script : List.of(compact, deeper)) {
                        try {
                            assertNotNull(JulcDecompiler.decompile(script, options).stats());
                        } catch (UnsupportedScriptException e) {
                            refused[0]++;
                            assertTrue(e.getMessage().contains("disassembly"), e::getMessage);
                        }
                    }
                    try {
                        assertNotNull(JulcDecompiler.decompile(hex, options).stats());
                    } catch (UnsupportedScriptException e) {
                        refused[0]++;
                    }
                }
            } catch (Throwable e) {
                failure[0] = e;
            }
        }, "small stack", 256 << 10);
        thread.start();
        thread.join(120_000);
        assertTrue(!thread.isAlive(), "not done");
        if (failure[0] != null) throw new AssertionError(failure[0]);
        assertTrue(refused[0] >= 3, "the deeper script is refused above disassembly: " + refused[0]);
    }

    /** A value at the root that reads index 0, which binds nothing, is not peeled: the script is malformed. */
    @Test
    void aValueReadingIndexZeroIsNotPeeled() {
        Term zero = Term.var(new org.julclang.core.NamedDeBruijn("i", 0));
        var program = Program.plutusV3(Term.apply(Term.lam("s", Term.lam("ctx", Term.force(Term.var(2)))), Term.delay(zero)));
        assertTrue(SharedRootBindings.inline(program) == program);
    }

    /**
     * The parameterized validator, applied to its parameters and a context that it accepts: the compact script and the one
     * the decompiler reads both accept, with unit, as a validator does (ADR-079 D9's round trip).
     */
    @Test
    void theParameterizedValidatorAcceptsBeforeAndAfterPeeling() {
        var compact = new JulcCompiler(StdlibRegistry.defaultRegistry(), new CompilerOptions().setOptimizationLevel(OptimizationLevel.COMPACT))
                .compile(PARAMETERIZED).program();
        byte[] owner = new byte[28];
        java.util.Arrays.fill(owner, (byte) 7);
        var ref = new org.julclang.ledger.TxOutRef(new org.julclang.ledger.TxId(new byte[32]), java.math.BigInteger.ZERO);
        var datum = PlutusData.constr(0, PlutusData.integer(5), PlutusData.integer(20));
        var context = org.julclang.testkit.ScriptContextTestBuilder.spending(ref, datum).redeemer(PlutusData.integer(5))
                .signer(owner).buildPlutusData();
        var arguments = List.of(PlutusData.integer(2), PlutusData.bytes(owner), context);
        var peeled = SharedRootBindings.inline(compact);
        assertTrue(peeled != compact, "the compact script shares values at its root");
        for (var program : List.of(compact, peeled)) {
            var result = vm().evaluateWithArgs(program, arguments);
            assertTrue(result instanceof EvalResult.Success success && success.resultTerm().equals(Term.const_(Constant.unit())),
                    result::toString);
        }
        // And a context it rejects is rejected by both, with the same failure.
        var unsigned = org.julclang.testkit.ScriptContextTestBuilder.spending(ref, datum).redeemer(PlutusData.integer(5)).buildPlutusData();
        var before = vm().evaluateWithArgs(compact, List.of(PlutusData.integer(2), PlutusData.bytes(owner), unsigned));
        var after = vm().evaluateWithArgs(peeled, List.of(PlutusData.integer(2), PlutusData.bytes(owner), unsigned));
        assertTrue(before instanceof EvalResult.Failure, before::toString);
        assertEquals(((EvalResult.Failure) before).error(), ((EvalResult.Failure) after).error());
    }

    /**
     * ADR-079 D9 shares the value of a {@code let} at the root, and leaves the {@code let} reading it: the decompiler reads
     * through it, and the validator's parameters are still its own (Codex's case).
     */
    @Test
    void aRootLetOfASharedValueKeepsTheParameters() {
        var literal = Term.const_(Constant.byteString(new byte[48]));
        Term body = Term.lam("p", Term.lam("ctx", new Term.Case(new Term.Constr(0, List.of(Term.var(3), Term.var(3), literal, literal)),
                List.of(Term.lam("a", Term.lam("b", Term.lam("c", Term.lam("d", Term.const_(Constant.unit())))))))));
        var program = Program.plutusV3(Term.apply(Term.lam("x", body), literal));
        var compact = CompactPhase.run(program, CompilationContext.resolve(new CompilerOptions().setOptimizationLevel(OptimizationLevel.COMPACT)));
        assertTrue(UplcFlatEncoder.encodeProgram(compact).length < UplcFlatEncoder.encodeProgram(program).length);
        var hex = HexFormat.of().formatHex(wrapped(wrapped(UplcFlatEncoder.encodeProgram(compact))));
        assertEquals(2, JulcDecompiler.disassemble(hex).stats().estimatedArity());
        assertEquals(2, ScriptAnalyzer.estimatedArity(SharedRootBindings.inline(compact)));
        appliedResultsAgree(compact, 2);
    }

    /** A CBOR byte string of {@code bytes}, as scripts are held. */
    private static byte[] wrapped(byte[] bytes) {
        var header = bytes.length < 24 ? new byte[] {(byte) (0x40 | bytes.length)}
                : bytes.length < 256 ? new byte[] {0x58, (byte) bytes.length}
                : new byte[] {0x59, (byte) (bytes.length >> 8), (byte) bytes.length};
        var wrapped = Arrays.copyOf(header, header.length + bytes.length);
        System.arraycopy(bytes, 0, wrapped, header.length, bytes.length);
        return wrapped;
    }

    private static void check(String source, int argumentCount, BiFunction<JulcCompiler, String, Program> compile) {
        // Even without sharing, a recursive helper can hide the first leading lambda.
        var plain = compile.apply(new JulcCompiler(StdlibRegistry.defaultRegistry(), new CompilerOptions()
                .setOptimizationLevel(OptimizationLevel.SAFE)
                .disableOptimizationRule(SharedBindings.RULE)
                .disableOptimizationRule(UplcOptimizer.SHARED_CLOSED_VALUES_RULE)), source);
        var compact = compile.apply(new JulcCompiler(StdlibRegistry.defaultRegistry(),
                new CompilerOptions().setOptimizationLevel(OptimizationLevel.COMPACT)), source);
        var bytes = UplcFlatEncoder.encodeProgram(compact);
        assertTrue(bytes.length < UplcFlatEncoder.encodeProgram(plain).length, "the level changes the script");
        var hex = HexFormat.of().formatHex(wrapped(wrapped(bytes)));
        int arity = ScriptAnalyzer.estimatedArity(SharedRootBindings.inline(plain));
        assertTrue(arity > 0);
        assertEquals(arity, JulcDecompiler.disassemble(hex).stats().estimatedArity());
        assertEquals(arity, SharedRootBindings.estimatedArity(compact), "read without substituting");
        assertNotNull(JulcDecompiler.decompile(hex));
        // A strict decode may separate two arguments. Fully apply before comparing result terms.
        appliedResultsAgree(compact, argumentCount);
    }

    /**
     * ADR-079 D9's round trip: the script as the decompiler reads it, with its shared root bindings substituted back, does
     * what the script does, applied to the same arguments: the same outcome, traces and result.
     */
    private static void appliedResultsAgree(Program compact, int arity) {
        var peeled = SharedRootBindings.inline(compact);
        assertTrue(peeled != compact, "the compact script shares values at its root");
        var vm = vm();
        var random = new Random(79);
        for (int run = 0; run < 40; run++) {
            var arguments = new ArrayList<PlutusData>();
            for (int i = 0; i < arity; i++) arguments.add(data(random, 3));
            var before = vm.evaluateWithArgs(compact, arguments);
            var after = vm.evaluateWithArgs(peeled, arguments);
            assertEquals(before.getClass(), after.getClass(), arguments::toString);
            assertEquals(before.traces(), after.traces(), arguments::toString);
            if (before instanceof EvalResult.Success success) {
                assertEquals(success.resultTerm(), ((EvalResult.Success) after).resultTerm(), arguments::toString);
            }
            if (before instanceof EvalResult.Failure failure) {
                assertEquals(failure.error(), ((EvalResult.Failure) after).error(), arguments::toString);
            }
        }
    }

    /** The Java VM at the compiler's PV11 target: by default it evaluates at PV10. */
    private static JulcVm vm() {
        var vm = JulcVm.create("Java");
        var profile = OptimizationCostProfiles.PLUTUS_V3_PV11_COSTS_V1;
        vm.setCostModelParams(profile.costModelParameters(), profile.target());
        return vm;
    }

    private static PlutusData data(Random random, int depth) {
        return switch (depth == 0 ? random.nextInt(2) : random.nextInt(5)) {
            case 0 -> PlutusData.integer(random.nextInt(1_000) - 500);
            case 1 -> PlutusData.bytes(new byte[random.nextInt(30)]);
            case 2 -> PlutusData.list(data(random, depth - 1), data(random, depth - 1));
            default -> PlutusData.constr(random.nextInt(3), data(random, depth - 1), data(random, depth - 1));
        };
    }
}

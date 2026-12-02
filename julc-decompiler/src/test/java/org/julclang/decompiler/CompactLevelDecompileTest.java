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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
    void theArityIsTheValidators() throws Exception {
        String counter = Files.readString(Path.of("..", "julc-compiler", "src", "test", "resources", "size", "PlainCounter.java.txt"));
        check(PARAMETERIZED, (compiler, source) -> compiler.compile(source).program());
        check(counter, (compiler, source) -> compiler.compile(source).program());
        check(RECURSIVE, (compiler, source) -> compiler.compileMethod(source, "sum").program());
        // A known accepting application: sum([1, 2], 1) is 3.
        var sum = new JulcCompiler(StdlibRegistry.defaultRegistry(), new CompilerOptions().setOptimizationLevel(OptimizationLevel.PV11_COMPACT))
                .compileMethod(RECURSIVE, "sum").program();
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
        var compact = CompactPhase.run(program, CompilationContext.resolve(new CompilerOptions().setOptimizationLevel(OptimizationLevel.PV11_COMPACT)));
        assertTrue(UplcFlatEncoder.encodeProgram(compact).length < UplcFlatEncoder.encodeProgram(program).length);
        var hex = HexFormat.of().formatHex(wrapped(wrapped(UplcFlatEncoder.encodeProgram(compact))));
        var before = HexFormat.of().formatHex(wrapped(wrapped(UplcFlatEncoder.encodeProgram(program))));
        assertEquals(2, JulcDecompiler.disassemble(before).stats().estimatedArity(), "f's two parameters, as the decompiler reads them");
        assertEquals(2, JulcDecompiler.disassemble(hex).stats().estimatedArity());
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
        var compact = new JulcCompiler(StdlibRegistry.defaultRegistry(), new CompilerOptions().setOptimizationLevel(OptimizationLevel.PV11_COMPACT))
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
        var compact = CompactPhase.run(program, CompilationContext.resolve(new CompilerOptions().setOptimizationLevel(OptimizationLevel.PV11_COMPACT)));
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

    private static void check(String source, BiFunction<JulcCompiler, String, Program> compile) {
        // The program without sharing shows its parameters as they are.
        var plain = compile.apply(new JulcCompiler(StdlibRegistry.defaultRegistry(), new CompilerOptions()
                .disableOptimizationRule(SharedBindings.RULE)
                .disableOptimizationRule(UplcOptimizer.SHARED_CLOSED_VALUES_RULE)), source);
        var compact = compile.apply(new JulcCompiler(StdlibRegistry.defaultRegistry(),
                new CompilerOptions().setOptimizationLevel(OptimizationLevel.PV11_COMPACT)), source);
        var bytes = UplcFlatEncoder.encodeProgram(compact);
        assertTrue(bytes.length < UplcFlatEncoder.encodeProgram(plain).length, "the level changes the script");
        var hex = HexFormat.of().formatHex(wrapped(wrapped(bytes)));
        assertEquals(ScriptAnalyzer.estimatedArity(plain), JulcDecompiler.disassemble(hex).stats().estimatedArity());
        assertNotNull(JulcDecompiler.decompile(hex));
        appliedResultsAgree(compact, ScriptAnalyzer.estimatedArity(plain));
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

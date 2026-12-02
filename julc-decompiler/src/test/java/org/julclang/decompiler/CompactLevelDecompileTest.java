package org.julclang.decompiler;

import org.julclang.compiler.CompilerOptions;
import org.julclang.compiler.JulcCompiler;
import org.julclang.compiler.OptimizationLevel;
import org.julclang.compiler.codegen.SharedBindings;
import org.julclang.compiler.uplc.UplcOptimizer;
import org.julclang.core.Program;
import org.julclang.core.flat.UplcFlatEncoder;
import org.julclang.decompiler.input.ScriptAnalyzer;
import org.julclang.stdlib.StdlibRegistry;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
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
    }
}

package org.julclang.e2e;

import org.julclang.compiler.CompactReport;
import org.julclang.compiler.CompileResult;
import org.julclang.compiler.CompilerOptions;
import org.julclang.compiler.JulcCompiler;
import org.julclang.compiler.OptimizationLevel;
import org.julclang.stdlib.StdlibRegistry;

/**
 * ADR-079 V11: one validator, compiled at {@code PV11_SAFE} and at the compact level, whose redeemer reaches the builtins
 * that can fail after traces, and whose datum is CX60's {@code Outer(Inner(x))}.
 */
final class CompactGateFixture {
    private CompactGateFixture() {}

    static final String SOURCE = """
            import java.math.BigInteger;
            import org.julclang.core.PlutusData;
            import org.julclang.core.types.JulcList;
            import org.julclang.stdlib.Builtins;
            import org.julclang.stdlib.lib.ContextsLib;
            import org.julclang.stdlib.annotation.Entrypoint;
            import org.julclang.stdlib.annotation.SpendingValidator;
            @SpendingValidator
            class CompactGate {
                record Inner(BigInteger x) {}
                record Outer(Inner inner) {}
                sealed interface Action permits Sum, Divide, Head, Index, Text {}
                record Sum(JulcList<BigInteger> items, BigInteger expected) implements Action {}
                record Divide(BigInteger numerator, BigInteger denominator) implements Action {}
                record Head(JulcList<BigInteger> items) implements Action {}
                record Index(byte[] bytes, BigInteger at) implements Action {}
                record Text(byte[] bytes) implements Action {}

                @Entrypoint
                static boolean validate(Outer datum, Action redeemer, PlutusData ctx) {
                    BigInteger x = datum.inner().x();
                    ContextsLib.trace("datum read");
                    return switch (redeemer) {
                        case Sum s -> {
                            BigInteger sum = BigInteger.ZERO;
                            for (BigInteger item : s.items()) {
                                ContextsLib.trace("item");
                                sum = sum.add(item);
                            }
                            yield sum.equals(s.expected()) && sum.equals(x);
                        }
                        case Divide d -> {
                            ContextsLib.trace("dividing");
                            yield d.numerator().divide(d.denominator()).equals(x);
                        }
                        case Head h -> {
                            ContextsLib.trace("head");
                            yield h.items().head().equals(x) && h.items().head().signum() >= 0;
                        }
                        case Index i -> {
                            ContextsLib.trace("index");
                            yield BigInteger.valueOf(Builtins.indexByteString(i.bytes(), i.at().longValue())).equals(x);
                        }
                        case Text t -> {
                            ContextsLib.trace("text");
                            Builtins.decodeUtf8(t.bytes());
                            yield Builtins.lengthOfByteString(t.bytes()) == x.longValue();
                        }
                    };
                }
            }
            """;

    static CompileResult compile(OptimizationLevel level) {
        var result = new JulcCompiler(StdlibRegistry.defaultRegistry(), new CompilerOptions().setOptimizationLevel(level))
                .compile(SOURCE);
        if (result.hasErrors()) throw new AssertionError(result.diagnostics().toString());
        return result;
    }

    static boolean compactEmitted(CompileResult result) {
        return result.compactReport() != null && result.compactReport().emitted() == CompactReport.Emitted.COMPACT;
    }
}

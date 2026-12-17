package org.julclang.compiler;

import org.julclang.stdlib.StdlibRegistry;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A record root's check is spliced into the validator by a walk over its body. Only where ADR-079's fork runs does that
 * walk keep the nodes it does not change; elsewhere it rebuilds them, as it did before the fork, so a source map, looked up
 * by identity, is what it was (Codex CX-R1). The expected maps were taken at 0047282c, before the fork.
 */
class RecordRootSourceMapTest {

    private static final String VALIDATOR = """
            import java.math.BigInteger;
            import org.julclang.ledger.*;
            import org.julclang.stdlib.annotation.*;
            @SpendingValidator
            class RecordRoot {
                record Datum(BigInteger low, BigInteger high) {}
                @Entrypoint
                static boolean validate(Datum datum, BigInteger redeemer, ScriptContext ctx) {
                    BigInteger zero = BigInteger.ZERO;
                    return redeemer.equals(zero);
                }
            }
            """;

    @Test
    void theSourceMapIsWhatItWasBeforeTheFork() {
        var maps = new LinkedHashMap<OptimizationLevel, String>();
        for (var level : List.of(OptimizationLevel.PV11_SAFE, OptimizationLevel.PV11_COMPACT, OptimizationLevel.BASELINE)) {
            var result = new JulcCompiler(StdlibRegistry.defaultRegistry(),
                    new CompilerOptions().setOptimizationLevel(level).setSourceMapEnabled(true)).compile(VALIDATOR);
            assertTrue(!result.hasErrors(), result.diagnostics()::toString);
            var indexed = new TreeMap<>(result.sourceMap().toIndexed(result.program().term()));
            String map = indexed.toString();
            System.out.println("SOURCEMAP " + level + " " + map);
            maps.put(level, map);
        }
        for (var entry : maps.entrySet()) assertEquals(EXPECTED.get(entry.getKey()), entry.getValue(), entry.getKey().toString());
    }

    private static final Map<OptimizationLevel, String> EXPECTED = Map.of(
            OptimizationLevel.PV11_SAFE, "{66=at .(RecordRoot.java:7) validator returned false, 71=at .(RecordRoot.java:7) validator returned false, 225=at .(RecordRoot.java:7) validator returned false, 238=at .(RecordRoot.java:10) return redeemer.equals(zero);, 240=at .(RecordRoot.java:9) BigInteger.ZERO}",
            OptimizationLevel.PV11_COMPACT, "{66=at .(RecordRoot.java:7) validator returned false, 71=at .(RecordRoot.java:7) validator returned false, 225=at .(RecordRoot.java:7) validator returned false, 238=at .(RecordRoot.java:10) return redeemer.equals(zero);, 240=at .(RecordRoot.java:9) BigInteger.ZERO}",
            OptimizationLevel.BASELINE, "{91=at .(RecordRoot.java:7) validator returned false, 337=at .(RecordRoot.java:10) return redeemer.equals(zero);, 338=at .(RecordRoot.java:9) BigInteger.ZERO, 346=at .(RecordRoot.java:7) validator returned false, 375=at .(RecordRoot.java:7) validator returned false}");
}

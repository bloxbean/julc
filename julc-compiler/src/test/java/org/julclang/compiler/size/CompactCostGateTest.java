package org.julclang.compiler.size;

import org.julclang.compiler.CompilerOptions;
import org.julclang.compiler.CompilerTestVm;
import org.julclang.compiler.OptimizationLevel;
import org.julclang.compiler.codegen.SharedBindings;
import org.julclang.compiler.uplc.UplcOptimizer;
import org.julclang.compiler.uplc.compact.CompactPhase;
import org.julclang.core.PlutusData;
import org.julclang.ledger.Address;
import org.julclang.ledger.Credential;
import org.julclang.ledger.OutputDatum;
import org.julclang.ledger.PubKeyHash;
import org.julclang.ledger.ScriptHash;
import org.julclang.ledger.TxId;
import org.julclang.ledger.TxInInfo;
import org.julclang.ledger.TxOut;
import org.julclang.ledger.TxOutRef;
import org.julclang.ledger.Value;
import org.julclang.testkit.ScriptContextTestBuilder;
import org.julclang.vm.JulcVm;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ADR-079's cost gate on V8's scenarios beyond the counter: a hot loop, a large record check beside a loop, and a recursive
 * check beside a handler that checks nothing. Every accepting run costs no more CPU and no more memory at the compact level
 * than at {@code PV11_SAFE}, with O16 and O17 on and off; every run has the same outcome, failure text and traces.
 */
class CompactCostGateTest {

    private static final byte[] OWNER = filled(28, 1);
    private static final byte[] SCRIPT = filled(28, 9);
    private static final TxOutRef REF = new TxOutRef(new TxId(filled(32, 7)), BigInteger.ZERO);
    private static final BigInteger MINIMUM = BigInteger.valueOf(2_000_000);

    private record Scenario(String name, boolean accepts, PlutusData context) {}

    @Test
    void noAcceptingScenarioCostsMore() throws IOException {
        String source = CounterBenchmarkTest.resource("/size/CostGate.java.txt");
        JulcVm vm = CompilerTestVm.pv11();
        var dearer = new ArrayList<String>();
        int accepting = 0;
        for (var off : List.<List<String>>of(List.of(), List.of(SharedBindings.RULE), List.of(UplcOptimizer.SHARED_CLOSED_VALUES_RULE),
                List.of(SharedBindings.RULE, UplcOptimizer.SHARED_CLOSED_VALUES_RULE))) {
            var safe = CounterBenchmarkTest.julc("PV11_SAFE", source, options(OptimizationLevel.PV11_SAFE, off, List.of()));
            for (var rules : List.of(CompactPhase.RULES, List.of(CompactPhase.RULES.get(0)), CompactPhase.RULES.subList(0, 2), CompactPhase.RULES.subList(0, 3))) {
                var disabled = CompactPhase.RULES.stream().filter(rule -> !rules.contains(rule)).toList();
                var compact = CounterBenchmarkTest.julc("PV11_COMPACT", source, options(OptimizationLevel.PV11_COMPACT, off, disabled));
                System.out.printf("%nCostGate without %s, rules %s: %d -> %d FLAT bytes%n", off, rules, safe.flatSize(), compact.flatSize());
                for (var scenario : scenarios()) {
                    var before = CounterBenchmarkTest.Run.of(vm.evaluateWithArgs(safe.program(), List.of(scenario.context())));
                    var after = CounterBenchmarkTest.Run.of(vm.evaluateWithArgs(compact.program(), List.of(scenario.context())));
                    assertEquals(scenario.accepts(), before.accepted(), scenario.name() + " " + before.error());
                    assertEquals(before.accepted(), after.accepted(), scenario.name());
                    assertEquals(before.error(), after.error(), scenario.name());
                    assertEquals(before.traces(), after.traces(), scenario.name());
                    System.out.printf("  %-28s cpu %11d -> %11d  mem %8d -> %8d%n", scenario.name(), before.budget().cpuSteps(),
                            after.budget().cpuSteps(), before.budget().memoryUnits(), after.budget().memoryUnits());
                    if (!scenario.accepts() || rules.size() != CompactPhase.RULES.size()) continue;
                    accepting++;
                    if (after.budget().cpuSteps() > before.budget().cpuSteps() || after.budget().memoryUnits() > before.budget().memoryUnits()) {
                        dearer.add(scenario.name() + " without " + off + ": " + after.budget() + " instead of " + before.budget());
                    }
                }
            }
        }
        assertTrue(accepting > 0);
        assertTrue(dearer.isEmpty(), "dearer at the compact level:\n" + String.join("\n", dearer));
    }

    private static List<Scenario> scenarios() {
        var scenarios = new ArrayList<Scenario>();
        for (int parties : new int[] {1, 5, 20}) {
            scenarios.add(new Scenario("pay " + parties + " parties", true, pay(parties, MINIMUM.longValue())));
        }
        scenarios.add(new Scenario("pay 5 parties, one short", false, pay(5, MINIMUM.longValue() - 1)));
        scenarios.add(new Scenario("audit", true, context(action(1, terms(OWNER)), true, List.of())));
        scenarios.add(new Scenario("audit, other terms", false, context(action(1, terms(filled(28, 2))), true, List.of())));
        scenarios.add(new Scenario("audit, unsigned", false, context(action(1, terms(OWNER)), false, List.of())));
        for (int depth : new int[] {0, 3, 6}) {
            scenarios.add(new Scenario("total of depth " + depth, true,
                    context(action(2, tree(depth), PlutusData.integer(total(depth))), false, List.of())));
        }
        scenarios.add(new Scenario("total, wrong", false, context(action(2, tree(3), PlutusData.integer(total(3) + 1)), false, List.of())));
        scenarios.add(new Scenario("nothing", true, context(action(3), true, List.of())));
        scenarios.add(new Scenario("nothing, unsigned", false, context(action(3), false, List.of())));
        return scenarios;
    }

    /** Each party is paid its share at its own key, beside an output to the script, and every share is checked. */
    private static PlutusData pay(int parties, long share) {
        var list = new ArrayList<PlutusData>();
        var outputs = new ArrayList<TxOut>();
        for (int i = 0; i < parties; i++) {
            byte[] key = filled(28, 20 + i);
            list.add(PlutusData.constr(0, PlutusData.bytes(key), PlutusData.integer(share)));
            outputs.add(new TxOut(new Address(new Credential.PubKeyCredential(new PubKeyHash(key)), Optional.empty()),
                    Value.lovelace(BigInteger.valueOf(share)), new OutputDatum.NoOutputDatum(), Optional.empty()));
        }
        outputs.add(new TxOut(new Address(new Credential.ScriptCredential(new ScriptHash(SCRIPT)), Optional.empty()),
                Value.lovelace(BigInteger.valueOf(5_000_000)), new OutputDatum.NoOutputDatum(), Optional.empty()));
        return context(action(0, PlutusData.list(list.toArray(PlutusData[]::new))), false, outputs);
    }

    private static PlutusData context(PlutusData redeemer, boolean signed, List<TxOut> outputs) {
        var own = new TxOut(new Address(new Credential.ScriptCredential(new ScriptHash(SCRIPT)), Optional.empty()),
                Value.lovelace(BigInteger.valueOf(10_000_000)), new OutputDatum.OutputDatumInline(terms(OWNER)), Optional.empty());
        var builder = ScriptContextTestBuilder.spending(REF, terms(OWNER)).redeemer(redeemer).input(new TxInInfo(REF, own))
                .fee(BigInteger.valueOf(200_000));
        outputs.forEach(builder::output);
        if (signed) builder.signer(OWNER);
        return builder.buildPlutusData();
    }

    private static PlutusData terms(byte[] owner) {
        return PlutusData.constr(0, PlutusData.bytes(owner), PlutusData.integer(MINIMUM), PlutusData.integer(1_700_000_000L),
                PlutusData.bytes(new byte[] {1, 2, 3}), PlutusData.integer(5), PlutusData.integer(6), PlutusData.integer(7),
                PlutusData.integer(8));
    }

    private static PlutusData action(int tag, PlutusData... fields) {
        return PlutusData.constr(tag, fields);
    }

    /** A balanced tree whose leaves are 2,000,000 each, the minimum. */
    private static PlutusData tree(int depth) {
        if (depth == 0) return PlutusData.constr(0, PlutusData.integer(2_000_000));
        return PlutusData.constr(1, tree(depth - 1), tree(depth - 1));
    }

    private static long total(int depth) {
        return 2_000_000L << depth;
    }

    private static CompilerOptions options(OptimizationLevel level, List<String> off, List<String> compactOff) {
        var options = new CompilerOptions().setOptimizationLevel(level);
        off.forEach(options::disableOptimizationRule);
        compactOff.forEach(options::disableOptimizationRule);
        return options;
    }

    private static byte[] filled(int length, int value) {
        byte[] bytes = new byte[length];
        Arrays.fill(bytes, (byte) value);
        return bytes;
    }
}

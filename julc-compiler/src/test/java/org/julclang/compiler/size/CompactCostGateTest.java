package org.julclang.compiler.size;

import org.julclang.compiler.CompactReport;
import org.julclang.compiler.CompilerOptions;
import org.julclang.compiler.CompilerTestVm;
import org.julclang.compiler.JulcCompiler;
import org.julclang.compiler.OptimizationLevel;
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
import org.julclang.stdlib.StdlibRegistry;
import org.julclang.testkit.ScriptContextTestBuilder;
import org.julclang.vm.EvalResult;
import org.julclang.vm.JulcVm;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ADR-079's cost gate on V8's scenarios beyond the counter: a hot loop, a large record check beside a loop, and a recursive
 * check beside a handler that checks nothing. Compare the full level and each named milestone to {@code SAFE}
 * with O17 on and off. O16 is inert here. Milestones may cost more than their predecessors.
 * Check costs on acceptance and outcomes, failure text and traces on every run.
 */
class CompactCostGateTest {

    // Pin the milestones by rule ID so inserting a pass cannot silently change what is tested.
    private static final String INLINE = "pv11.o20.single-use-inline";
    private static final String SIMPLIFY = "pv11.o21.case-simplify";
    private static final String LEADING = "pv11.o22.leading-unit-sharing";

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
        var scenarios = scenarios();
        var previousRules = CompactPhase.LEVEL_RULES.stream()
                .filter(rule -> !rule.equals(CompactPhase.DIRECT_RECURSION_RULE)).toList();
        var milestones = List.of(List.of(INLINE), List.of(INLINE, SIMPLIFY),
                List.of(INLINE, SIMPLIFY, LEADING), CompactPhase.RULES, previousRules, CompactPhase.LEVEL_RULES);
        assertTrue(scenarios.stream().anyMatch(Scenario::accepts));
        for (var off : List.<List<String>>of(List.of(), List.of(UplcOptimizer.SHARED_CLOSED_VALUES_RULE))) {
            var safe = CounterBenchmarkTest.julc("SAFE", source, options(OptimizationLevel.SAFE, off, List.of()));
            var previous = milestone(source, previousRules, off);
            for (var rules : milestones) {
                assertTrue(CompactPhase.LEVEL_RULES.containsAll(rules), rules::toString);
                var compact = rules.equals(previousRules) ? previous : milestone(source, rules, off);
                System.out.printf("%nCostGate without %s, rules %s: %d -> %d FLAT bytes%n", off, rules, safe.flatSize(), compact.flatSize());
                assertTrue(compact.flatSize() < safe.flatSize(), "no compact saving for " + rules + " without " + off);
                for (var scenario : scenarios) {
                    String label = scenario.name() + " without " + off + ", rules " + rules;
                    var before = evaluate(vm, safe, scenario, label);
                    var after = evaluate(vm, compact, scenario, label);
                    assertEquals(scenario.accepts(), before.accepted(), label + " " + before.error());
                    assertEquals(before.accepted(), after.accepted(), label);
                    assertEquals(before.error(), after.error(), label);
                    assertEquals(before.traces(), after.traces(), label);
                    System.out.printf("  %-28s cpu %11d -> %11d  mem %8d -> %8d%n", scenario.name(), before.budget().cpuSteps(),
                            after.budget().cpuSteps(), before.budget().memoryUnits(), after.budget().memoryUnits());
                    if (rules.equals(CompactPhase.LEVEL_RULES)) {
                        var old = evaluate(vm, previous, scenario, label);
                        assertTrue(compact.flatSize() <= previous.flatSize(), label);
                        if (after.budget().cpuSteps() > old.budget().cpuSteps()
                                || after.budget().memoryUnits() > old.budget().memoryUnits()) {
                            dearer.add(label + ": " + after.budget() + " instead of preview 1 " + old.budget());
                        }
                    }
                    if (!scenario.accepts()) continue;
                    if (after.budget().cpuSteps() > before.budget().cpuSteps() || after.budget().memoryUnits() > before.budget().memoryUnits()) {
                        dearer.add(label + ": " + after.budget() + " instead of " + before.budget());
                    }
                }
            }
        }
        assertTrue(dearer.isEmpty(), "dearer at the compact level:\n" + String.join("\n", dearer));
    }

    // Only the first multiplication is guaranteed to run. A binding may charge
    // three extra CEK steps each time the short branch wins (ADR-079 I5).
    @Test
    void shortCircuitLoopBoundsTheMarginalCostOfSharing() {
        String source = """
                import java.math.BigInteger;
                import org.julclang.core.PlutusData;
                import org.julclang.core.types.JulcList;
                import org.julclang.ledger.ScriptContext;
                import org.julclang.stdlib.annotation.*;
                @SpendingValidator
                public class Hot {
                    public record Datum(JulcList<BigInteger> xs) {}
                    @Entrypoint
                    public static boolean validate(Datum datum, PlutusData redeemer, ScriptContext ctx) {
                        boolean ok = true;
                        for (BigInteger x : datum.xs()) {
                            boolean inside = x.multiply(x).compareTo(BigInteger.valueOf(100)) < 0
                                    || x.multiply(x).equals(BigInteger.valueOf(100));
                            ok = ok && inside;
                        }
                        return ok;
                    }
                }
                """;
        var vm = CompilerTestVm.pv11();
        var safe = CounterBenchmarkTest.julc("safe", source, new CompilerOptions().setOptimizationLevel(OptimizationLevel.SAFE));
        var before = milestone(source, List.of(INLINE, SIMPLIFY), List.of());
        var after = milestone(source, List.of(INLINE, SIMPLIFY, LEADING), List.of());
        assertTrue(after.flatSize() < before.flatSize(), "D7 must fire " + before.flatSize() + " -> " + after.flatSize());
        for (int n : new int[]{0, 1, 10, 50}) {
            for (int x : new int[]{2, 10, 11}) {
                var items = new PlutusData[n];
                Arrays.fill(items, PlutusData.integer(x));
                var datum = action(0, PlutusData.list(items));
                var ctx = ScriptContextTestBuilder.spending(REF, datum).redeemer(action(0)).buildPlutusData();
                var label = "n=" + n + " x=" + x;
                var scenario = new Scenario(label, n == 0 || x <= 10, ctx);
                var original = evaluate(vm, safe, scenario, label);
                var base = evaluate(vm, before, scenario, label);
                var shared = evaluate(vm, after, scenario, label);
                for (var run : List.of(original, base, shared)) {
                    assertEquals(scenario.accepts(), run.accepted(), label + " " + run.error());
                    assertEquals(original.error(), run.error(), label);
                    assertEquals(original.traces(), run.traces(), label);
                }
                if (scenario.accepts()) {
                    assertTrue(base.budget().cpuSteps() <= original.budget().cpuSteps(), label + " D5+D6 CPU");
                    assertTrue(base.budget().memoryUnits() <= original.budget().memoryUnits(), label + " D5+D6 memory");
                }
                long cpu = shared.budget().cpuSteps() - base.budget().cpuSteps();
                long mem = shared.budget().memoryUnits() - base.budget().memoryUnits();
                System.out.printf("Hot %s CPU %+d memory %+d vs D5+D6%n", label, cpu, mem);
                assertTrue(cpu <= 48_000L * n, label + " CPU " + cpu);
                assertTrue(mem <= 300L * n, label + " memory " + mem);
            }
        }
    }

    private static CounterBenchmarkTest.Script milestone(String source, List<String> rules, List<String> off) {
        var disabled = CompactPhase.LEVEL_RULES.stream().filter(rule -> !rules.contains(rule)).toList();
        var options = options(OptimizationLevel.COMPACT, off, disabled);
        var result = new JulcCompiler(StdlibRegistry.defaultRegistry(), options).compile(source);
        var script = CounterBenchmarkTest.julc(rules.toString(), result);
        var report = result.compactReport();
        assertEquals(CompactReport.Emitted.COMPACT, report.emitted(), rules::toString);
        assertEquals(script.flatSize(), report.compact().flatBytes());
        assertTrue(report.steps().stream().allMatch(step -> rules.contains(step.rule())));
        return script;
    }

    private static CounterBenchmarkTest.Run evaluate(JulcVm vm, CounterBenchmarkTest.Script script,
                                                      Scenario scenario, String label) {
        var result = vm.evaluateWithArgs(script.program(), List.of(scenario.context()));
        assertFalse(result instanceof EvalResult.BudgetExhausted, label + " exhausted the budget in " + script.label());
        return CounterBenchmarkTest.Run.of(result);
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

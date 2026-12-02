package org.julclang.e2e;

import com.bloxbean.cardano.client.address.AddressProvider;
import com.bloxbean.cardano.client.api.model.Amount;
import com.bloxbean.cardano.client.api.model.Utxo;
import com.bloxbean.cardano.client.api.util.CostModelUtil;
import com.bloxbean.cardano.client.backend.api.DefaultProtocolParamsSupplier;
import com.bloxbean.cardano.client.backend.api.DefaultScriptSupplier;
import com.bloxbean.cardano.client.backend.api.DefaultUtxoSupplier;
import com.bloxbean.cardano.client.common.model.Networks;
import com.bloxbean.cardano.client.function.helper.SignerProviders;
import com.bloxbean.cardano.client.plutus.spec.BigIntPlutusData;
import com.bloxbean.cardano.client.plutus.spec.BytesPlutusData;
import com.bloxbean.cardano.client.plutus.spec.ConstrPlutusData;
import com.bloxbean.cardano.client.plutus.spec.Language;
import com.bloxbean.cardano.client.plutus.spec.ListPlutusData;
import com.bloxbean.cardano.client.plutus.spec.PlutusData;
import com.bloxbean.cardano.client.plutus.spec.PlutusV3Script;
import com.bloxbean.cardano.client.quicktx.ScriptTx;
import com.bloxbean.cardano.client.quicktx.Tx;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.julclang.clientlib.JulcScriptAdapter;
import org.julclang.clientlib.eval.JulcTransactionEvaluator;
import org.julclang.compiler.OptimizationLevel;
import org.julclang.core.flat.UplcFlatDecoder;
import org.julclang.core.flat.UplcFlatEncoder;
import org.julclang.vm.OptimizationCostProfiles;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * ADR-079 V11, the Haskell node gate: {@code :julc-e2e-tests:compactOnChainTest -Pe2e}.
 * <p>
 * The same validator at {@code PV11_SAFE} and at the compact level. Every accepting run is evaluated by the Java VM and by the
 * Haskell node with the same budget, then submitted and confirmed. Every rejecting run is evaluated on the node only, never
 * submitted, and the node's <b>complete</b> output for the compact script must be the safe script's, but for the scripts'
 * hashes: the ledger's log lines, builtin failures included, are seen nowhere else.
 */
@Tag("compact-onchain")
class CompactOnChainTest extends E2ETestBase {

    private record Script(OptimizationLevel level, PlutusV3Script script, String address, String hash) {}

    private record Built(Transaction transaction, Utxo input, BigInteger steps, BigInteger memory) {}

    private record Scenario(String name, PlutusData redeemer) {}

    private static final BigInteger X = BigInteger.valueOf(6);

    private static final List<Scenario> ACCEPTING = List.of(
            new Scenario("sum", sum(List.of(1, 2, 3), 6)),
            new Scenario("divide", action(1, BigIntPlutusData.of(20), BigIntPlutusData.of(3))),
            new Scenario("head", action(2, ints(List.of(6, 1)))),
            new Scenario("index", action(3, BytesPlutusData.of(new byte[] {0, 6}), BigIntPlutusData.of(1))),
            new Scenario("text", action(4, BytesPlutusData.of("abcdef".getBytes(StandardCharsets.UTF_8)))));

    /** Redeemers that fail: by returning false, and in each builtin that can fail here, after a trace. */
    private static final List<Scenario> REJECTING_REDEEMERS = List.of(
            new Scenario("false result", sum(List.of(1, 2), 6)),
            new Scenario("divide by zero", action(1, BigIntPlutusData.of(1), BigIntPlutusData.of(0))),
            new Scenario("head of nil", action(2, ints(List.of()))),
            new Scenario("index out of range", action(3, BytesPlutusData.of(new byte[] {0}), BigIntPlutusData.of(5))),
            new Scenario("invalid UTF-8", action(4, BytesPlutusData.of(new byte[] {(byte) 0xFF}))),
            new Scenario("unknown tag", new ConstrPlutusData(9, ListPlutusData.of())),
            new Scenario("integer where a list is", action(0, BigIntPlutusData.of(1), BigIntPlutusData.of(6))),
            new Scenario("bytes where an integer is", action(1, BytesPlutusData.of(new byte[] {1}), BigIntPlutusData.of(1))));

    /** Datums that fail: CX60's {@code Outer(Inner(x))} with no {@code x}, and two of the wrong shape. */
    private static final List<Scenario> REJECTING_DATUMS = List.of(
            new Scenario("CX60 Outer(Inner()) ", constr(0, constr(0))),
            new Scenario("integer datum", BigIntPlutusData.of(5)),
            new Scenario("bytes where x is", constr(0, constr(0, BytesPlutusData.of(new byte[] {6})))));

    @Override
    @BeforeAll
    void setUp() {
        HaskellScriptCost.requireConfigured();
        super.setUp();
    }

    @Test
    void theCompactScriptDoesOnTheNodeWhatTheSafeOneDoes() throws Exception {
        var params = new DefaultProtocolParamsSupplier(backendService.getEpochService()).getProtocolParams();
        assertEquals(11, params.getProtocolMajorVer());
        assertEquals(0, params.getProtocolMinorVer());
        assertArrayEquals(OptimizationCostProfiles.PLUTUS_V3_PV11_COSTS_V1.costModelParameters(),
                CostModelUtil.getCostModelFromProtocolParams(params, Language.PLUTUS_V3).orElseThrow().getCosts());

        var safe = script(OptimizationLevel.PV11_SAFE);
        var compact = script(OptimizationLevel.PV11_COMPACT);
        assertNotEquals(safe.hash(), compact.hash());

        // The inputs with datums that fail are locked first: a lock spends the account's inputs, which a transaction that
        // is built and not yet submitted holds.
        var failingDatums = new LinkedHashMap<Script, List<Utxo>>();
        for (var script : List.of(safe, compact)) {
            var locked = new ArrayList<Utxo>();
            for (var scenario : REJECTING_DATUMS) locked.add(lock(script, scenario.redeemer()));
            failingDatums.put(script, locked);
        }
        var rejected = new LinkedHashMap<String, String[]>();
        for (var scenario : ACCEPTING) {
            var budgets = new ArrayList<Built>();
            for (var script : List.of(safe, compact)) {
                var built = spend(script, datum(X), scenario.redeemer());
                byte[] cbor = built.transaction().serialize();
                var haskell = HaskellScriptCost.evaluate(cbor);
                assertEquals(0, haskell.exitCode(), haskell.output());
                var costs = new ObjectMapper().readTree(haskell.output());
                assertEquals(1, costs.size(), haskell.output());
                assertEquals(script.hash(), costs.get(0).path("scriptHash").asText());
                var units = costs.get(0).path("executionUnits");
                assertEquals(built.steps(), units.path("steps").bigIntegerValue(), script.level() + " " + scenario.name());
                assertEquals(built.memory(), units.path("memory").bigIntegerValue(), script.level() + " " + scenario.name());
                if (scenario == ACCEPTING.getFirst()) reject(built, failingDatums.get(script), rejected, script == safe ? 0 : 1);
                var submitted = backendService.getTransactionService().submitTransaction(cbor);
                assertTrue(submitted.isSuccessful(), submitted.getResponse());
                waitForConfirmation(submitted.getValue());
                budgets.add(built);
                System.out.printf("COMPACT_GATE_CONFIRMED %s %s cpu=%s mem=%s spend=%s%n",
                        script.level(), scenario.name(), built.steps(), built.memory(), submitted.getValue());
            }
            System.out.printf("COMPACT_GATE_BUDGET %s safe=%s/%s compact=%s/%s%n", scenario.name(),
                    budgets.get(0).steps(), budgets.get(0).memory(), budgets.get(1).steps(), budgets.get(1).memory());
        }

        assertEquals(REJECTING_REDEEMERS.size() + REJECTING_DATUMS.size(), rejected.size());
        for (var entry : rejected.entrySet()) {
            String was = normalized(entry.getValue()[0], safe.hash());
            String is = normalized(entry.getValue()[1], compact.hash());
            System.out.printf("COMPACT_GATE_REJECTED %s%n  safe:    %s%n  compact: %s%n", entry.getKey(),
                    was.replace("\n", "\n           "), is.replace("\n", "\n           "));
            assertEquals(was, is, entry.getKey());
        }
    }

    /** Evaluates the rejecting variants of a built transaction on the node; nothing here is submitted. */
    private static void reject(Built built, List<Utxo> failingDatums, Map<String, String[]> rejected, int column) throws Exception {
        var transaction = built.transaction();
        var witness = transaction.getWitnessSet().getRedeemers().getFirst();
        var redeemer = witness.getData();
        try {
            for (var scenario : REJECTING_REDEEMERS) {
                witness.setData(scenario.redeemer());
                record(rejected, "redeemer " + scenario.name(), column, HaskellScriptCost.evaluate(transaction.serialize()));
            }
        } finally {
            witness.setData(redeemer);
        }
        var inputs = transaction.getBody().getInputs();
        var original = List.copyOf(inputs);
        try {
            for (int d = 0; d < REJECTING_DATUMS.size(); d++) {
                var scenario = REJECTING_DATUMS.get(d);
                var input = failingDatums.get(d);
                inputs.replaceAll(in -> in.getTransactionId().equals(built.input().getTxHash())
                        && in.getIndex() == built.input().getOutputIndex()
                        ? new TransactionInput(input.getTxHash(), input.getOutputIndex()) : in);
                record(rejected, "datum " + scenario.name(), column, HaskellScriptCost.evaluate(transaction.serialize()));
                inputs.clear();
                inputs.addAll(original);
            }
        } finally {
            inputs.clear();
            inputs.addAll(original);
        }
    }

    private static void record(Map<String, String[]> rejected, String name, int column, HaskellScriptCost.Result result) {
        assertNotEquals(0, result.exitCode(), name + ": " + result.output());
        rejected.computeIfAbsent(name, _ -> new String[2])[column] = result.output();
        try {
            var directory = Path.of("build", "compact-gate");
            Files.createDirectories(directory);
            Files.writeString(directory.resolve(name.replaceAll("[^A-Za-z0-9]+", "-") + (column == 0 ? ".safe" : ".compact") + ".txt"),
                    result.output());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * What the node says of the failure: the term that failed and the complete log, the lines that failing builtins write
     * included. The script's context and the encoded arguments and script that follow it differ between any two transactions.
     */
    private static String normalized(String output, String hash) {
        int from = output.indexOf("Script evaluation error");
        int to = output.indexOf("Script base64 encoded arguments");
        assertTrue(from >= 0 && to > from && output.contains(hash), output);
        String failure = output.substring(from, to).strip();
        assertTrue(failure.contains("Caused by:") && failure.contains("Script execution logs:"), failure);
        return failure;
    }

    private Script script(OptimizationLevel level) {
        var result = CompactGateFixture.compile(level);
        assertEquals(level == OptimizationLevel.PV11_COMPACT, CompactGateFixture.compactEmitted(result),
                String.valueOf(result.compactReport()));
        byte[] flat = UplcFlatEncoder.encodeProgram(result.program());
        var decoded = UplcFlatDecoder.decodeProgram(flat);
        assertArrayEquals(flat, UplcFlatEncoder.encodeProgram(decoded));
        var script = JulcScriptAdapter.fromProgram(decoded);
        String hash = JulcScriptAdapter.scriptHash(decoded);
        System.out.printf("COMPACT_GATE_ARTIFACT %s bytes=%d hash=%s%n", level, flat.length, hash);
        return new Script(level, script, AddressProvider.getEntAddress(script, Networks.testnet()).toBech32(), hash);
    }

    private Utxo lock(Script script, PlutusData datum) throws Exception {
        var lock = quickTxBuilder.compose(new Tx()
                        .payToContract(script.address(), Amount.ada(5), datum)
                        .from(testAccount.baseAddress()))
                .withSigner(SignerProviders.signerFrom(testAccount)).complete();
        assertTrue(lock.isSuccessful(), lock.toString());
        waitForConfirmation(lock.getValue());
        return exactUtxo(script.address(), lock.getValue());
    }

    private Built spend(Script script, PlutusData datum, PlutusData redeemer) throws Exception {
        Utxo input = lock(script, datum);
        var evaluator = new JulcTransactionEvaluator(
                new DefaultUtxoSupplier(backendService.getUtxoService()),
                new DefaultProtocolParamsSupplier(backendService.getEpochService()),
                new DefaultScriptSupplier(backendService.getScriptService()));
        var transaction = quickTxBuilder.compose(new ScriptTx()
                        .collectFrom(input, redeemer)
                        .payToAddress(testAccount.baseAddress(), Amount.ada(4))
                        .attachSpendingValidator(script.script()))
                .withTxEvaluator(evaluator)
                .withSigner(SignerProviders.signerFrom(testAccount))
                .feePayer(testAccount.baseAddress()).collateralPayer(testAccount.baseAddress())
                .buildAndSign();
        var local = evaluator.evaluateTx(transaction.serialize(), Set.of(input));
        assertTrue(local.isSuccessful(), local.getResponse());
        var budget = local.getValue().getFirst().getExUnits();
        assertEquals(budget, transaction.getWitnessSet().getRedeemers().getFirst().getExUnits());
        return new Built(transaction, input, budget.getSteps(), budget.getMem());
    }

    private static PlutusData datum(BigInteger x) {
        return constr(0, constr(0, BigIntPlutusData.of(x)));
    }

    private static PlutusData sum(List<Integer> items, long expected) {
        return action(0, ints(items), BigIntPlutusData.of(expected));
    }

    private static PlutusData ints(List<Integer> items) {
        return ListPlutusData.of(items.stream().map(i -> BigIntPlutusData.of(i)).toArray(PlutusData[]::new));
    }

    private static PlutusData action(int tag, PlutusData... fields) {
        return constr(tag, fields);
    }

    private static ConstrPlutusData constr(int tag, PlutusData... fields) {
        return new ConstrPlutusData(tag, ListPlutusData.of(fields));
    }
}

package org.julclang.e2e;

import com.bloxbean.cardano.client.address.AddressProvider;
import com.bloxbean.cardano.client.api.common.OrderEnum;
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
import org.julclang.compiler.CompilationContext;
import org.julclang.compiler.CompilerOptions;
import org.julclang.compiler.OptimizationLevel;
import org.julclang.compiler.uplc.compact.CompactPhase;
import org.julclang.core.Constant;
import org.julclang.core.DefaultFun;
import org.julclang.core.Program;
import org.julclang.core.Term;
import org.julclang.core.flat.UplcFlatDecoder;
import org.julclang.core.flat.UplcFlatEncoder;
import org.julclang.vm.OptimizationCostProfiles;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * ADR-079 V11, the Haskell node gate: {@code :julc-e2e-tests:compactOnChainTest -Pe2e}.
 * <p>
 * The same validator at {@code PV11_SAFE} and at the compact level, and raw programs written for the rules' side
 * conditions, rewritten by the compact phase. Every accepting run is evaluated by the Java VM and by the node with the same
 * budget, costs no more at the compact level, and is submitted and confirmed. Every rejecting run is evaluated on the node
 * only, never submitted. For each, the node must name the expected script, and report the expected failing term and
 * exactly the expected log, in order, at both levels: the ledger's log lines, builtin failures included, are seen nowhere
 * else. A success path's traces are seen through a companion run that takes it and then fails.
 */
@Tag("compact-onchain")
class CompactOnChainTest extends E2ETestBase {

    private record Script(String label, PlutusV3Script script, String address, String hash) {}

    private record Built(Transaction transaction, Utxo input, BigInteger steps, BigInteger memory) {}

    private record Accepting(String name, PlutusData redeemer) {}

    /**
     * A run the node must reject, with what it must report at both levels: a part of the failing term, and the log. A null
     * datum keeps the good one; a null redeemer keeps the first accepting one.
     */
    private record Rejecting(String name, PlutusData datum, PlutusData redeemer, String cause, List<String> log) {}

    /** A raw program {@code \ctx. body}, rejected, with what the node must report. */
    private record Raw(String name, Term body, String cause, List<String> log) {}

    /** What the node reports of a failure: the script it names, the failing term, and the log in order. */
    record Failure(String witness, String cause, List<String> log) {}

    private static final BigInteger X = BigInteger.valueOf(6);
    private static final String NOT_EMPTY = "Expected a non-empty list but got an empty one";

    private static final List<Accepting> ACCEPTING = List.of(
            new Accepting("sum", sum(List.of(1, 2, 3), 6)),
            new Accepting("divide", action(1, BigIntPlutusData.of(20), BigIntPlutusData.of(3))),
            new Accepting("head", action(2, ints(List.of(6, 1)))),
            new Accepting("index", action(3, BytesPlutusData.of(new byte[] {0, 6}), BigIntPlutusData.of(1))),
            new Accepting("text", action(4, BytesPlutusData.of("abcdef".getBytes(StandardCharsets.UTF_8)))));

    private static final List<Rejecting> REJECTING = List.of(
            // Each accepting path, taken and then failing at its end, so that its traces are seen.
            new Rejecting("sum, false result", null, sum(List.of(1, 2), 6), "(error)", List.of("datum read", "item", "item")),
            new Rejecting("sum of three, false result", null, sum(List.of(1, 2, 4), 6), "(error)",
                    List.of("datum read", "item", "item", "item")),
            new Rejecting("divide, false result", null, action(1, BigIntPlutusData.of(21), BigIntPlutusData.of(3)), "(error)",
                    List.of("datum read", "dividing")),
            new Rejecting("head, false result", null, action(2, ints(List.of(5, 1))), "(error)", List.of("datum read", "head")),
            new Rejecting("index, false result", null, action(3, BytesPlutusData.of(new byte[] {0, 5}), BigIntPlutusData.of(1)),
                    "(error)", List.of("datum read", "index")),
            new Rejecting("text, false result", null, action(4, BytesPlutusData.of("abcde".getBytes(StandardCharsets.UTF_8))),
                    "(error)", List.of("datum read", "text")),
            // Each builtin that can fail here, after the traces before it.
            new Rejecting("divide by zero", null, action(1, BigIntPlutusData.of(1), BigIntPlutusData.of(0)),
                    "(builtin quotientInteger)", List.of("datum read", "dividing", "Cannot divide by zero")),
            new Rejecting("head of nil", null, action(2, ints(List.of())), "(builtin headList)",
                    List.of("datum read", "head", NOT_EMPTY)),
            new Rejecting("index out of range", null, action(3, BytesPlutusData.of(new byte[] {0}), BigIntPlutusData.of(5)),
                    "(builtin indexByteString)", List.of("datum read", "index", "Index out of bounds")),
            new Rejecting("invalid UTF-8", null, action(4, BytesPlutusData.of(new byte[] {(byte) 0xFF})),
                    "(builtin decodeUtf8)", List.of("datum read", "text", "decodeUtf8: invalid input")),
            // The boundary's checks, before any trace of the validator's.
            new Rejecting("unknown tag", null, new ConstrPlutusData(9, ListPlutusData.of()), "(error)", List.of()),
            new Rejecting("integer where a list is", null, action(0, BigIntPlutusData.of(1), BigIntPlutusData.of(6)),
                    "(builtin unListData)", List.of("Expected the List constructor but got a different one")),
            new Rejecting("bytes where an integer is", null, action(1, BytesPlutusData.of(new byte[] {1}), BigIntPlutusData.of(1)),
                    "(builtin unIData)", List.of("Expected the I constructor but got a different one")),
            new Rejecting("integer where bytes are", null, action(4, BigIntPlutusData.of(7)), "(builtin unBData)",
                    List.of("Expected the B constructor but got a different one")),
            new Rejecting("CX60 Outer(Inner())", constr(0, constr(0)), null, "(builtin headList)", List.of(NOT_EMPTY)),
            new Rejecting("integer datum", BigIntPlutusData.of(5), null, "(builtin unConstrData)",
                    List.of("Expected the Constr constructor but got a different one")),
            new Rejecting("bytes where x is", constr(0, constr(0, BytesPlutusData.of(new byte[] {6}))), null,
                    "(builtin unIData)", List.of("Expected the I constructor but got a different one")),
            // Two malformed roots: which is checked first, and so which failure is seen, stays (I8).
            new Rejecting("both roots malformed", constr(0, constr(0)), action(4, BigIntPlutusData.of(7)), "(builtin unBData)",
                    List.of("Expected the B constructor but got a different one")));

    private static final Term UNIT = Term.const_(Constant.unit());
    private static final Term HEAD = Term.force(Term.builtin(DefaultFun.HeadList));
    private static final Term NIL = call(Term.builtin(DefaultFun.MkNilData), UNIT);

    /** V5's directed programs, each for a side condition of D5, D6 or D7 that a wrong rule would break. */
    private static final List<Raw> RAW = List.of(
            // D7: a repeated read that dominates but does not lead; binding it would fail before the trace.
            new Raw("a trace before a repeated failing read", let(NIL, new Term.Constr(0, List.of(
                    trace("first", integer(0)), call(HEAD, Term.var(1)), call(HEAD, Term.var(1)), call(HEAD, Term.var(1))))),
                    "(builtin headList)", List.of("first", NOT_EMPTY)),
            // D5b: a value read after a trace stays where it is, and fails first.
            new Raw("a failing value read after a trace", let(call(Term.builtin(DefaultFun.DivideInteger), integer(1), integer(0)),
                    call(Term.builtin(DefaultFun.AddInteger), trace("before", integer(1)), Term.var(1))),
                    "(builtin divideInteger)", List.of("Cannot divide by zero")),
            // D6: a list is not a Boolean; case on it applies the branch to its head and tail.
            new Raw("a list where a Boolean is", let(call(Term.force(Term.builtin(DefaultFun.MkCons)),
                    Term.const_(Constant.data(new org.julclang.core.PlutusData.IntData(BigInteger.ONE))), NIL),
                    new Term.Case(new Term.Case(Term.var(1), List.of(bool(false), bool(true))),
                            List.of(Term.lam("h", Term.lam("t", integer(7))), Term.lam("h", Term.lam("t", integer(8)))))),
                    "(con bool False)", List.of()),
            // D5's unused bindings: a builtin forced more than its type arity is not trivial, and fails.
            new Raw("an over-forced builtin bound and not read", let(Term.force(HEAD), UNIT), "(force (force (builtin headList)))", List.of()),
            // D6: a tag wider than 32 bits selects no branch.
            new Raw("a tag wider than 32 bits", new Term.Case(new Term.Constr(1L << 32, List.of()), List.of(integer(1), Term.error())),
                    "(constr 4294967296)", List.of()),
            // D5: an argument that fails, after a function that traces.
            new Raw("a failing argument after a function that traces", Term.apply(trace("f", Term.lam("x", Term.var(1))), Term.error()),
                    "(error)", List.of("f")));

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

        var safe = fixture(OptimizationLevel.PV11_SAFE);
        var compact = fixture(OptimizationLevel.PV11_COMPACT);
        assertNotEquals(safe.hash(), compact.hash());
        var raw = new LinkedHashMap<Raw, Script[]>();
        for (var program : RAW) raw.put(program, rawScripts(program));

        // Everything a rejecting run spends is locked first: a lock spends the account's inputs, which a transaction that is
        // built and not yet submitted holds.
        var locked = new LinkedHashMap<String, Utxo>();
        for (var script : List.of(safe, compact)) {
            for (var rejecting : REJECTING) {
                if (rejecting.datum() != null) locked.put(script.label() + rejecting.name(), lock(script, rejecting.datum()));
            }
        }
        for (var scripts : raw.values()) {
            for (var script : scripts) locked.put(script.label(), lock(script, BigIntPlutusData.of(0)));
        }

        var failures = new LinkedHashMap<String, Failure[]>();
        for (var accepting : ACCEPTING) {
            var budgets = new ArrayList<Built>();
            for (var script : List.of(safe, compact)) {
                int column = script == safe ? 0 : 1;
                var built = spend(script, datum(X), accepting.redeemer());
                byte[] cbor = built.transaction().serialize();
                var haskell = HaskellScriptCost.evaluate(cbor);
                assertEquals(0, haskell.exitCode(), haskell.output());
                var costs = new ObjectMapper().readTree(haskell.output());
                assertEquals(1, costs.size(), haskell.output());
                assertEquals(script.hash(), costs.get(0).path("scriptHash").asText());
                var units = costs.get(0).path("executionUnits");
                assertEquals(built.steps(), units.path("steps").bigIntegerValue(), script.label() + " " + accepting.name());
                assertEquals(built.memory(), units.path("memory").bigIntegerValue(), script.label() + " " + accepting.name());
                if (accepting == ACCEPTING.getFirst()) {
                    for (var rejecting : REJECTING) {
                        var input = rejecting.datum() == null ? null : locked.get(script.label() + rejecting.name());
                        failures.computeIfAbsent(rejecting.name(), _ -> new Failure[2])[column] =
                                failure(rejecting.name(), script, evaluate(built, input, rejecting.redeemer(), null));
                    }
                    for (var entry : raw.entrySet()) {
                        var rawScript = entry.getValue()[column];
                        failures.computeIfAbsent("raw: " + entry.getKey().name(), _ -> new Failure[2])[column] =
                                failure("raw " + entry.getKey().name(), rawScript,
                                        evaluate(built, locked.get(rawScript.label()), null, rawScript.script()));
                    }
                }
                var submitted = backendService.getTransactionService().submitTransaction(cbor);
                assertTrue(submitted.isSuccessful(), submitted.getResponse());
                waitForConfirmation(submitted.getValue());
                budgets.add(built);
                System.out.printf("COMPACT_GATE_CONFIRMED %s %s cpu=%s mem=%s spend=%s%n",
                        script.label(), accepting.name(), built.steps(), built.memory(), submitted.getValue());
            }
            var was = budgets.get(0);
            var is = budgets.get(1);
            System.out.printf("COMPACT_GATE_BUDGET %s safe=%s/%s compact=%s/%s%n", accepting.name(), was.steps(), was.memory(),
                    is.steps(), is.memory());
            // The cost gate: no accepting run costs more at the compact level.
            assertTrue(is.steps().compareTo(was.steps()) <= 0 && is.memory().compareTo(was.memory()) <= 0, accepting.name());
        }

        var expected = new LinkedHashSet<String>();
        REJECTING.forEach(r -> expected.add(r.name()));
        RAW.forEach(r -> expected.add("raw: " + r.name()));
        assertEquals(expected, failures.keySet());
        for (var rejecting : REJECTING) check(rejecting.name(), failures.get(rejecting.name()), rejecting.cause(), rejecting.log());
        for (var program : RAW) check("raw: " + program.name(), failures.get("raw: " + program.name()), program.cause(), program.log());
    }

    /** Both levels report the expected failure, and the same one. */
    private static void check(String name, Failure[] failure, String cause, List<String> log) {
        var was = failure[0];
        var is = failure[1];
        System.out.printf("COMPACT_GATE_REJECTED %s%n  cause: %s%n  log:   %s%n", name, was.cause().replace("\n", " "), was.log());
        assertTrue(was.cause().contains(cause), name + ": " + was.cause());
        assertEquals(log, was.log(), name);
        assertEquals(was.cause(), is.cause(), name);
        assertEquals(was.log(), is.log(), name);
    }

    /**
     * {@code built} evaluated on the node with its input, redeemer or script replaced, where given; nothing is submitted, and
     * {@code built} is as it was afterwards.
     */
    private static HaskellScriptCost.Result evaluate(Built built, Utxo input, PlutusData redeemer, PlutusV3Script script)
            throws Exception {
        var transaction = built.transaction();
        var witness = transaction.getWitnessSet().getRedeemers().getFirst();
        var originalRedeemer = witness.getData();
        var inputs = transaction.getBody().getInputs();
        var originalInputs = List.copyOf(inputs);
        var originalScripts = transaction.getWitnessSet().getPlutusV3Scripts();
        try {
            if (redeemer != null) witness.setData(redeemer);
            if (input != null) {
                inputs.replaceAll(in -> in.getTransactionId().equals(built.input().getTxHash())
                        && in.getIndex() == built.input().getOutputIndex()
                        ? new TransactionInput(input.getTxHash(), input.getOutputIndex()) : in);
            }
            if (script != null) transaction.getWitnessSet().setPlutusV3Scripts(new ArrayList<>(List.of(script)));
            return HaskellScriptCost.evaluate(transaction.serialize());
        } finally {
            witness.setData(originalRedeemer);
            inputs.clear();
            inputs.addAll(originalInputs);
            transaction.getWitnessSet().setPlutusV3Scripts(originalScripts);
        }
    }

    private static final Pattern WITNESS = Pattern.compile(
            "^Error: Plutus script at: ScriptWitnessIndexTxIn 0 with hash: Just \"([0-9a-f]{56})\" errored with:", Pattern.MULTILINE);
    private static final Pattern FOOTER = Pattern.compile("^Script base64 encoded arguments: [A-Za-z0-9+/=]*$", Pattern.MULTILINE);

    /** The node's report of a rejected run, for {@code script}, which it must name. */
    private static Failure failure(String name, Script script, HaskellScriptCost.Result result) {
        String output = result.output();
        save(name, script, output);
        assertNotEquals(0, result.exitCode(), name + ": " + output);
        var parsed = parse(output);
        assertEquals(script.hash(), parsed.witness(), name + ": the failing script");
        return parsed;
    }

    /**
     * The script, the failing term and the log of a report: the log runs from "Script execution logs:" to the footer of the
     * encoded arguments, one message a line, and its lines are kept as they are. The separator line before the footer is not
     * a message.
     */
    static Failure parse(String output) {
        var witness = WITNESS.matcher(output);
        assertTrue(witness.find(), output);
        int caused = output.indexOf("\nCaused by: ");
        int logs = output.indexOf("\nScript execution logs:", caused);
        assertTrue(caused >= 0 && logs > caused, output);
        var footer = FOOTER.matcher(output);
        int end = -1;
        while (footer.find()) if (footer.start() > logs) end = footer.start();
        assertTrue(end > logs, output);
        String cause = output.substring(caused + "\nCaused by: ".length(), logs);
        String block = output.substring(logs + "\nScript execution logs:".length(), end);
        if (block.startsWith(" ")) block = block.substring(1);
        var lines = new ArrayList<>(List.of(block.split("\n", -1)));
        // The block is each message with its line break, and one empty separator line: split, that is the messages and
        // exactly two empty strings. Only those two go: a last message that is itself empty is a message (Codex CX-R20).
        if (lines.size() >= 2 && lines.getLast().isEmpty() && lines.get(lines.size() - 2).isEmpty()) {
            lines.removeLast();
            lines.removeLast();
        } else if (lines.equals(List.of(""))) {
            lines.clear();
        }
        return new Failure(witness.group(1), cause, List.copyOf(lines));
    }

    private static void save(String name, Script script, String output) {
        try {
            var directory = Path.of("build", "compact-gate");
            Files.createDirectories(directory);
            Files.writeString(directory.resolve(name.replaceAll("[^A-Za-z0-9]+", "-") + "." + script.label() + ".txt"), output);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private Script fixture(OptimizationLevel level) {
        var result = CompactGateFixture.compile(level);
        assertEquals(level == OptimizationLevel.PV11_COMPACT, CompactGateFixture.compactEmitted(result),
                String.valueOf(result.compactReport()));
        return script(level == OptimizationLevel.PV11_SAFE ? "safe" : "compact", result.program());
    }

    /** A raw program as written, and as the compact phase makes it, which must differ. */
    private Script[] rawScripts(Raw raw) {
        // An unread trivial binding around the body, so that D5 has something to rewrite whatever it does to the body.
        Term term = Term.lam("ctx", Term.apply(Term.lam("u", raw.body()), UNIT));
        var safe = new Program(1, 1, 0, term);
        var context = CompilationContext.resolve(new CompilerOptions().setOptimizationLevel(OptimizationLevel.PV11_COMPACT));
        var compact = CompactPhase.run(safe, context);
        assertNotEquals(UplcFlatEncoder.encodeProgram(safe).length, UplcFlatEncoder.encodeProgram(compact).length, raw.name());
        String label = raw.name().replaceAll("[^A-Za-z0-9]+", "-");
        return new Script[] {script("safe-" + label, safe), script("compact-" + label, compact)};
    }

    private Script script(String label, Program program) {
        byte[] flat = UplcFlatEncoder.encodeProgram(program);
        var decoded = UplcFlatDecoder.decodeProgram(flat);
        assertArrayEquals(flat, UplcFlatEncoder.encodeProgram(decoded));
        var script = JulcScriptAdapter.fromProgram(decoded);
        String hash = JulcScriptAdapter.scriptHash(decoded);
        System.out.printf("COMPACT_GATE_ARTIFACT %s bytes=%d hash=%s%n", label, flat.length, hash);
        return new Script(label, script, AddressProvider.getEntAddress(script, Networks.testnet()).toBech32(), hash);
    }

    private Utxo lock(Script script, PlutusData datum) throws Exception {
        var lock = quickTxBuilder.compose(new Tx()
                        .payToContract(script.address(), Amount.ada(5), datum)
                        .from(testAccount.baseAddress()))
                .withSigner(SignerProviders.signerFrom(testAccount)).complete();
        assertTrue(lock.isSuccessful(), lock.toString());
        waitForConfirmation(lock.getValue());
        return newest(script.address(), lock.getValue());
    }

    /** The output of {@code hash} at {@code address}, looked for among the newest first, so that old outputs do not hide it. */
    private Utxo newest(String address, String hash) throws Exception {
        for (int attempt = 0; attempt < 10; attempt++) {
            for (int page = 1; page <= 5; page++) {
                var result = backendService.getUtxoService().getUtxos(address, 100, page, OrderEnum.desc);
                assertTrue(result.isSuccessful(), result.getResponse());
                var match = result.getValue().stream().filter(u -> hash.equals(u.getTxHash())).findFirst();
                if (match.isPresent()) return match.get();
                if (result.getValue().size() < 100) break;
            }
            Thread.sleep(1000);
        }
        throw new AssertionError("Missing exact script UTXO for " + hash);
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

    private static Term call(Term function, Term... arguments) {
        for (var argument : arguments) function = Term.apply(function, argument);
        return function;
    }

    private static Term let(Term value, Term body) {
        return Term.apply(Term.lam("x", body), value);
    }

    private static Term trace(String message, Term value) {
        return call(Term.force(Term.builtin(DefaultFun.Trace)), Term.const_(Constant.string(message)), value);
    }

    private static Term integer(long value) {
        return Term.const_(Constant.integer(value));
    }

    private static Term bool(boolean value) {
        return Term.const_(Constant.bool(value));
    }
}

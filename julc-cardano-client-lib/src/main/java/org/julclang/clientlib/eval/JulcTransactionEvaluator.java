package org.julclang.clientlib.eval;

import com.bloxbean.cardano.client.api.ProtocolParamsSupplier;
import com.bloxbean.cardano.client.api.ScriptSupplier;
import com.bloxbean.cardano.client.api.TransactionEvaluator;
import com.bloxbean.cardano.client.api.UtxoSupplier;
import com.bloxbean.cardano.client.api.exception.ApiException;
import com.bloxbean.cardano.client.api.model.EvaluationResult;
import com.bloxbean.cardano.client.api.model.Result;
import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.bloxbean.cardano.client.transaction.raw.RawTx;
import com.bloxbean.cardano.client.spec.Era;
import org.julclang.vm.LedgerEvaluationTarget;
import org.julclang.vm.ProtocolVersion;
import org.julclang.core.PlutusData;
import org.julclang.vm.EvalOptions;
import org.julclang.vm.JulcVmProvider;
import com.bloxbean.cardano.client.api.model.Utxo;
import com.bloxbean.cardano.client.api.util.CostModelUtil;
import com.bloxbean.cardano.client.plutus.spec.*;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import org.julclang.clientlib.JulcScriptAdapter;
import org.julclang.clientlib.JulcScriptLoader;
import org.julclang.core.Constant;
import org.julclang.core.Program;
import org.julclang.core.Term;
import org.julclang.core.source.SourceMap;
import org.julclang.ledger.*;
import org.julclang.vm.EvalResult;
import org.julclang.vm.ExBudget;
import org.julclang.vm.PlutusLanguage;
import org.julclang.vm.trace.ExecutionTraceEntry;
import org.julclang.vm.trace.FailureReportBuilder;
import org.julclang.vm.trace.FailureReportFormatter;

import java.math.BigInteger;
import java.util.*;

/**
 * Local Plutus script cost evaluator using the JuLC CEK machine.
 * <p>
 * Implements CCL's {@link TransactionEvaluator} interface for seamless integration
 * with {@code QuickTxBuilder}:
 * <pre>{@code
 * var evaluator = new JulcTransactionEvaluator(
 *     utxoSupplier, protocolParamsSupplier, scriptSupplier);
 *
 * quickTxBuilder.compose(scriptTx)
 *     .withTxEvaluator(evaluator)
 *     .withSigner(signer)
 *     .complete();
 * }</pre>
 *
 * <p>For PV12 supply the ordered cost model for each used language. Use
 * {@link #evaluateDijkstra} for a transaction containing sub-transactions.
 *
 * <p><b>Thread-safety:</b> an instance is <b>not</b> thread-safe. Each {@link #evaluateTx} call
 * (re)configures the cost model on a cached VM provider and then evaluates on it; the registered
 * source maps/programs and trace flags are also mutable instance state. Concurrent use of a single
 * instance can therefore race (e.g. one call reconfiguring the provider's cost model while another
 * is evaluating). <b>Create a new {@code JulcTransactionEvaluator} per transaction / evaluation
 * context (or confine one instance to a single thread); do not share an instance across threads.</b>
 * Note: this warning is about this evaluator's per-call reconfiguration and mutable state.
 * Do not rely on a cached provider inside this evaluator for concurrent evaluateTx calls.
 */
public class JulcTransactionEvaluator implements TransactionEvaluator {

    private static final int SUB_TRANSACTIONS = 23;

    private final UtxoSupplier utxoSupplier;
    private final ProtocolParamsSupplier protocolParamsSupplier;
    private final ScriptSupplier scriptSupplier;
    private final SlotConfig slotConfig;

    private JulcVmProvider provider;
    private ProtocolVersion providerVersion;

    // Source map support
    private final Map<String, SourceMap> scriptSourceMaps = new HashMap<>();
    private final Map<String, Program> scriptPrograms = new HashMap<>();
    private boolean executionTraceEnabled = false;
    private boolean builtinTraceEnabled = true;

    // Last execution traces (per redeemer tag+index) from the most recent evaluateTx call
    private volatile Map<String, List<ExecutionTraceEntry>> lastTraces = Map.of();

    /**
     * Create an evaluator without slot-to-POSIX conversion.
     * Slot numbers will be passed directly in the validity range.
     */
    public JulcTransactionEvaluator(UtxoSupplier utxoSupplier,
                                    ProtocolParamsSupplier protocolParamsSupplier,
                                    ScriptSupplier scriptSupplier) {
        this(utxoSupplier, protocolParamsSupplier, scriptSupplier, null);
    }

    /**
     * Create an evaluator with slot-to-POSIX conversion for time-sensitive scripts.
     */
    public JulcTransactionEvaluator(UtxoSupplier utxoSupplier,
                                    ProtocolParamsSupplier protocolParamsSupplier,
                                    ScriptSupplier scriptSupplier,
                                    SlotConfig slotConfig) {
        this.utxoSupplier = Objects.requireNonNull(utxoSupplier, "utxoSupplier");
        this.protocolParamsSupplier = Objects.requireNonNull(protocolParamsSupplier, "protocolParamsSupplier");
        this.scriptSupplier = scriptSupplier;
        this.slotConfig = slotConfig;
    }

    /**
     * Register a script with its source map from a {@link JulcScriptLoader.LoadResult}.
     * <p>
     * The pre-deserialized program is used during evaluation to preserve Term object
     * identity, which is required for source map lookups.
     *
     * @param scriptHash the script hash (hex string)
     * @param loadResult the LoadResult from {@code JulcScriptLoader.loadWithSourceMap()}
     */
    public void registerScript(String scriptHash, JulcScriptLoader.LoadResult loadResult) {
        if (loadResult.sourceMap() != null) {
            scriptSourceMaps.put(scriptHash, loadResult.sourceMap());
        }
        if (loadResult.program() != null) {
            scriptPrograms.put(scriptHash, loadResult.program());
        }
    }

    /**
     * Set a source map for a specific script hash.
     *
     * @param scriptHash the script hash (hex string)
     * @param sourceMap  the source map
     */
    public void setSourceMap(String scriptHash, SourceMap sourceMap) {
        scriptSourceMaps.put(scriptHash, sourceMap);
    }

    /**
     * Set a pre-deserialized program for a specific script hash.
     * Needed for Term identity when source maps are used.
     *
     * @param scriptHash the script hash (hex string)
     * @param program    the pre-deserialized program
     */
    public void setProgram(String scriptHash, Program program) {
        scriptPrograms.put(scriptHash, program);
    }

    /**
     * Enable or disable execution tracing (per-step source line and budget tracking).
     * This is the heavier tracing option — requires source maps for useful output.
     * <p>
     * For lightweight diagnostics that show <em>what values</em> caused a failure,
     * use {@link #enableBuiltinTrace(boolean)} instead (enabled by default).
     *
     * @param enabled true to enable execution tracing
     */
    public void enableTracing(boolean enabled) {
        this.executionTraceEnabled = enabled;
    }

    /**
     * Enable or disable builtin trace collection.
     * When enabled, the last N builtin executions (function name, argument values,
     * result value) are captured and included in failure messages. This shows
     * developers <em>what values</em> the comparison evaluated to.
     * <p>
     * <b>Enabled by default.</b> Overhead is negligible (fixed-size ring buffer of 20 entries).
     * Disable with {@code enableBuiltinTrace(false)} for zero-overhead production evaluation.
     * <p>
     * Example failure output with builtin trace enabled:
     * <pre>
     * FAIL: Error term encountered
     *   LessThanEqualsInteger(5, 3) → False
     *
     *   Last builtins:
     *     UnIData(&lt;Data&gt;) → 5
     *     UnIData(&lt;Data&gt;) → 3
     *     LessThanEqualsInteger(5, 3) → False
     *
     *   Budget: CPU=1,234,567  Mem=45,678
     * </pre>
     *
     * @param enabled true to enable builtin tracing, false to disable
     */
    public void enableBuiltinTrace(boolean enabled) {
        this.builtinTraceEnabled = enabled;
    }

    /**
     * Get the execution traces from the most recent {@link #evaluateTx} call.
     * <p>
     * Returns a map keyed by redeemer tag and index (e.g., "SPEND[0]").
     * Only populated when tracing is enabled. Empty if tracing is off or no
     * evaluation has been performed.
     *
     * @return unmodifiable map of redeemer key → execution trace entries
     */
    public Map<String, List<ExecutionTraceEntry>> getLastTraces() {
        return lastTraces;
    }

    @Override
    public Result<List<EvaluationResult>> evaluateTx(byte[] cbor, Set<Utxo> inputUtxos) throws ApiException {
        lastTraces = Map.of();
        try {
            if (RawTx.lenient(cbor).bodyField(SUB_TRANSACTIONS).isPresent()) {
                return Result.error("Sub-transactions require evaluateDijkstra to identify each body");
            }
            var tx = Transaction.deserialize(cbor);
            if (tx.getWitnessSet() == null || tx.getWitnessSet().getRedeemers() == null
                    || tx.getWitnessSet().getRedeemers().isEmpty()) {
                return Result.<List<EvaluationResult>>success("OK").withValue(List.of());
            }
            var params = protocolParamsSupplier.getProtocolParams();
            int major = params.getProtocolMajorVer() == null ? 10 : params.getProtocolMajorVer();
            if (major == 12) {
                var estimates = evaluateBatch(cbor, inputUtxos, params);
                if (!estimates.isSuccessful()) return Result.error(estimates.getResponse());
                return Result.<List<EvaluationResult>>success("OK").withValue(estimates.getValue().stream()
                        .map(BodyEstimate::result).toList());
            }
            var converter = new CclTxConverter(tx, cbor, inputUtxos, utxoSupplier, slotConfig, major);
            return evaluateBody(tx, converter, converter.buildTxInfo(), params, major, null);
        } catch (Exception e) {
            return Result.error("Transaction evaluation failed: " + e.getMessage());
        }
    }

    /** The parent has an empty index. Child indices are zero-based in signed body order. */
    public record BodyEstimate(String txId, OptionalInt subTransactionIndex, EvaluationResult result) {}

    /** Estimate each body independently. The declared redeemer budgets are placeholders. */
    public Result<List<BodyEstimate>> evaluateDijkstra(byte[] cbor, Set<Utxo> inputUtxos) {
        lastTraces = Map.of();
        try {
            var params = protocolParamsSupplier.getProtocolParams();
            if (!Integer.valueOf(12).equals(params.getProtocolMajorVer())) {
                return Result.error("Dijkstra evaluation requires protocol version 12");
            }
            return evaluateBatch(cbor, inputUtxos, params);
        } catch (Exception e) {
            return Result.error("Dijkstra evaluation failed: " + e.getMessage());
        }
    }

    private Result<List<BodyEstimate>> evaluateBatch(byte[] cbor, Set<Utxo> inputs, ProtocolParams params) {
        RawTx parent = RawTx.of(cbor);
        var children = parent.body(Era.Dijkstra).subTransactions();
        var contexts = new ArrayList<DijkstraContext>();
        var estimates = new ArrayList<BodyEstimate>();
        var traces = new LinkedHashMap<String, List<ExecutionTraceEntry>>();
        var seen = new HashSet<String>();
        for (int i = 0; i <= children.size(); i++) {
            boolean top = i == children.size();
            RawTx raw = top ? parent : children.get(i);
            String id = HexFormat.of().formatHex(raw.txId());
            OptionalInt index = top ? OptionalInt.empty() : OptionalInt.of(i);
            String label = (top ? "parent" : "child[" + i + "]") + " " + id;
            try {
                if (!seen.add(id)) throw new IllegalArgumentException("Duplicate body ID");
                var body = raw.body(Era.Dijkstra);
                if (!top && !body.subTransactions().isEmpty()) {
                    throw new IllegalArgumentException("Nested sub-transactions are unsupported");
                }
                byte[] bytes = raw.span().bytes();
                Transaction tx = Transaction.deserialize(bytes, Era.Dijkstra);
                var converter = new CclTxConverter(tx, bytes, inputs, utxoSupplier, slotConfig, 12);
                var info = converter.buildTxInfo();
                var context = new DijkstraContext(body, index, info, top ? contexts : List.of());
                var redeemers = tx.getWitnessSet() == null ? null : tx.getWitnessSet().getRedeemers();
                if (redeemers != null && !redeemers.isEmpty()) {
                    for (var redeemer : redeemers) {
                        try {
                            context.add(redeemer, converter, this::resolveScriptHash);
                        } catch (RuntimeException error) {
                            return Result.error(label + " " + redeemer.getTag() + "[" + redeemer.getIndex()
                                    + "]: " + error.getMessage());
                        }
                    }
                    var result = evaluateBody(tx, converter, info, params, 12, context);
                    if (!children.isEmpty() && executionTraceEnabled) {
                        lastTraces.forEach((key, value) -> traces.put(label + " " + key, value));
                        lastTraces = Map.copyOf(traces);
                    }
                    if (!result.isSuccessful()) return Result.error(label + ": " + result.getResponse());
                    for (var estimate : result.getValue()) estimates.add(new BodyEstimate(id, index, estimate));
                }
                if (!top) contexts.add(context);
            } catch (Exception e) {
                return Result.error(label + ": " + e.getMessage());
            }
        }
        return Result.<List<BodyEstimate>>success("OK").withValue(List.copyOf(estimates));
    }

    private Result<List<EvaluationResult>> evaluateBody(Transaction tx, CclTxConverter converter, TxInfo txInfo,
                                                         ProtocolParams params, int pvMajor, DijkstraContext context) {
        try {
            var redeemers = tx.getWitnessSet().getRedeemers();
            // 5. Budget: every script may use up to the transaction maximum. This evaluator estimates ExUnits, so
            //    the transaction's declared redeemer ExUnits (which the ledger enforces) are placeholders here.
            ExBudget maxBudget = new ExBudget(
                    Long.parseLong(params.getMaxTxExSteps()),
                    Long.parseLong(params.getMaxTxExMem()));

            // 6. Resolve the VM provider (lazy, cached) and configure cost models for all language
            //    versions. The SAME provider instance must be used for setCostModelParams AND
            //    evaluation: cost-model params are stored per provider instance, so configuring one
            //    instance and evaluating on another would silently fall back to the built-in defaults.
            int pvMinor = params.getProtocolMinorVer() != null ? params.getProtocolMinorVer() : 0;
            var version = new ProtocolVersion(pvMajor, pvMinor);
            var vmProvider = getProvider(version);
            var configured = EnumSet.noneOf(PlutusLanguage.class);
            if (context == null) {
                for (var lang : List.of(Language.PLUTUS_V1, Language.PLUTUS_V2, Language.PLUTUS_V3)) {
                    CostModelUtil.getCostModelFromProtocolParams(params, lang)
                            .ifPresent(cm -> vmProvider.setCostModelParams(
                                    cm.getCosts(), toPlutusLanguage(lang), pvMajor, pvMinor));
                }
            }

            // 6. Evaluate each redeemer
            List<EvaluationResult> results = new ArrayList<>();
            var collectedTraces = executionTraceEnabled
                    ? new LinkedHashMap<String, List<ExecutionTraceEntry>>() : null;

            for (Redeemer redeemer : redeemers) {
                try {
                    // a. Resolve script (with language version detection)
                    var entry = context == null ? null : context.entry(redeemer);
                    ScriptPurpose purpose = entry == null ? converter.redeemerToScriptPurpose(redeemer) : entry.purpose();
                    String scriptHash = entry == null ? resolveScriptHash(purpose, txInfo) : entry.hash();
                    ResolvedScript resolved = resolveScript(tx, scriptHash, txInfo, pvMajor, pvMinor);
                    if (context != null) {
                        if (resolved.language() != PlutusLanguage.PLUTUS_V4) context.checkLegacy();
                        if (configured.add(resolved.language())) {
                            configureDijkstra(vmProvider, params, resolved.language(), pvMinor);
                        }
                    }

                    PlutusData redeemerData = converter.redeemerData(redeemer);
                    List<PlutusData> args;
                    if (resolved.language() == PlutusLanguage.PLUTUS_V4) {
                        args = List.of(context.argument(entry));
                    } else if (resolved.language() == PlutusLanguage.PLUTUS_V3) {
                        // V3: single ScriptContext argument
                        ScriptInfo scriptInfo = buildScriptInfo(purpose, txInfo);
                        ScriptContext scriptContext = new ScriptContext(txInfo, redeemerData, scriptInfo);
                        args = List.of(scriptContext.toPlutusData());
                    } else {
                        // V1/V2: [datum, redeemer, scriptContext] or [redeemer, scriptContext]; a transaction the
                        // ledger cannot translate for the language fails with its BadTranslationException
                        PlutusData scriptContextData =
                                V1V2ScriptContextBuilder.build(resolved.language(), txInfo, purpose, pvMajor);
                        if (purpose instanceof ScriptPurpose.Spending(var txOutRef)) {
                            // Spending: datum is the first argument. The ledger rejects a V1/V2 spend without
                            // one (UnspendableUTxONoDatumHash / MissingRequiredDatums) before running scripts.
                            PlutusData datumData = spendingDatum(txOutRef, txInfo)
                                    .orElseThrow(() -> new IllegalStateException("No datum for the "
                                            + resolved.language() + " spend of " + txOutRef
                                            + ": the output has no datum, or its datum hash has no witness datum"));
                            args = List.of(datumData, redeemerData, scriptContextData);
                        } else {
                            args = List.of(redeemerData, scriptContextData);
                        }
                    }

                    // c. Build per-evaluation options
                    SourceMap activeSourceMap = scriptSourceMaps.get(scriptHash);
                    var evalOptions = new EvalOptions(
                            activeSourceMap, executionTraceEnabled, builtinTraceEnabled);

                    // Keep legacy source-map term identities. PV12 always runs the hash-checked script.
                    Program evalProgram = context == null && scriptPrograms.containsKey(scriptHash)
                            ? scriptPrograms.get(scriptHash) : resolved.program();

                    // e. Evaluate on the SAME provider configured above (not a fresh lookup), passing
                    //    the resolved script's language explicitly.
                    EvalResult evalResult = vmProvider.evaluateWithArgs(
                            evalProgram, new LedgerEvaluationTarget(resolved.language(), version), args, maxBudget, evalOptions);
                    var executionTrace = evalResult.executionTrace();
                    var builtinTrace = evalResult.builtinTrace();

                    // f. Capture trace (prints to stdout + stores in collectedTraces)
                    String key = redeemer.getTag() + "[" + redeemer.getIndex() + "]";
                    captureTrace(key, executionTrace, collectedTraces);

                    // g. Handle result
                    switch (evalResult) {
                        case EvalResult.Success success -> {
                            ExBudget consumed = success.consumed();
                            if (resolved.language().requiresUnitResult()
                                    && !(success.resultTerm() instanceof Term.Const(Constant.UnitConst _))) {
                                // plutus-ledger-api (Common/Eval.hs): V3 and V4 require ()
                                lastTraces = collectedTraces != null
                                        ? Collections.unmodifiableMap(collectedTraces) : Map.of();
                                return Result.error("Script evaluation failed for " + redeemer.getTag() + "["
                                        + redeemer.getIndex() + "]: InvalidReturnValue: a PlutusV"
                                        + (resolved.language() == PlutusLanguage.PLUTUS_V4 ? 4 : 3) + " script must "
                                        + "return (), got " + success.resultTerm());
                            }
                            results.add(EvaluationResult.builder()
                                    .redeemerTag(redeemer.getTag())
                                    .index(redeemer.getIndex().intValue())
                                    .exUnits(ExUnits.builder()
                                            .mem(BigInteger.valueOf(consumed.memoryUnits()))
                                            .steps(BigInteger.valueOf(consumed.cpuSteps()))
                                            .build())
                                    .build());
                        }
                        case EvalResult.Failure failure -> {
                            lastTraces = collectedTraces != null
                                    ? Collections.unmodifiableMap(collectedTraces) : Map.of();
                            return Result.error(formatEvalError(
                                    redeemer, "Script evaluation failed for", failure,
                                    failure.error(), activeSourceMap));
                        }
                        case EvalResult.BudgetExhausted exhausted -> {
                            lastTraces = collectedTraces != null
                                    ? Collections.unmodifiableMap(collectedTraces) : Map.of();
                            return Result.error(formatEvalError(
                                    redeemer, "Budget exhausted for", exhausted,
                                    exhausted.consumed().toString(), activeSourceMap));
                        }
                    }
                } catch (Exception e) {
                    return Result.error("Error evaluating " + redeemer.getTag()
                            + "[" + redeemer.getIndex() + "]: " + e.getMessage());
                }
            }

            if (collectedTraces != null) {
                lastTraces = Collections.unmodifiableMap(collectedTraces);
            }
            return Result.<List<EvaluationResult>>success("OK").withValue(results);

        } catch (Exception e) {
            return Result.error("Transaction evaluation failed: " + e.getMessage());
        }
    }

    private static void configureDijkstra(JulcVmProvider provider, ProtocolParams params,
                                          PlutusLanguage language, int minor) {
        String key = switch (language) {
            case PLUTUS_V1 -> "PlutusV1";
            case PLUTUS_V2 -> "PlutusV2";
            case PLUTUS_V3 -> "PlutusV3";
            case PLUTUS_V4 -> "PlutusV4";
        };
        var costs = params.getCostModelsRaw() == null ? null : params.getCostModelsRaw().get(key);
        if (costs == null || costs.isEmpty()) {
            throw new IllegalArgumentException("Missing ordered cost model for " + key);
        }
        provider.setCostModelParams(costs.stream().mapToLong(Long::longValue).toArray(), language, 12, minor);
    }

    private JulcVmProvider getProvider(ProtocolVersion version) {
        // A configured V3 model for PV12 must never reach a subsequent PV11 evaluation.
        if (!version.equals(providerVersion)) {
            provider = ServiceLoader.load(JulcVmProvider.class).stream()
                    .map(ServiceLoader.Provider::get)
                    .max(Comparator.comparingInt(JulcVmProvider::priority))
                    .orElseThrow(() -> new IllegalStateException("No JulcVmProvider found."));
            providerVersion = version;
        }
        return provider;
    }

    /**
     * The ledger's {@code getSpendingDatum}: the spent output's inline datum, else the witness datum of its datum
     * hash, else none.
     */
    static Optional<PlutusData> spendingDatum(TxOutRef txOutRef, TxInfo txInfo) {
        for (TxInInfo input : txInfo.inputs()) {
            if (input.outRef().equals(txOutRef)) {
                return switch (input.resolved().datum()) {
                    case OutputDatum.OutputDatumInline(var datum) -> Optional.of(datum);
                    case OutputDatum.OutputDatumHash(var hash) -> Optional.ofNullable(txInfo.datums().get(hash));
                    case OutputDatum.NoOutputDatum _ -> Optional.empty();
                };
            }
        }
        return Optional.empty();
    }

    /** Resolved script: program + language version. */
    private record ResolvedScript(Program program, PlutusLanguage language) {}

    private String resolveScriptHash(ScriptPurpose purpose, TxInfo info) {
        return switch (purpose) {
            case ScriptPurpose.Spending(var ref) -> {
                for (var input : info.inputs()) {
                    if (input.outRef().equals(ref)) {
                        yield extractScriptHashFromCredential(input.resolved().address().credential());
                    }
                }
                throw new IllegalStateException("UTxO not found for spending: " + ref);
            }
            case ScriptPurpose.Minting(var policyId) ->
                    HexFormat.of().formatHex(policyId.hash());
            case ScriptPurpose.Rewarding(var credential) ->
                    extractScriptHashFromCredential(credential);
            case ScriptPurpose.Certifying(var index, var cert) ->
                    extractScriptHashFromCert(cert);
            case ScriptPurpose.Voting(var voter) ->
                    extractScriptHashFromVoter(voter);
            case ScriptPurpose.Proposing(var index, var procedure) ->
                    // The guardrails script of a ParameterChange or TreasuryWithdrawals (Conway/UTxO.hs)
                    switch (procedure.governanceAction()) {
                        case GovernanceAction.ParameterChange(var _, var _, var script) when script.isPresent() ->
                                HexFormat.of().formatHex(script.get().hash());
                        case GovernanceAction.TreasuryWithdrawals(var _, var script) when script.isPresent() ->
                                HexFormat.of().formatHex(script.get().hash());
                        default -> throw new IllegalStateException(
                                "Proposal " + index + " has no guardrails script: " + procedure.governanceAction());
                    };
        };
    }

    private String extractScriptHashFromCredential(Credential credential) {
        if (credential instanceof Credential.ScriptCredential sc) {
            return HexFormat.of().formatHex(sc.hash().hash());
        }
        throw new IllegalStateException("Credential is not a script credential: " + credential);
    }

    private String extractScriptHashFromCert(TxCert cert) {
        return switch (cert) {
            case TxCert.RegStaking(var cred, var _) -> extractScriptHashFromCredential(cred);
            case TxCert.UnRegStaking(var cred, var _) -> extractScriptHashFromCredential(cred);
            case TxCert.DelegStaking(var cred, var _) -> extractScriptHashFromCredential(cred);
            case TxCert.RegDeleg(var cred, var _, var _) -> extractScriptHashFromCredential(cred);
            case TxCert.RegDRep(var cred, var _) -> extractScriptHashFromCredential(cred);
            case TxCert.UpdateDRep(var cred) -> extractScriptHashFromCredential(cred);
            case TxCert.UnRegDRep(var cred, var _) -> extractScriptHashFromCredential(cred);
            case TxCert.AuthHotCommittee(var cold, var _) -> extractScriptHashFromCredential(cold);
            case TxCert.ResignColdCommittee(var cold) -> extractScriptHashFromCredential(cold);
            case TxCert.PoolRegister _, TxCert.PoolRetire _ ->
                    throw new IllegalStateException("Pool certificates don't have script credentials");
        };
    }

    private String extractScriptHashFromVoter(Voter voter) {
        return switch (voter) {
            case Voter.CommitteeVoter(var cred) -> extractScriptHashFromCredential(cred);
            case Voter.DRepVoter(var cred) -> extractScriptHashFromCredential(cred);
            case Voter.StakePoolVoter _ ->
                    throw new IllegalStateException("StakePoolVoter does not have a script credential");
        };
    }

    private ResolvedScript resolveScript(Transaction tx, String hash, TxInfo info, int major, int minor)
            throws Exception {
        var ws = tx.getWitnessSet();
        var witnesses = new ArrayList<PlutusScript>();
        if (ws.getPlutusV4Scripts() != null) witnesses.addAll(ws.getPlutusV4Scripts());
        if (ws.getPlutusV3Scripts() != null) witnesses.addAll(ws.getPlutusV3Scripts());
        if (ws.getPlutusV2Scripts() != null) witnesses.addAll(ws.getPlutusV2Scripts());
        if (ws.getPlutusV1Scripts() != null) witnesses.addAll(ws.getPlutusV1Scripts());
        for (var script : witnesses) {
            if (hash.equals(HexFormat.of().formatHex(script.getScriptHash()))) {
                return decodeScript(script, major, minor);
            }
        }
        if (scriptSupplier != null) {
            var script = scriptSupplier.getScript(hash);
            if (script.isPresent()) {
                if (major == 12 && (!declaresReference(info, hash)
                        || !hash.equals(HexFormat.of().formatHex(script.get().getScriptHash())))) {
                    throw new IllegalArgumentException("Missing or mismatched reference script " + hash);
                }
                return decodeScript(script.get(), major, minor);
            }
        }
        throw new IllegalStateException("Script not found: " + hash
                + ". Provide it in the witness set, or via a ScriptSupplier (reference scripts too).");
    }

    private static boolean declaresReference(TxInfo info, String hash) {
        for (var inputs : List.of(info.inputs(), info.referenceInputs())) {
            for (var input : inputs) {
                if (input.resolved().referenceScript().map(h -> HexFormat.of().formatHex(h.hash()))
                        .filter(hash::equals).isPresent()) return true;
            }
        }
        return false;
    }

    private static ResolvedScript decodeScript(PlutusScript script, int major, int minor) {
        PlutusLanguage language = switch (script) {
            case PlutusV4Script ignored -> PlutusLanguage.PLUTUS_V4;
            case PlutusV3Script ignored -> PlutusLanguage.PLUTUS_V3;
            case PlutusV2Script ignored -> PlutusLanguage.PLUTUS_V2;
            case PlutusV1Script ignored -> PlutusLanguage.PLUTUS_V1;
            default -> throw new IllegalArgumentException("Unsupported script language");
        };
        var target = new LedgerEvaluationTarget(language, new ProtocolVersion(major, minor));
        return new ResolvedScript(JulcScriptAdapter.toProgram(script.getCborHex(), target), language);
    }

    private static ScriptInfo buildScriptInfo(ScriptPurpose purpose, TxInfo txInfo) {
        return switch (purpose) {
            case ScriptPurpose.Spending(var txOutRef) ->
                    new ScriptInfo.SpendingScript(txOutRef, spendingDatum(txOutRef, txInfo));
            case ScriptPurpose.Minting(var policyId) ->
                    new ScriptInfo.MintingScript(policyId);
            case ScriptPurpose.Rewarding(var credential) ->
                    new ScriptInfo.RewardingScript(credential);
            case ScriptPurpose.Certifying(var index, var cert) ->
                    new ScriptInfo.CertifyingScript(index, cert);
            case ScriptPurpose.Voting(var voter) ->
                    new ScriptInfo.VotingScript(voter);
            case ScriptPurpose.Proposing(var index, var procedure) ->
                    new ScriptInfo.ProposingScript(index, procedure);
        };
    }

    // ---- Error formatting with source map support ----

    private String formatEvalError(Redeemer redeemer, String prefix, EvalResult result,
                                    String fallbackDetail, SourceMap sourceMap) {
        var redeemerKey = redeemer.getTag() + "[" + redeemer.getIndex() + "]";
        var report = FailureReportBuilder.build(result, sourceMap);
        if (report != null) {
            return prefix + " " + redeemerKey + ":\n"
                    + FailureReportFormatter.format(report);
        }
        return prefix + " " + redeemerKey + ": " + fallbackDetail;
    }

    private void captureTrace(String redeemerKey, List<ExecutionTraceEntry> executionTrace,
                               Map<String, List<ExecutionTraceEntry>> collectedTraces) {
        if (!executionTraceEnabled || executionTrace.isEmpty()) return;
        collectedTraces.put(redeemerKey, List.copyOf(executionTrace));
        System.out.println(ExecutionTraceEntry.format(executionTrace));
        System.out.println(ExecutionTraceEntry.formatSummary(executionTrace));
    }

    private static PlutusLanguage toPlutusLanguage(Language cclLanguage) {
        return switch (cclLanguage) {
            case PLUTUS_V1 -> PlutusLanguage.PLUTUS_V1;
            case PLUTUS_V2 -> PlutusLanguage.PLUTUS_V2;
            case PLUTUS_V3 -> PlutusLanguage.PLUTUS_V3;
            case PLUTUS_V4 -> PlutusLanguage.PLUTUS_V4;
        };
    }
}

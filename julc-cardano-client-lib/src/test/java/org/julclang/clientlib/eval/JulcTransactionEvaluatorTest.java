package org.julclang.clientlib.eval;

import com.bloxbean.cardano.client.api.ProtocolParamsSupplier;
import com.bloxbean.cardano.client.api.common.OrderEnum;
import com.bloxbean.cardano.client.api.ScriptSupplier;
import com.bloxbean.cardano.client.api.UtxoSupplier;
import com.bloxbean.cardano.client.api.model.Amount;
import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.bloxbean.cardano.client.api.model.Utxo;
import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.client.plutus.spec.*;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.raw.RawTx;
import com.bloxbean.cardano.client.transaction.spec.*;
import com.bloxbean.cardano.client.transaction.spec.script.ScriptPubkey;
import org.julclang.clientlib.JulcScriptAdapter;
import org.julclang.core.Constant;
import org.julclang.core.DefaultFun;
import org.julclang.core.Program;
import org.julclang.core.Term;
import org.julclang.vm.EvalResult;
import org.julclang.vm.JulcVm;
import org.julclang.core.PlutusData.ListData;
import org.julclang.vm.PlutusLanguage;
import org.julclang.vm.java.cost.CostModelParser;
import co.nstant.in.cbor.CborBuilder;
import co.nstant.in.cbor.CborDecoder;
import co.nstant.in.cbor.CborEncoder;
import co.nstant.in.cbor.model.ByteString;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for JulcTransactionEvaluator.
 */
class JulcTransactionEvaluatorTest {

    static PlutusV3Script alwaysTrueScript;
    static PlutusV3Script alwaysFalseScript;
    static PlutusV3Script comparisonFailScript;
    static String alwaysTrueHash;
    static String alwaysFalseHash;
    static String comparisonFailHash;

    // V2 scripts (3-arg calling convention: datum, redeemer, scriptContext)
    static PlutusV2Script v2AlwaysTrueScript;
    static String v2AlwaysTrueHash;

    // PlutusTx-compiled V2 sum validator from cardano-client-lib examples.
    // Validates that datum + redeemer == expected sum (datum=8, redeemer=36).
    static final String V2_SUM_SCRIPT_CBOR =
            "5907a65907a3010000323322323232323232323232323232323322323232323222232325335323232333573466e1ccc07000d200000201e01d3333573466e1cd55cea80224000466442466002006004646464646464646464646464646666ae68cdc39aab9d500c480008cccccccccccc88888888888848cccccccccccc00403403002c02802402001c01801401000c008cd405c060d5d0a80619a80b80c1aba1500b33501701935742a014666aa036eb94068d5d0a804999aa80dbae501a35742a01066a02e0446ae85401cccd5406c08dd69aba150063232323333573466e1cd55cea801240004664424660020060046464646666ae68cdc39aab9d5002480008cc8848cc00400c008cd40b5d69aba15002302e357426ae8940088c98c80c0cd5ce01881801709aab9e5001137540026ae854008c8c8c8cccd5cd19b8735573aa004900011991091980080180119a816bad35742a004605c6ae84d5d1280111931901819ab9c03103002e135573ca00226ea8004d5d09aba2500223263202c33573805a05805426aae7940044dd50009aba1500533501775c6ae854010ccd5406c07c8004d5d0a801999aa80dbae200135742a00460426ae84d5d1280111931901419ab9c029028026135744a00226ae8940044d5d1280089aba25001135744a00226ae8940044d5d1280089aba25001135744a00226ae8940044d55cf280089baa00135742a00860226ae84d5d1280211931900d19ab9c01b01a018375a00a6eb4014405c4c98c805ccd5ce24810350543500017135573ca00226ea800448c88c008dd6000990009aa80b911999aab9f0012500a233500930043574200460066ae880080508c8c8cccd5cd19b8735573aa004900011991091980080180118061aba150023005357426ae8940088c98c8050cd5ce00a80a00909aab9e5001137540024646464646666ae68cdc39aab9d5004480008cccc888848cccc00401401000c008c8c8c8cccd5cd19b8735573aa0049000119910919800801801180a9aba1500233500f014357426ae8940088c98c8064cd5ce00d00c80b89aab9e5001137540026ae854010ccd54021d728039aba150033232323333573466e1d4005200423212223002004357426aae79400c8cccd5cd19b875002480088c84888c004010dd71aba135573ca00846666ae68cdc3a801a400042444006464c6403666ae7007006c06406005c4d55cea80089baa00135742a00466a016eb8d5d09aba2500223263201533573802c02a02626ae8940044d5d1280089aab9e500113754002266aa002eb9d6889119118011bab00132001355014223233335573e0044a010466a00e66442466002006004600c6aae754008c014d55cf280118021aba200301213574200222440042442446600200800624464646666ae68cdc3a800a40004642446004006600a6ae84d55cf280191999ab9a3370ea0049001109100091931900819ab9c01101000e00d135573aa00226ea80048c8c8cccd5cd19b875001480188c848888c010014c01cd5d09aab9e500323333573466e1d400920042321222230020053009357426aae7940108cccd5cd19b875003480088c848888c004014c01cd5d09aab9e500523333573466e1d40112000232122223003005375c6ae84d55cf280311931900819ab9c01101000e00d00c00b135573aa00226ea80048c8c8cccd5cd19b8735573aa004900011991091980080180118029aba15002375a6ae84d5d1280111931900619ab9c00d00c00a135573ca00226ea80048c8cccd5cd19b8735573aa002900011bae357426aae7940088c98c8028cd5ce00580500409baa001232323232323333573466e1d4005200c21222222200323333573466e1d4009200a21222222200423333573466e1d400d2008233221222222233001009008375c6ae854014dd69aba135744a00a46666ae68cdc3a8022400c4664424444444660040120106eb8d5d0a8039bae357426ae89401c8cccd5cd19b875005480108cc8848888888cc018024020c030d5d0a8049bae357426ae8940248cccd5cd19b875006480088c848888888c01c020c034d5d09aab9e500b23333573466e1d401d2000232122222223005008300e357426aae7940308c98c804ccd5ce00a00980880800780700680600589aab9d5004135573ca00626aae7940084d55cf280089baa0012323232323333573466e1d400520022333222122333001005004003375a6ae854010dd69aba15003375a6ae84d5d1280191999ab9a3370ea0049000119091180100198041aba135573ca00c464c6401866ae700340300280244d55cea80189aba25001135573ca00226ea80048c8c8cccd5cd19b875001480088c8488c00400cdd71aba135573ca00646666ae68cdc3a8012400046424460040066eb8d5d09aab9e500423263200933573801401200e00c26aae7540044dd500089119191999ab9a3370ea00290021091100091999ab9a3370ea00490011190911180180218031aba135573ca00846666ae68cdc3a801a400042444004464c6401466ae7002c02802001c0184d55cea80089baa0012323333573466e1d40052002200923333573466e1d40092000200923263200633573800e00c00800626aae74dd5000a4c240029210350543100320013550032225335333573466e1c0092000005004100113300333702004900119b80002001122002122001112323001001223300330020020011";

    @BeforeAll
    static void setup() throws Exception {
        // Always-true: a script that ignores its argument and returns unit
        // (\ctx -> ())
        var alwaysTrueProgram = Program.plutusV3(
                Term.lam("ctx", Term.const_(Constant.unit())));
        alwaysTrueScript = JulcScriptAdapter.fromProgram(alwaysTrueProgram);
        alwaysTrueHash = JulcScriptAdapter.scriptHash(alwaysTrueProgram);

        // Always-false: a script that always errors
        // (\ctx -> ERROR)
        var alwaysFalseProgram = Program.plutusV3(
                Term.lam("ctx", Term.error()));
        alwaysFalseScript = JulcScriptAdapter.fromProgram(alwaysFalseProgram);
        alwaysFalseHash = JulcScriptAdapter.scriptHash(alwaysFalseProgram);

        // Comparison-fail: a script that does a comparison and fails
        // (\ctx -> ifThenElse(lessThanEqualsInteger(5, 3), (), ERROR))
        // LessThanEqualsInteger returns False, so IfThenElse takes the Error branch
        var compare = Term.apply(Term.apply(Term.builtin(DefaultFun.LessThanEqualsInteger),
                Term.const_(Constant.integer(5))),
                Term.const_(Constant.integer(3)));
        var ifThenElse = Term.apply(Term.apply(Term.apply(Term.force(Term.builtin(DefaultFun.IfThenElse)),
                compare),
                Term.const_(Constant.unit())),
                Term.error());
        var comparisonFailProgram = Program.plutusV3(Term.lam("ctx", ifThenElse));
        comparisonFailScript = JulcScriptAdapter.fromProgram(comparisonFailProgram);
        comparisonFailHash = JulcScriptAdapter.scriptHash(comparisonFailProgram);

        // V2 always-true (3-arg: \datum redeemer ctx -> ())
        var v2AlwaysTrueProgram = Program.plutusV2(
                Term.lam("d", Term.lam("r", Term.lam("ctx", Term.const_(Constant.unit())))));
        var v2Temp = JulcScriptAdapter.fromProgram(v2AlwaysTrueProgram);
        v2AlwaysTrueScript = PlutusV2Script.builder()
                .cborHex(v2Temp.getCborHex())
                .build();
        v2AlwaysTrueHash = HexFormat.of().formatHex(v2AlwaysTrueScript.getScriptHash());
    }

    @Test
    void evaluateTx_noRedeemers_returnsEmptySuccess() throws Exception {
        var evaluator = createEvaluator(null);

        // Build a simple tx with no redeemers
        var tx = Transaction.builder()
                .body(TransactionBody.builder()
                        .inputs(List.of(new TransactionInput("ab".repeat(32), 0)))
                        .outputs(List.of())
                        .fee(BigInteger.valueOf(200_000))
                        .build())
                .build();

        byte[] cbor = tx.serialize();
        var result = evaluator.evaluateTx(cbor, Set.of());

        assertTrue(result.isSuccessful(), "Expected success but got: " + result.getResponse());
        assertNotNull(result.getValue());
        assertTrue(result.getValue().isEmpty());
    }

    @Test
    void evaluateTx_alwaysTrue_returnsNonZeroBudget() throws Exception {
        // Build a spending tx with an always-true script
        String scriptAddr = buildScriptAddress(alwaysTrueHash);
        String txHash = "ab".repeat(32);

        // Create the UTxO being spent
        Utxo inputUtxo = Utxo.builder()
                .txHash(txHash)
                .outputIndex(0)
                .address(scriptAddr)
                .amount(List.of(Amount.lovelace(BigInteger.valueOf(5_000_000))))
                .inlineDatum(null)
                .dataHash(null)
                .build();

        // Build the transaction with a spend redeemer
        var redeemer = Redeemer.builder()
                .tag(RedeemerTag.Spend)
                .index(BigInteger.ZERO)
                .data(new BigIntPlutusData(BigInteger.ZERO))
                .exUnits(ExUnits.builder()
                        .mem(BigInteger.ZERO)
                        .steps(BigInteger.ZERO)
                        .build())
                .build();

        var tx = Transaction.builder()
                .body(TransactionBody.builder()
                        .inputs(List.of(new TransactionInput(txHash, 0)))
                        .outputs(List.of())
                        .fee(BigInteger.valueOf(200_000))
                        .build())
                .witnessSet(TransactionWitnessSet.builder()
                        .redeemers(List.of(redeemer))
                        .plutusV3Scripts(List.of(alwaysTrueScript))
                        .build())
                .build();

        var evaluator = createEvaluator(null);
        byte[] cbor = tx.serialize();
        var result = evaluator.evaluateTx(cbor, Set.of(inputUtxo));

        assertTrue(result.isSuccessful(), "Expected success but got: " + result.getResponse());
        assertNotNull(result.getValue());
        assertEquals(1, result.getValue().size());

        var evalResult = result.getValue().getFirst();
        assertEquals(RedeemerTag.Spend, evalResult.getRedeemerTag());
        assertEquals(0, evalResult.getIndex());
        assertNotNull(evalResult.getExUnits());
        assertTrue(evalResult.getExUnits().getMem().longValue() > 0
                || evalResult.getExUnits().getSteps().longValue() > 0,
                "Expected non-zero ExUnits");
    }

    @Test
    void evaluateTx_usesSuppliedCostModel_notBuiltInDefault() throws Exception {
        // Regression for the provider-instance bug: the cost model was applied to one provider
        // instance (getOrCreateVm/JulcVm.create) but evaluation ran on another (getProvider), so the
        // chain cost model from ProtocolParams was silently ignored and the VM's built-in default was
        // used. We supply two PlutusV3 cost models that differ (one with every cost doubled) via
        // ProtocolParams.costModelsRaw and assert the evaluated CPU budget changes. Pre-fix, both runs
        // would have produced the same (built-in default) budget and this test would FAIL.
        String scriptAddr = buildScriptAddress(alwaysTrueHash);
        String txHash = "ab".repeat(32);

        Utxo inputUtxo = Utxo.builder()
                .txHash(txHash)
                .outputIndex(0)
                .address(scriptAddr)
                .amount(List.of(Amount.lovelace(BigInteger.valueOf(5_000_000))))
                .build();

        var redeemer = Redeemer.builder()
                .tag(RedeemerTag.Spend)
                .index(BigInteger.ZERO)
                .data(new BigIntPlutusData(BigInteger.ZERO))
                .exUnits(ExUnits.builder().mem(BigInteger.ZERO).steps(BigInteger.ZERO).build())
                .build();

        var tx = Transaction.builder()
                .body(TransactionBody.builder()
                        .inputs(List.of(new TransactionInput(txHash, 0)))
                        .outputs(List.of())
                        .fee(BigInteger.valueOf(200_000))
                        .build())
                .witnessSet(TransactionWitnessSet.builder()
                        .redeemers(List.of(redeemer))
                        .plutusV3Scripts(List.of(alwaysTrueScript))
                        .build())
                .build();
        byte[] cbor = tx.serialize();

        // A valid PV10 PlutusV3 cost model (297 entries; pvMajor defaults to 10 in the evaluator),
        // and a copy with every cost doubled.
        long[] baseCosts = CostModelParser.defaultToFlatArray(10);
        long[] scaledCosts = new long[baseCosts.length];
        for (int i = 0; i < baseCosts.length; i++) {
            scaledCosts[i] = baseCosts[i] * 2;
        }

        long baseCpu = evaluateV3SpendCpu(cbor, inputUtxo, baseCosts);
        long scaledCpu = evaluateV3SpendCpu(cbor, inputUtxo, scaledCosts);

        assertTrue(baseCpu > 0, "expected a non-zero CPU budget");
        assertNotEquals(baseCpu, scaledCpu,
                "supplied cost model must drive the budget; equal values mean the evaluator is "
                        + "ignoring setCostModelParams and using the built-in default (the bug)");
        assertTrue(scaledCpu > baseCpu, "doubling all costs should increase the CPU budget");
    }

    /** Evaluate the single spend redeemer with a supplied PlutusV3 cost model; return CPU steps. */
    private long evaluateV3SpendCpu(byte[] cbor, Utxo inputUtxo, long[] v3Costs) throws Exception {
        UtxoSupplier utxoSupplier = new UtxoSupplier() {
            @Override
            public List<Utxo> getPage(String address, Integer nrOfItems, Integer page,
                    com.bloxbean.cardano.client.api.common.OrderEnum order) {
                return List.of();
            }
            @Override
            public Optional<Utxo> getTxOutput(String txHash, int outputIndex) {
                return Optional.empty();
            }
        };
        ProtocolParamsSupplier protocolParamsSupplier = () -> {
            var params = new ProtocolParams();
            params.setMaxTxExMem("14000000");
            params.setMaxTxExSteps("10000000000");
            var raw = new LinkedHashMap<String, List<Long>>();
            var list = new ArrayList<Long>(v3Costs.length);
            for (long c : v3Costs) {
                list.add(c);
            }
            raw.put("PlutusV3", list);
            params.setCostModelsRaw(raw);
            return params;
        };
        var evaluator = new JulcTransactionEvaluator(utxoSupplier, protocolParamsSupplier, null);
        var result = evaluator.evaluateTx(cbor, Set.of(inputUtxo));
        assertTrue(result.isSuccessful(), "eval should succeed: " + result.getResponse());
        return result.getValue().getFirst().getExUnits().getSteps().longValue();
    }

    @Test
    void evaluateTx_alwaysFalse_returnsError() throws Exception {
        String scriptAddr = buildScriptAddress(alwaysFalseHash);
        String txHash = "cd".repeat(32);

        Utxo inputUtxo = Utxo.builder()
                .txHash(txHash)
                .outputIndex(0)
                .address(scriptAddr)
                .amount(List.of(Amount.lovelace(BigInteger.valueOf(5_000_000))))
                .build();

        var redeemer = Redeemer.builder()
                .tag(RedeemerTag.Spend)
                .index(BigInteger.ZERO)
                .data(new BigIntPlutusData(BigInteger.ZERO))
                .exUnits(ExUnits.builder()
                        .mem(BigInteger.ZERO)
                        .steps(BigInteger.ZERO)
                        .build())
                .build();

        var tx = Transaction.builder()
                .body(TransactionBody.builder()
                        .inputs(List.of(new TransactionInput(txHash, 0)))
                        .outputs(List.of())
                        .fee(BigInteger.valueOf(200_000))
                        .build())
                .witnessSet(TransactionWitnessSet.builder()
                        .redeemers(List.of(redeemer))
                        .plutusV3Scripts(List.of(alwaysFalseScript))
                        .build())
                .build();

        var evaluator = createEvaluator(null);
        byte[] cbor = tx.serialize();
        var result = evaluator.evaluateTx(cbor, Set.of(inputUtxo));

        assertFalse(result.isSuccessful());
    }

    @Test
    void evaluateTx_scriptNotFound_returnsError() throws Exception {
        String unknownHash = "ff".repeat(28);
        String scriptAddr = buildScriptAddress(unknownHash);
        String txHash = "ee".repeat(32);

        Utxo inputUtxo = Utxo.builder()
                .txHash(txHash)
                .outputIndex(0)
                .address(scriptAddr)
                .amount(List.of(Amount.lovelace(BigInteger.valueOf(5_000_000))))
                .build();

        var redeemer = Redeemer.builder()
                .tag(RedeemerTag.Spend)
                .index(BigInteger.ZERO)
                .data(new BigIntPlutusData(BigInteger.ZERO))
                .exUnits(ExUnits.builder()
                        .mem(BigInteger.ZERO)
                        .steps(BigInteger.ZERO)
                        .build())
                .build();

        var tx = Transaction.builder()
                .body(TransactionBody.builder()
                        .inputs(List.of(new TransactionInput(txHash, 0)))
                        .outputs(List.of())
                        .fee(BigInteger.valueOf(200_000))
                        .build())
                .witnessSet(TransactionWitnessSet.builder()
                        .redeemers(List.of(redeemer))
                        .build())
                .build();

        var evaluator = createEvaluator(null);
        byte[] cbor = tx.serialize();
        var result = evaluator.evaluateTx(cbor, Set.of(inputUtxo));

        assertFalse(result.isSuccessful());
        assertTrue(result.getResponse().contains("Script not found"));
    }

    @Test
    void evaluateTx_mintRedeemer_alwaysTrue() throws Exception {
        // Build a minting tx with an always-true minting script
        String txHash = "ab".repeat(32);

        // Input UTxO (regular PubKey address, not a script)
        String payerAddr = "addr_test1qz2fxv2umyhttkxyxp8x0dlpdt3k6cwng5pxj3jhsydzer3jcu5d8ps7zex2k2xt3uqxgjqnnj83ws8lhrn648jjxtwq2ytjqp";
        Utxo inputUtxo = Utxo.builder()
                .txHash(txHash)
                .outputIndex(0)
                .address(payerAddr)
                .amount(List.of(Amount.lovelace(BigInteger.valueOf(10_000_000))))
                .build();

        // Mint redeemer at index 0 for the script's policy
        var redeemer = Redeemer.builder()
                .tag(RedeemerTag.Mint)
                .index(BigInteger.ZERO)
                .data(new BigIntPlutusData(BigInteger.ZERO))
                .exUnits(ExUnits.builder()
                        .mem(BigInteger.ZERO)
                        .steps(BigInteger.ZERO)
                        .build())
                .build();

        // Mint 1 token under the always-true script's policy
        var asset = new Asset("746f6b656e", BigInteger.ONE); // "token" in hex
        var multiAsset = new MultiAsset();
        multiAsset.setPolicyId(alwaysTrueHash);
        multiAsset.setAssets(List.of(asset));

        var tx = Transaction.builder()
                .body(TransactionBody.builder()
                        .inputs(List.of(new TransactionInput(txHash, 0)))
                        .outputs(List.of())
                        .fee(BigInteger.valueOf(200_000))
                        .mint(List.of(multiAsset))
                        .build())
                .witnessSet(TransactionWitnessSet.builder()
                        .redeemers(List.of(redeemer))
                        .plutusV3Scripts(List.of(alwaysTrueScript))
                        .build())
                .build();

        var evaluator = createEvaluator(null);
        byte[] cbor = tx.serialize();
        var result = evaluator.evaluateTx(cbor, Set.of(inputUtxo));

        assertTrue(result.isSuccessful(), "Expected success but got: " + result.getResponse());
        assertEquals(1, result.getValue().size());
        assertEquals(RedeemerTag.Mint, result.getValue().getFirst().getRedeemerTag());
    }

    @Test
    void evaluateTx_scriptViaSupplier() throws Exception {
        String scriptAddr = buildScriptAddress(alwaysTrueHash);
        String txHash = "ab".repeat(32);

        Utxo inputUtxo = Utxo.builder()
                .txHash(txHash)
                .outputIndex(0)
                .address(scriptAddr)
                .amount(List.of(Amount.lovelace(BigInteger.valueOf(5_000_000))))
                .build();

        var redeemer = Redeemer.builder()
                .tag(RedeemerTag.Spend)
                .index(BigInteger.ZERO)
                .data(new BigIntPlutusData(BigInteger.ZERO))
                .exUnits(ExUnits.builder()
                        .mem(BigInteger.ZERO)
                        .steps(BigInteger.ZERO)
                        .build())
                .build();

        // Tx with NO scripts in witness set — must come from ScriptSupplier
        var tx = Transaction.builder()
                .body(TransactionBody.builder()
                        .inputs(List.of(new TransactionInput(txHash, 0)))
                        .outputs(List.of())
                        .fee(BigInteger.valueOf(200_000))
                        .build())
                .witnessSet(TransactionWitnessSet.builder()
                        .redeemers(List.of(redeemer))
                        .build())
                .build();

        // Provide the script via ScriptSupplier
        ScriptSupplier scriptSupplier = hash ->
                alwaysTrueHash.equals(hash)
                        ? Optional.of(alwaysTrueScript)
                        : Optional.empty();

        var evaluator = createEvaluator(scriptSupplier);
        byte[] cbor = tx.serialize();
        var result = evaluator.evaluateTx(cbor, Set.of(inputUtxo));

        assertTrue(result.isSuccessful(), "Expected success but got: " + result.getResponse());
        assertEquals(1, result.getValue().size());
    }

    @Test
    void evaluateTx_rejectsTaggedInnerSerialisedScriptFromSupplier() throws Exception {
        String scriptAddr = buildScriptAddress(alwaysTrueHash);
        String txHash = "ac".repeat(32);

        Utxo inputUtxo = Utxo.builder()
                .txHash(txHash)
                .outputIndex(0)
                .address(scriptAddr)
                .amount(List.of(Amount.lovelace(BigInteger.valueOf(5_000_000))))
                .build();

        var redeemer = Redeemer.builder()
                .tag(RedeemerTag.Spend)
                .index(BigInteger.ZERO)
                .data(new BigIntPlutusData(BigInteger.ZERO))
                .exUnits(ExUnits.builder()
                        .mem(BigInteger.ZERO)
                        .steps(BigInteger.ZERO)
                        .build())
                .build();

        var tx = Transaction.builder()
                .body(TransactionBody.builder()
                        .inputs(List.of(new TransactionInput(txHash, 0)))
                        .outputs(List.of())
                        .fee(BigInteger.valueOf(200_000))
                        .build())
                .witnessSet(TransactionWitnessSet.builder()
                        .redeemers(List.of(redeemer))
                        .build())
                .build();

        var taggedScript = PlutusV3Script.builder()
                .cborHex(tagInnerSerialisedScript(alwaysTrueScript.getCborHex()))
                .build();
        ScriptSupplier scriptSupplier = hash -> alwaysTrueHash.equals(hash)
                ? Optional.of(taggedScript)
                : Optional.empty();

        var result = createEvaluator(scriptSupplier).evaluateTx(tx.serialize(), Set.of(inputUtxo));

        assertFalse(result.isSuccessful());
        assertTrue(result.getResponse().contains("untagged definite-length bytestring"),
                "Unexpected evaluator response: " + result.getResponse());
    }

    @Test
    void evaluateTx_utxoResolvedViaSupplier_whenInputUtxosEmpty() throws Exception {
        // Simulates the QuickTxBuilder / ScriptCostEvaluators flow where
        // evaluateTx(cbor) is called with empty inputUtxos — UTxOs must be
        // resolved via UtxoSupplier.getTxOutput() fallback.
        String scriptAddr = buildScriptAddress(alwaysTrueHash);
        String txHash = "ab".repeat(32);

        Utxo supplierUtxo = Utxo.builder()
                .txHash(txHash)
                .outputIndex(0)
                .address(scriptAddr)
                .amount(List.of(Amount.lovelace(BigInteger.valueOf(5_000_000))))
                .build();

        var redeemer = Redeemer.builder()
                .tag(RedeemerTag.Spend)
                .index(BigInteger.ZERO)
                .data(new BigIntPlutusData(BigInteger.ZERO))
                .exUnits(ExUnits.builder()
                        .mem(BigInteger.ZERO)
                        .steps(BigInteger.ZERO)
                        .build())
                .build();

        var tx = Transaction.builder()
                .body(TransactionBody.builder()
                        .inputs(List.of(new TransactionInput(txHash, 0)))
                        .outputs(List.of())
                        .fee(BigInteger.valueOf(200_000))
                        .build())
                .witnessSet(TransactionWitnessSet.builder()
                        .redeemers(List.of(redeemer))
                        .plutusV3Scripts(List.of(alwaysTrueScript))
                        .build())
                .build();

        // UtxoSupplier that returns the UTxO via getTxOutput
        UtxoSupplier utxoSupplier = new UtxoSupplier() {
            @Override
            public List<Utxo> getPage(String address, Integer nrOfItems, Integer page,
                    com.bloxbean.cardano.client.api.common.OrderEnum order) {
                return List.of();
            }

            @Override
            public Optional<Utxo> getTxOutput(String hash, int outputIndex) {
                if (txHash.equals(hash) && outputIndex == 0) {
                    return Optional.of(supplierUtxo);
                }
                return Optional.empty();
            }
        };

        ProtocolParamsSupplier protocolParamsSupplier = () -> {
            var params = new ProtocolParams();
            params.setMaxTxExMem("14000000");
            params.setMaxTxExSteps("10000000000");
            return params;
        };

        var evaluator = new JulcTransactionEvaluator(utxoSupplier, protocolParamsSupplier, null);
        byte[] cbor = tx.serialize();

        // Pass empty inputUtxos — should resolve via UtxoSupplier fallback
        var result = evaluator.evaluateTx(cbor, Set.of());

        assertTrue(result.isSuccessful(), "Expected success but got: " + result.getResponse());
        assertEquals(1, result.getValue().size());
        assertEquals(RedeemerTag.Spend, result.getValue().getFirst().getRedeemerTag());
    }

    // --- Builtin Trace Tests ---

    @Test
    void builtinTrace_defaultEnabled_failureContainsComparisonValues() throws Exception {
        // Default: builtin trace is on — failure messages should include builtin values
        String scriptAddr = buildScriptAddress(comparisonFailHash);
        String txHash = "de".repeat(32);

        Utxo inputUtxo = Utxo.builder()
                .txHash(txHash)
                .outputIndex(0)
                .address(scriptAddr)
                .amount(List.of(Amount.lovelace(BigInteger.valueOf(5_000_000))))
                .build();

        var redeemer = Redeemer.builder()
                .tag(RedeemerTag.Spend)
                .index(BigInteger.ZERO)
                .data(new BigIntPlutusData(BigInteger.ZERO))
                .exUnits(ExUnits.builder()
                        .mem(BigInteger.ZERO)
                        .steps(BigInteger.ZERO)
                        .build())
                .build();

        var tx = Transaction.builder()
                .body(TransactionBody.builder()
                        .inputs(List.of(new TransactionInput(txHash, 0)))
                        .outputs(List.of())
                        .fee(BigInteger.valueOf(200_000))
                        .build())
                .witnessSet(TransactionWitnessSet.builder()
                        .redeemers(List.of(redeemer))
                        .plutusV3Scripts(List.of(comparisonFailScript))
                        .build())
                .build();

        var evaluator = createEvaluator(null);
        // No explicit enableBuiltinTrace() call — it's on by default!
        byte[] cbor = tx.serialize();
        var result = evaluator.evaluateTx(cbor, Set.of(inputUtxo));

        assertFalse(result.isSuccessful());
        // Error message should contain the comparison builtin with actual values
        String errorMsg = result.getResponse();
        assertTrue(errorMsg.contains("LessThanEqualsInteger"),
                "Error should mention the comparison builtin, got: " + errorMsg);
        assertTrue(errorMsg.contains("False"),
                "Error should show the comparison result was False, got: " + errorMsg);
    }

    @Test
    void builtinTrace_explicitlyDisabled_failureOmitsBuiltinValues() throws Exception {
        // Developer explicitly disables builtin trace for production
        String scriptAddr = buildScriptAddress(comparisonFailHash);
        String txHash = "de".repeat(32);

        Utxo inputUtxo = Utxo.builder()
                .txHash(txHash)
                .outputIndex(0)
                .address(scriptAddr)
                .amount(List.of(Amount.lovelace(BigInteger.valueOf(5_000_000))))
                .build();

        var redeemer = Redeemer.builder()
                .tag(RedeemerTag.Spend)
                .index(BigInteger.ZERO)
                .data(new BigIntPlutusData(BigInteger.ZERO))
                .exUnits(ExUnits.builder()
                        .mem(BigInteger.ZERO)
                        .steps(BigInteger.ZERO)
                        .build())
                .build();

        var tx = Transaction.builder()
                .body(TransactionBody.builder()
                        .inputs(List.of(new TransactionInput(txHash, 0)))
                        .outputs(List.of())
                        .fee(BigInteger.valueOf(200_000))
                        .build())
                .witnessSet(TransactionWitnessSet.builder()
                        .redeemers(List.of(redeemer))
                        .plutusV3Scripts(List.of(comparisonFailScript))
                        .build())
                .build();

        var evaluator = createEvaluator(null);
        evaluator.enableBuiltinTrace(false);  // explicitly off for production
        byte[] cbor = tx.serialize();
        var result = evaluator.evaluateTx(cbor, Set.of(inputUtxo));

        assertFalse(result.isSuccessful());
        // Error message should NOT contain builtin details
        String errorMsg = result.getResponse();
        assertFalse(errorMsg.contains("LessThanEqualsInteger"),
                "With builtin trace off, error should not include builtin details, got: " + errorMsg);
    }

    @Test
    void builtinTraceOnly_withoutExecutionTrace() throws Exception {
        // Developer enables only builtin trace (lightweight), not execution trace
        String scriptAddr = buildScriptAddress(comparisonFailHash);
        String txHash = "de".repeat(32);

        Utxo inputUtxo = Utxo.builder()
                .txHash(txHash)
                .outputIndex(0)
                .address(scriptAddr)
                .amount(List.of(Amount.lovelace(BigInteger.valueOf(5_000_000))))
                .build();

        var redeemer = Redeemer.builder()
                .tag(RedeemerTag.Spend)
                .index(BigInteger.ZERO)
                .data(new BigIntPlutusData(BigInteger.ZERO))
                .exUnits(ExUnits.builder()
                        .mem(BigInteger.ZERO)
                        .steps(BigInteger.ZERO)
                        .build())
                .build();

        var tx = Transaction.builder()
                .body(TransactionBody.builder()
                        .inputs(List.of(new TransactionInput(txHash, 0)))
                        .outputs(List.of())
                        .fee(BigInteger.valueOf(200_000))
                        .build())
                .witnessSet(TransactionWitnessSet.builder()
                        .redeemers(List.of(redeemer))
                        .plutusV3Scripts(List.of(comparisonFailScript))
                        .build())
                .build();

        var evaluator = createEvaluator(null);
        evaluator.enableBuiltinTrace(true);   // lightweight diagnostics (default)
        evaluator.enableTracing(false);        // no heavy execution trace
        byte[] cbor = tx.serialize();
        var result = evaluator.evaluateTx(cbor, Set.of(inputUtxo));

        assertFalse(result.isSuccessful());
        // Builtin values should be in the error message
        String errorMsg = result.getResponse();
        assertTrue(errorMsg.contains("LessThanEqualsInteger"),
                "Builtin trace should be present, got: " + errorMsg);
        // Execution trace should be absent (not enabled)
        assertTrue(evaluator.getLastTraces().isEmpty(),
                "Execution traces should be empty when execution trace is not enabled");
    }

    // --- V2 Tests ---

    @Test
    void evaluateTx_v2_alwaysTrue_spending() throws Exception {
        String scriptAddr = buildScriptAddress(v2AlwaysTrueHash);
        String txHash = "aa".repeat(32);

        Utxo inputUtxo = Utxo.builder()
                .txHash(txHash)
                .outputIndex(0)
                .address(scriptAddr)
                .amount(List.of(Amount.lovelace(BigInteger.valueOf(5_000_000))))
                .inlineDatum("08") // CBOR integer 8
                .build();

        var redeemer = Redeemer.builder()
                .tag(RedeemerTag.Spend)
                .index(BigInteger.ZERO)
                .data(new BigIntPlutusData(BigInteger.valueOf(36)))
                .exUnits(ExUnits.builder()
                        .mem(BigInteger.ZERO)
                        .steps(BigInteger.ZERO)
                        .build())
                .build();

        var tx = Transaction.builder()
                .body(TransactionBody.builder()
                        .inputs(List.of(new TransactionInput(txHash, 0)))
                        .outputs(List.of())
                        .fee(BigInteger.valueOf(200_000))
                        .build())
                .witnessSet(TransactionWitnessSet.builder()
                        .redeemers(List.of(redeemer))
                        .plutusV2Scripts(List.of(v2AlwaysTrueScript))
                        .build())
                .build();

        var evaluator = createEvaluator(null);
        byte[] cbor = tx.serialize();
        var result = evaluator.evaluateTx(cbor, Set.of(inputUtxo));

        assertTrue(result.isSuccessful(), "V2 always-true should succeed: " + result.getResponse());
        assertEquals(1, result.getValue().size());
        assertEquals(RedeemerTag.Spend, result.getValue().getFirst().getRedeemerTag());
    }

    @Test
    void evaluateV2_sumScript_directVmEvaluation() {
        // Decode the PlutusTx-compiled V2 sum validator
        Program program = JulcScriptAdapter.toProgram(V2_SUM_SCRIPT_CBOR);

        // Build V2 arguments: datum=IntData(8), redeemer=IntData(36)
        var datum = new org.julclang.core.PlutusData.IntData(BigInteger.valueOf(8));
        var redeemer = new org.julclang.core.PlutusData.IntData(BigInteger.valueOf(36));

        // Build a minimal V2 ScriptContext
        var scriptContext = buildMinimalV2SpendingContext();

        // Evaluate with V2
        JulcVm vm = JulcVm.create(PlutusLanguage.PLUTUS_V2);
        EvalResult result = vm.evaluateWithArgs(program, List.of(datum, redeemer, scriptContext));

        if (result instanceof EvalResult.Failure failure) {
            fail("V2 sum validator failed: " + failure.error() + "\nTraces: " + failure.traces());
        }
        assertTrue(result.isSuccess(), "V2 sum validator should succeed");
    }

    @Test
    void evaluateTx_v2_sumScript_spending() throws Exception {
        // Get the V2 sum script hash
        PlutusV2Script v2SumScript = PlutusV2Script.builder()
                .cborHex(V2_SUM_SCRIPT_CBOR)
                .build();
        String v2SumHash = HexFormat.of().formatHex(v2SumScript.getScriptHash());
        String scriptAddr = buildScriptAddress(v2SumHash);
        String txHash = "aa".repeat(32);

        // UTxO with inline datum IntData(8)
        Utxo inputUtxo = Utxo.builder()
                .txHash(txHash)
                .outputIndex(0)
                .address(scriptAddr)
                .amount(List.of(Amount.lovelace(BigInteger.valueOf(5_000_000))))
                .inlineDatum("08") // CBOR integer 8
                .build();

        var redeemer = Redeemer.builder()
                .tag(RedeemerTag.Spend)
                .index(BigInteger.ZERO)
                .data(new BigIntPlutusData(BigInteger.valueOf(36)))
                .exUnits(ExUnits.builder()
                        .mem(BigInteger.ZERO)
                        .steps(BigInteger.ZERO)
                        .build())
                .build();

        var tx = Transaction.builder()
                .body(TransactionBody.builder()
                        .inputs(List.of(new TransactionInput(txHash, 0)))
                        .outputs(List.of())
                        .fee(BigInteger.valueOf(200_000))
                        .build())
                .witnessSet(TransactionWitnessSet.builder()
                        .redeemers(List.of(redeemer))
                        .plutusV2Scripts(List.of(v2SumScript))
                        .build())
                .build();

        var evaluator = createEvaluator(null);
        byte[] cbor = tx.serialize();
        var result = evaluator.evaluateTx(cbor, Set.of(inputUtxo));

        assertTrue(result.isSuccessful(), "V2 sum script should succeed: " + result.getResponse());
        assertEquals(1, result.getValue().size());
        assertEquals(RedeemerTag.Spend, result.getValue().getFirst().getRedeemerTag());
    }

    /**
     * Budget conformance: evaluate V2 sum script via direct VM call and verify
     * the Java VM budget matches Scalus VM budget exactly for the same ScriptContext.
     * This ensures that after ScriptContext fixes, transaction evaluation produces
     * budgets that the node will accept.
     */
    @Test
    void evaluateV2_sumScript_budgetMatchesScalus() {
        var scalusProvider = findScalusProvider();
        org.junit.jupiter.api.Assumptions.assumeTrue(scalusProvider != null, "Scalus provider not available");

        var javaProvider = new org.julclang.vm.java.JavaVmProvider();
        Program program = JulcScriptAdapter.toProgram(V2_SUM_SCRIPT_CBOR);

        var datum = new org.julclang.core.PlutusData.IntData(BigInteger.valueOf(8));
        var redeemer = new org.julclang.core.PlutusData.IntData(BigInteger.valueOf(36));
        var scriptContext = buildMinimalV2SpendingContext();

        var args = List.<org.julclang.core.PlutusData>of(datum, redeemer, scriptContext);

        EvalResult javaResult = javaProvider.evaluateWithArgs(program, PlutusLanguage.PLUTUS_V2, args, null);
        assertTrue(javaResult.isSuccess(), "Java VM should succeed");

        EvalResult scalusResult = scalusProvider.evaluateWithArgs(program, PlutusLanguage.PLUTUS_V2, args, null);
        assertTrue(scalusResult.isSuccess(), "Scalus VM should succeed");

        assertEquals(scalusResult.budgetConsumed().cpuSteps(), javaResult.budgetConsumed().cpuSteps(),
                "V2 sum script CPU budget must match Scalus exactly");
        assertEquals(scalusResult.budgetConsumed().memoryUnits(), javaResult.budgetConsumed().memoryUnits(),
                "V2 sum script memory budget must match Scalus exactly");
    }

    /**
     * Verify upper bound closure is protocol-version-dependent.
     * - PV 8 (V1/V2), only TTL → inclusive (true)
     * - PV 8 (V1/V2), both bounds → exclusive (false)
     * - PV 10 (V3), only TTL → exclusive (false)
     */
    @Test
    void convertValidRange_pvDependent_ttlOnlyClosure() throws Exception {
        var utxos = dummyInputUtxos();

        // PV 8 (V2), only TTL → upper bound should be inclusive
        var converter8 = TestConverters.of(buildMinimalTx(0, 1000), utxos, 8);
        var txInfo8 = converter8.buildTxInfo();
        var interval8 = txInfo8.validRange();
        assertTrue(interval8.to().isInclusive(),
                "PV 8 with only TTL → upper bound should be inclusive (true)");

        // PV 8 (V2), both bounds → upper bound should be exclusive
        var converter8both = TestConverters.of(buildMinimalTx(500, 1000), utxos, 8);
        var txInfo8both = converter8both.buildTxInfo();
        var interval8both = txInfo8both.validRange();
        assertFalse(interval8both.to().isInclusive(),
                "PV 8 with both bounds → upper bound should be exclusive (false)");

        // PV 10 (V3), only TTL → upper bound should be exclusive
        var converter10 = TestConverters.of(buildMinimalTx(0, 1000), utxos, 10);
        var txInfo10 = converter10.buildTxInfo();
        var interval10 = txInfo10.validRange();
        assertFalse(interval10.to().isInclusive(),
                "PV 10 with only TTL → upper bound should be exclusive (false)");
    }

    @Test
    void convertValidRange_bothBounds_alwaysExclusive() throws Exception {
        // Both bounds set → always exclusive regardless of PV
        var utxos = dummyInputUtxos();
        for (int pv : new int[]{7, 8, 9, 10}) {
            var converter = TestConverters.of(buildMinimalTx(500, 1000), utxos, pv);
            var txInfo = converter.buildTxInfo();
            assertFalse(txInfo.validRange().to().isInclusive(),
                    "PV " + pv + " with both bounds → upper bound must be exclusive");
        }
    }

    @Test
    void convertValidRange_noTtl_upperIsPosInf() throws Exception {
        var converter = TestConverters.of(buildMinimalTx(0, 0), dummyInputUtxos(), 8);
        var txInfo = converter.buildTxInfo();
        assertInstanceOf(org.julclang.ledger.IntervalBoundType.PosInf.class,
                txInfo.validRange().to().boundType(),
                "No TTL → upper bound should be PosInf");
    }

    @Test
    void convertValidRange_finiteUpperBound_evaluationSucceeds() throws Exception {
        String scriptAddr = buildScriptAddress(alwaysTrueHash);
        String txHash = "ab".repeat(32);

        Utxo inputUtxo = Utxo.builder()
                .txHash(txHash)
                .outputIndex(0)
                .address(scriptAddr)
                .amount(List.of(Amount.lovelace(BigInteger.valueOf(5_000_000))))
                .build();

        var redeemer = Redeemer.builder()
                .tag(RedeemerTag.Spend)
                .index(BigInteger.ZERO)
                .data(new BigIntPlutusData(BigInteger.ZERO))
                .exUnits(ExUnits.builder()
                        .mem(BigInteger.ZERO)
                        .steps(BigInteger.ZERO)
                        .build())
                .build();

        // Build tx with TTL=1000 and validityStartInterval=500
        var tx = Transaction.builder()
                .body(TransactionBody.builder()
                        .inputs(List.of(new TransactionInput(txHash, 0)))
                        .outputs(List.of())
                        .fee(BigInteger.valueOf(200_000))
                        .ttl(1000)
                        .validityStartInterval(500)
                        .build())
                .witnessSet(TransactionWitnessSet.builder()
                        .redeemers(List.of(redeemer))
                        .plutusV3Scripts(List.of(alwaysTrueScript))
                        .build())
                .build();

        var evaluator = createEvaluator(null);
        byte[] cbor = tx.serialize();
        var result = evaluator.evaluateTx(cbor, Set.of(inputUtxo));

        assertTrue(result.isSuccessful(), "Should succeed with TTL: " + result.getResponse());
    }

    // --- Translation errors: the ledger's BadTranslation fails the evaluation before any script runs ---

    private static final String BYRON_ADDR = "Ae2tdPwUPEZFRbyhz3cpfC2CumGzNkFBN2L42rcUc2yjQpEkxDbkPodpMAi";

    @Test
    void evaluateTx_v1_inlineDatumInput_failsInlineDatumsNotSupported() throws Exception {
        var v1 = PlutusV1Script.builder().cborHex(JulcScriptAdapter.fromProgram(Program.plutusV1(
                Term.lam("d", Term.lam("r", Term.lam("ctx", Term.const_(Constant.unit())))))).getCborHex()).build();
        String txHash = "aa".repeat(32);
        Utxo input = scriptUtxo(txHash, HexFormat.of().formatHex(v1.getScriptHash()));

        var tx = spendTx(txHash, TransactionBody.builder(), TransactionWitnessSet.builder()
                .plutusV1Scripts(List.of(v1)));
        var result = createEvaluator(null).evaluateTx(tx.serialize(), Set.of(input));

        assertFalse(result.isSuccessful());
        assertTrue(result.getResponse().contains(
                "BadTranslation InlineDatumsNotSupported: Input: " + txHash + "#0"), result.getResponse());
    }

    @Test
    void evaluateTx_v2_treasuryDonation_failsTreasuryDonationFieldNotSupported() throws Exception {
        String txHash = "aa".repeat(32);
        Utxo input = scriptUtxo(txHash, v2AlwaysTrueHash);

        var tx = spendTx(txHash, TransactionBody.builder().donation(BigInteger.valueOf(5)),
                TransactionWitnessSet.builder().plutusV2Scripts(List.of(v2AlwaysTrueScript)));
        var result = createEvaluator(null).evaluateTx(tx.serialize(), Set.of(input));

        assertFalse(result.isSuccessful());
        assertTrue(result.getResponse().contains("BadTranslation TreasuryDonationFieldNotSupported: 5"),
                result.getResponse());
    }

    @Test
    void evaluateTx_byronInputOrOutput_failsByronTxOutInContext() throws Exception {
        // Every Plutus language from Babbage: transTxOutV2 / transTxOutV1 (Babbage/TxInfo.hs:124-125, :152-153)
        String txHash = "ab".repeat(32);
        Utxo byronInput = Utxo.builder().txHash(txHash).outputIndex(1).address(BYRON_ADDR)
                .amount(List.of(Amount.lovelace(BigInteger.valueOf(10_000_000)))).build();
        var input = mintTx(List.of(new TransactionInput(txHash, 0), new TransactionInput(txHash, 1)), List.of());
        var inputResult = createEvaluator(null).evaluateTx(input.serialize(), Set.of(dummyUtxo(txHash), byronInput));
        assertFalse(inputResult.isSuccessful());
        assertTrue(inputResult.getResponse().contains(
                "BadTranslation ByronTxOutInContext: Input: " + txHash + "#1"), inputResult.getResponse());

        var output = mintTx(List.of(new TransactionInput(txHash, 0)), List.of(
                new TransactionOutput(DUMMY_ADDR, new Value(BigInteger.valueOf(2_000_000), List.of())),
                new TransactionOutput(BYRON_ADDR, new Value(BigInteger.valueOf(2_000_000), List.of()))));
        var outputResult = createEvaluator(null).evaluateTx(output.serialize(), Set.of(dummyUtxo(txHash)));
        assertFalse(outputResult.isSuccessful());
        assertTrue(outputResult.getResponse().contains("BadTranslation ByronTxOutInContext: Output: 1"),
                outputResult.getResponse());
    }

    @Test
    void byronInputsAndOutputs_beforeBabbage_areLeftOut() {
        // Alonzo's PlutusV1 context filters Byron inputs and outputs out (Alonzo/Plutus/TxInfo.hs:145-149)
        String txHash = "ab".repeat(32);
        Utxo byronInput = Utxo.builder().txHash(txHash).outputIndex(1).address(BYRON_ADDR)
                .amount(List.of(Amount.lovelace(BigInteger.valueOf(10_000_000)))).build();
        var tx = mintTx(List.of(new TransactionInput(txHash, 0), new TransactionInput(txHash, 1)), List.of(
                new TransactionOutput(BYRON_ADDR, new Value(BigInteger.valueOf(2_000_000), List.of())),
                new TransactionOutput(DUMMY_ADDR, new Value(BigInteger.valueOf(2_000_000), List.of()))));

        var txInfo = TestConverters.of(tx, Set.of(dummyUtxo(txHash), byronInput), 6).buildTxInfo();

        assertEquals(1, txInfo.inputs().size());
        assertEquals(BigInteger.ZERO, txInfo.inputs().head().outRef().index());
        assertEquals(1, txInfo.outputs().size());
        assertEquals(BigInteger.valueOf(2_000_000), txInfo.outputs().head().value().lovelaceOf());
    }

    // --- Reference scripts in outputs: every language, native too (the ledger's TxOut reference script hash) ---

    /** blake2b-224 of 0x00 ‖ the native script {@code [0, h'11' * 28]} (a ScriptPubkey). */
    private static final String NATIVE_REF_HASH = "5334c8c55ec6518f2e262da617d3170bf0722f43813d64dbaf0ff0b9";

    @Test
    void evaluateTx_v1_babbage_nativeReferenceScriptOutput_failsReferenceScriptsNotSupported() throws Exception {
        // Babbage's transTxOutV1 rejects any reference script, native too (Babbage/TxInfo.hs:120-126)
        var result = createEvaluator(null, 8).evaluateTx(v1NativeRefScriptMint().serialize(),
                Set.of(dummyUtxo(DUMMY_TX_HASH)));

        assertFalse(result.isSuccessful());
        assertTrue(result.getResponse().contains("BadTranslation ReferenceScriptsNotSupported: Output: 0"),
                result.getResponse());
    }

    @Test
    void evaluateTx_v1_conway_nativeReferenceScriptOutput_translates() throws Exception {
        // From Conway a V1 context leaves the reference script out
        for (int pv : new int[]{9, 10}) {
            var result = createEvaluator(null, pv).evaluateTx(v1NativeRefScriptMint().serialize(),
                    Set.of(dummyUtxo(DUMMY_TX_HASH)));
            assertTrue(result.isSuccessful(), "PV " + pv + ": " + result.getResponse());
        }
    }

    @Test
    void guardingRedeemer_hasNoPlutusV3Purpose_andFailsEvaluation() throws Exception {
        // CCL 0.8.0-pre8 reads the Dijkstra era's guard-script redeemer tag; a Plutus V3 context has no purpose for it.
        var tx = mintTx(List.of(new TransactionInput(DUMMY_TX_HASH, 0)), List.of());
        var redeemer = tx.getWitnessSet().getRedeemers().getFirst();
        redeemer.setTag(RedeemerTag.Guarding);
        var converter = TestConverters.of(tx, Set.of(dummyUtxo(DUMMY_TX_HASH)), 10);
        var error = assertThrows(IllegalArgumentException.class, () -> converter.redeemerToScriptPurpose(redeemer));
        assertTrue(error.getMessage().contains("Guarding redeemer 0"), error.getMessage());

        var result = createEvaluator(null, 10).evaluateTx(tx.serialize(), Set.of(dummyUtxo(DUMMY_TX_HASH)));
        assertFalse(result.isSuccessful(), String.valueOf(result.getResponse()));
        assertTrue(String.valueOf(result.getResponse()).contains("Guarding"), String.valueOf(result.getResponse()));
    }

    @Test
    void nativeAndPlutusReferenceScriptOutputs_encodeTheirHashesInV2AndV3Contexts() throws Exception {
        var tx = mintTx(List.of(new TransactionInput(DUMMY_TX_HASH, 0)), List.of(
                refScriptOutput(new ScriptPubkey("11".repeat(28)).scriptRefBytes()),
                refScriptOutput(v2AlwaysTrueScript.scriptRefBytes())));
        for (int pv : new int[]{8, 10}) {
            var converter = TestConverters.of(tx, Set.of(dummyUtxo(DUMMY_TX_HASH)), pv);
            var txInfo = converter.buildTxInfo();
            var purpose = converter.redeemerToScriptPurpose(tx.getWitnessSet().getRedeemers().getFirst());
            var v2Context = (org.julclang.core.PlutusData.ConstrData)
                    V1V2ScriptContextBuilder.build(PlutusLanguage.PLUTUS_V2, txInfo, purpose, pv);

            // The outputs are field 2 of both the V2 and the V3 TxInfo
            for (var txInfoData : List.of(v2Context.fields().getFirst(), txInfo.toPlutusData())) {
                var outputs = ((org.julclang.core.PlutusData.ListData)
                        ((org.julclang.core.PlutusData.ConstrData) txInfoData).fields().get(2)).items();
                assertEquals(justHash(NATIVE_REF_HASH), referenceScriptField(outputs.get(0)),
                        "native reference script at PV " + pv);
                assertEquals(justHash(v2AlwaysTrueHash), referenceScriptField(outputs.get(1)),
                        "PlutusV2 reference script at PV " + pv);
            }
        }
    }

    @Test
    void evaluateTx_undecodableReferenceScriptOutput_failsTheEvaluation() throws Exception {
        // An unknown script language ([4, h'00']), or bytes that are no script: an error, never a context without
        // the output's reference script hash
        for (String scriptRef : List.of("82044100", "00")) {
            var tx = mintTx(List.of(new TransactionInput(DUMMY_TX_HASH, 0)),
                    List.of(refScriptOutput(HexFormat.of().parseHex(scriptRef))));
            var result = createEvaluator(null).evaluateTx(tx.serialize(), Set.of(dummyUtxo(DUMMY_TX_HASH)));

            assertFalse(result.isSuccessful(), scriptRef);
            assertTrue(result.getResponse().contains("Failed to deserialize the reference script of output 0"),
                    result.getResponse());
        }
    }

    /** A PlutusV1 always-true mint of one token whose output 0 carries a native reference script. */
    private static Transaction v1NativeRefScriptMint() throws Exception {
        var v1 = PlutusV1Script.builder().cborHex(JulcScriptAdapter.fromProgram(Program.plutusV1(
                Term.lam("r", Term.lam("ctx", Term.const_(Constant.unit()))))).getCborHex()).build();
        var multiAsset = new MultiAsset();
        multiAsset.setPolicyId(HexFormat.of().formatHex(v1.getScriptHash()));
        multiAsset.setAssets(List.of(new Asset("746f6b656e", BigInteger.ONE)));
        return Transaction.builder()
                .body(TransactionBody.builder().inputs(List.of(new TransactionInput(DUMMY_TX_HASH, 0)))
                        .outputs(List.of(refScriptOutput(new ScriptPubkey("11".repeat(28)).scriptRefBytes())))
                        .fee(BigInteger.valueOf(200_000)).mint(List.of(multiAsset)).build())
                .witnessSet(TransactionWitnessSet.builder()
                        .redeemers(List.of(redeemer(RedeemerTag.Mint)))
                        .plutusV1Scripts(List.of(v1)).build())
                .build();
    }

    private static TransactionOutput refScriptOutput(byte[] scriptRef) {
        return TransactionOutput.builder().address(DUMMY_ADDR)
                .value(new Value(BigInteger.valueOf(2_000_000), List.of())).scriptRef(scriptRef).build();
    }

    /** The reference script field (index 3) of an encoded V2/V3 TxOut. */
    private static org.julclang.core.PlutusData referenceScriptField(org.julclang.core.PlutusData txOut) {
        return ((org.julclang.core.PlutusData.ConstrData) txOut).fields().get(3);
    }

    /** {@code Just hash}: {@code Constr 0 [B hash]}. */
    private static org.julclang.core.PlutusData justHash(String hex) {
        return new org.julclang.core.PlutusData.ConstrData(0,
                List.of(new org.julclang.core.PlutusData.BytesData(HexFormat.of().parseHex(hex))));
    }

    /** A UTxO at {@code scriptHash}'s address with an inline datum (CBOR integer 8). */
    private static Utxo scriptUtxo(String txHash, String scriptHash) {
        return Utxo.builder().txHash(txHash).outputIndex(0).address(buildScriptAddress(scriptHash))
                .amount(List.of(Amount.lovelace(BigInteger.valueOf(5_000_000)))).inlineDatum("08").build();
    }

    private static Utxo dummyUtxo(String txHash) {
        return Utxo.builder().txHash(txHash).outputIndex(0).address(DUMMY_ADDR)
                .amount(List.of(Amount.lovelace(BigInteger.valueOf(10_000_000)))).build();
    }

    /** A spend of {@code txHash#0} with a Spend redeemer and the given body fields and scripts. */
    private static Transaction spendTx(String txHash, TransactionBody.TransactionBodyBuilder body,
                                       TransactionWitnessSet.TransactionWitnessSetBuilder witnesses) {
        return Transaction.builder()
                .body(body.inputs(List.of(new TransactionInput(txHash, 0))).outputs(List.of())
                        .fee(BigInteger.valueOf(200_000)).build())
                .witnessSet(witnesses.redeemers(List.of(redeemer(RedeemerTag.Spend))).build())
                .build();
    }

    /** A PlutusV3 always-true mint of one token, spending {@code inputs} into {@code outputs}. */
    private static Transaction mintTx(List<TransactionInput> inputs, List<TransactionOutput> outputs) {
        var multiAsset = new MultiAsset();
        multiAsset.setPolicyId(alwaysTrueHash);
        multiAsset.setAssets(List.of(new Asset("746f6b656e", BigInteger.ONE)));
        return Transaction.builder()
                .body(TransactionBody.builder().inputs(inputs).outputs(outputs)
                        .fee(BigInteger.valueOf(200_000)).mint(List.of(multiAsset)).build())
                .witnessSet(TransactionWitnessSet.builder()
                        .redeemers(List.of(redeemer(RedeemerTag.Mint)))
                        .plutusV3Scripts(List.of(alwaysTrueScript)).build())
                .build();
    }

    private static Redeemer redeemer(RedeemerTag tag) {
        return Redeemer.builder().tag(tag).index(BigInteger.ZERO).data(new BigIntPlutusData(BigInteger.valueOf(36)))
                .exUnits(ExUnits.builder().mem(BigInteger.ZERO).steps(BigInteger.ZERO).build()).build();
    }

    private static final String DUMMY_TX_HASH = "ab".repeat(32);
    private static final String DUMMY_ADDR = "addr_test1qz2fxv2umyhttkxyxp8x0dlpdt3k6cwng5pxj3jhsydzer3jcu5d8ps7zex2k2xt3uqxgjqnnj83ws8lhrn648jjxtwq2ytjqp";

    private static Transaction buildMinimalTx(long validityStart, long ttl) {
        return Transaction.builder()
                .body(TransactionBody.builder()
                        .inputs(List.of(new TransactionInput(DUMMY_TX_HASH, 0)))
                        .outputs(List.of())
                        .fee(BigInteger.valueOf(200_000))
                        .ttl(ttl)
                        .validityStartInterval(validityStart)
                        .build())
                .build();
    }

    private static Set<Utxo> dummyInputUtxos() {
        return Set.of(Utxo.builder()
                .txHash(DUMMY_TX_HASH)
                .outputIndex(0)
                .address(DUMMY_ADDR)
                .amount(List.of(Amount.lovelace(BigInteger.valueOf(5_000_000))))
                .build());
    }

    private static org.julclang.vm.JulcVmProvider findScalusProvider() {
        for (var provider : java.util.ServiceLoader.load(org.julclang.vm.JulcVmProvider.class)) {
            if ("Scalus".equals(provider.name())) {
                return provider;
            }
        }
        return null;
    }

    // --- Helpers ---

    /**
     * Build a minimal V2 ScriptContext as raw PlutusData for testing.
     * V2 ScriptContext = Constr 0 [TxInfo, ScriptPurpose]
     */
    private static org.julclang.core.PlutusData buildMinimalV2SpendingContext() {
        // Use short alias for readability
        var PD = org.julclang.core.PlutusData.class;

        byte[] txHashBytes = HexFormat.of().parseHex("aa".repeat(32));
        byte[] scriptHashBytes = HexFormat.of().parseHex("bb".repeat(28));
        byte[] signerHashBytes = HexFormat.of().parseHex("cc".repeat(28));

        // TxId = Constr 0 [B hash]
        var txId = new org.julclang.core.PlutusData.ConstrData(0,
                List.of(new org.julclang.core.PlutusData.BytesData(txHashBytes)));
        // TxOutRef = Constr 0 [TxId, I index]
        var txOutRef = new org.julclang.core.PlutusData.ConstrData(0,
                List.of(txId, new org.julclang.core.PlutusData.IntData(BigInteger.ZERO)));
        // Address: Constr 0 [ScriptCredential(Constr 1 [B hash]), Nothing(Constr 1 [])]
        var scriptCred = new org.julclang.core.PlutusData.ConstrData(1,
                List.of(new org.julclang.core.PlutusData.BytesData(scriptHashBytes)));
        var noStaking = new org.julclang.core.PlutusData.ConstrData(1, List.of());
        var address = new org.julclang.core.PlutusData.ConstrData(0,
                List.of(scriptCred, noStaking));
        // Value: Map { B"" -> Map { B"" -> I 5000000 } }
        var value = new org.julclang.core.PlutusData.MapData(List.of(
                new org.julclang.core.PlutusData.Pair(
                        new org.julclang.core.PlutusData.BytesData(new byte[0]),
                        new org.julclang.core.PlutusData.MapData(List.of(
                                new org.julclang.core.PlutusData.Pair(
                                        new org.julclang.core.PlutusData.BytesData(new byte[0]),
                                        new org.julclang.core.PlutusData.IntData(BigInteger.valueOf(5_000_000))))))));
        // OutputDatum.InlineDatum = Constr 2 [IntData(8)]
        var outputDatum = new org.julclang.core.PlutusData.ConstrData(2,
                List.of(new org.julclang.core.PlutusData.IntData(BigInteger.valueOf(8))));
        // Maybe ScriptHash = Nothing = Constr 1 []
        var noRefScript = new org.julclang.core.PlutusData.ConstrData(1, List.of());
        // V2 TxOut = Constr 0 [address, value, outputDatum, maybeRefScript]
        var txOut = new org.julclang.core.PlutusData.ConstrData(0,
                List.of(address, value, outputDatum, noRefScript));
        // TxInInfo = Constr 0 [TxOutRef, TxOut]
        var txInInfo = new org.julclang.core.PlutusData.ConstrData(0,
                List.of(txOutRef, txOut));
        // Fee value
        var fee = new org.julclang.core.PlutusData.MapData(List.of(
                new org.julclang.core.PlutusData.Pair(
                        new org.julclang.core.PlutusData.BytesData(new byte[0]),
                        new org.julclang.core.PlutusData.MapData(List.of(
                                new org.julclang.core.PlutusData.Pair(
                                        new org.julclang.core.PlutusData.BytesData(new byte[0]),
                                        new org.julclang.core.PlutusData.IntData(BigInteger.valueOf(200_000))))))));
        // Empty structures
        var emptyList = new org.julclang.core.PlutusData.ListData(List.of());
        var emptyMap = new org.julclang.core.PlutusData.MapData(List.of());
        // ValidRange = always: Interval(LowerBound(NegInf, True), UpperBound(PosInf, True))
        var negInf = new org.julclang.core.PlutusData.ConstrData(0, List.of());
        var posInf = new org.julclang.core.PlutusData.ConstrData(2, List.of());
        var trueBool = new org.julclang.core.PlutusData.ConstrData(1, List.of());
        var lowerBound = new org.julclang.core.PlutusData.ConstrData(0,
                List.of(negInf, trueBool));
        var upperBound = new org.julclang.core.PlutusData.ConstrData(0,
                List.of(posInf, trueBool));
        var validRange = new org.julclang.core.PlutusData.ConstrData(0,
                List.of(lowerBound, upperBound));
        // Signatories
        var signerPkh = new org.julclang.core.PlutusData.BytesData(signerHashBytes);
        // V2 ScriptPurpose.Spending = Constr 1 [txOutRef]
        var purpose = new org.julclang.core.PlutusData.ConstrData(1,
                List.of(txOutRef));

        // V2 TxInfo = Constr 0 [inputs, refInputs, outputs, fee, mint, dcert, wdrl,
        //   validRange, signatories, redeemers, data, id]
        var txInfo = new org.julclang.core.PlutusData.ConstrData(0, List.of(
                new org.julclang.core.PlutusData.ListData(List.of(txInInfo)),  // inputs
                emptyList,     // referenceInputs
                emptyList,     // outputs
                fee,           // fee (Value)
                emptyMap,      // mint (Value = empty map)
                emptyList,     // dcert
                emptyMap,      // wdrl
                validRange,    // validRange
                new org.julclang.core.PlutusData.ListData(List.of(signerPkh)), // signatories
                emptyMap,      // redeemers
                emptyMap,      // data (witness datums)
                txId           // id
        ));

        return new org.julclang.core.PlutusData.ConstrData(0,
                List.of(txInfo, purpose));
    }

    private static final String V4_UNIT = "450102002499";
    private static final PlutusV4Script V4_SCRIPT = JulcScriptAdapter.toPlutusV4Script(
            Program.plutusV4(Term.lam("ctx", Term.const_(Constant.unit()))));
    private static final String GUARD_REDEEMER = guardRedeemer("07");
    private static final String V4_WITNESS = "08d901028146" + V4_UNIT;
    // The existing BYRON_ADDR fixture as raw address bytes, carried by a redeemer-free sibling.
    private static final String BYRON_SIBLING = "83a20080018182582b"
            + "82d818582183581cba970ad36654d8dd8f74274b733452ddeab9a62a397746be3c42ccdda0001a9026da5b"
            + "1a00989680a1" + V4_WITNESS + "f6";
    private static final String GUARD_WITNESSES = "a2" + GUARD_REDEEMER + V4_WITNESS;
    private static final String GUARD_ONLY = "a1" + GUARD_REDEEMER;
    private static final String OUTPUT_WITH_SCRIPT = "a300581d60" + "12".repeat(28) + "011a0098968003d818";
    private static final String V4_OUTPUT = OUTPUT_WITH_SCRIPT + "49820446" + V4_UNIT;
    // Split the tag-24 payload, the Plutus byte string, or both. All carry the same V4_UNIT.
    private static final List<String> CHUNKED_V4_OUTPUTS = List.of(
            OUTPUT_WITH_SCRIPT + "5f4282044746" + V4_UNIT + "ff",
            OUTPUT_WITH_SCRIPT + "4c82045f4245014402002499ff",
            OUTPUT_WITH_SCRIPT + "5f4582045f424547014402002499ffff");

    private static String guardRedeemer(String data) {
        return "05a182060082" + data + "820000";
    }

    private static String guard() throws Exception {
        return "8201581c" + HexFormat.of().formatHex(V4_SCRIPT.getScriptHash());
    }

    private static byte[] batch(String datum) throws Exception {
        // Each child executes Guarding[0] and requests a datum for the same top-level guard.
        String body = "83a4008001800ed9010281" + guard() + "1818a1" + guard();
        String first = body + datum + GUARD_WITNESSES + "f6";
        String second = body + "09" + GUARD_WITNESSES + "f6";
        return HexFormat.of().parseHex("84a50080018002000ed9010281" + guard() + "17d9010282"
                + first + second + GUARD_WITNESSES + "f5f6");
    }

    @Test
    void childUsesParentWitness() throws Exception {
        checkSharedWitness(GUARD_ONLY, GUARD_WITNESSES);
    }

    @Test
    void parentUsesChildWitness() throws Exception {
        checkSharedWitness(GUARD_WITNESSES, GUARD_ONLY);
    }

    private void checkSharedWitness(String childWitnesses, String parentWitnesses) throws Exception {
        String child = "83a4008001800ed9010281" + guard() + "1818a1" + guard() + "08" + childWitnesses + "f6";
        byte[] bytes = HexFormat.of().parseHex("84a50080018002000ed9010281" + guard()
                + "17d9010281" + child + parentWitnesses + "f5f6");
        String hash = HexFormat.of().formatHex(V4_SCRIPT.getScriptHash());
        var args = JulcTransactionEvaluator.dijkstraArguments(bytes, Set.of(), null,
                Map.of(hash, PlutusLanguage.PLUTUS_V4));
        var result = createEvaluator(null, 12).evaluateDijkstra(bytes, Set.of());
        assertTrue(result.isSuccessful(), result.getResponse());
        assertEquals(2, result.getValue().size());
        var ids = originalIds(bytes);
        for (int i = 0; i < 2; i++) {
            var estimate = result.getValue().get(i);
            assertEquals(ids.get(i), args.get(i).txId());
            assertEquals(ids.get(i), estimate.txId());
            assertEquals(i == 0 ? OptionalInt.of(0) : OptionalInt.empty(), estimate.subTransactionIndex());
            assertEquals(BigInteger.valueOf(5), estimate.result().getExUnits().getSteps());
        }
    }

    private static byte[] guardWithSibling(String sibling) throws Exception {
        String first = "83a3008001800ed9010281" + guard() + GUARD_ONLY + "f6";
        return HexFormat.of().parseHex("84a400800180020017d9010282" + first + sibling + "a0f5f6");
    }

    @Test
    void laterSiblingWithoutRedeemersCanSupplyWitnessOrCreatedScript() throws Exception {
        var evaluator = createEvaluator(null, 12);
        for (String sibling : List.of("83a200800180a1" + V4_WITNESS + "f6", "83a200800181" + V4_OUTPUT + "a0f6")) {
            var result = evaluator.evaluateDijkstra(guardWithSibling(sibling), Set.of());
            assertTrue(result.isSuccessful(), result.getResponse());
            assertEquals(1, result.getValue().size());
            assertEquals(OptionalInt.of(0), result.getValue().getFirst().subTransactionIndex());
        }
        var missing = evaluator.evaluateDijkstra(guardWithSibling("83a200800180a0f6"), Set.of());
        assertFalse(missing.isSuccessful());
        assertTrue(missing.getResponse().contains("child[0]") && missing.getResponse().contains("Script not found"),
                missing.getResponse());
    }

    @Test
    void standaloneGuardUsesCreatedOutputOrCollateralReturnWithoutSupplier() throws Exception {
        var evaluator = createEvaluator(null, 12);
        for (String body : List.of("a400800181" + V4_OUTPUT + "0200", "a500800180020010" + V4_OUTPUT)) {
            var bytes = HexFormat.of().parseHex("84" + body + "0ed9010281" + guard() + GUARD_ONLY + "f5f6");
            var result = evaluator.evaluateTx(bytes, Set.of());
            assertTrue(result.isSuccessful(), result.getResponse());
            assertEquals(1, result.getValue().size());
        }
    }

    private static Map<String, PlutusLanguage> v4Languages() throws Exception {
        return Map.of(HexFormat.of().formatHex(V4_SCRIPT.getScriptHash()), PlutusLanguage.PLUTUS_V4);
    }

    private static String originalId(RawTx member) {
        return HexFormat.of().formatHex(Blake2bUtil.blake2bHash256(member.body().bytes()));
    }

    private static List<String> originalIds(byte[] bytes) {
        var parent = RawTx.of(bytes);
        var ids = new ArrayList<String>();
        for (var child : parent.body(Era.Dijkstra).subTransactions()) ids.add(originalId(child));
        ids.add(originalId(parent));
        return ids;
    }

    @Test
    void childGuardDoesNotTranslateByronOutputOfWitnessOnlySibling() throws Exception {
        var bytes = guardWithSibling(BYRON_SIBLING);
        var evaluator = createEvaluator(null, 12);
        var result = evaluator.evaluateDijkstra(bytes, Set.of());
        assertTrue(result.isSuccessful(), result.getResponse());
        assertEquals(1, result.getValue().size());
        var expected = originalIds(bytes).getFirst();
        assertEquals(expected, result.getValue().getFirst().txId());
        var arguments = JulcTransactionEvaluator.dijkstraArguments(bytes, Set.of(), null, v4Languages());
        assertEquals(1, arguments.size());
        assertEquals(expected, arguments.getFirst().txId());
        assertFalse(evaluator.evaluateTx(bytes, Set.of()).isSuccessful());
    }

    @Test
    void parentGuardRequiresTheChildViewEvenWithoutChildRedeemers() throws Exception {
        var bytes = HexFormat.of().parseHex("84a50080018002000ed9010281" + guard()
                + "17d9010281" + BYRON_SIBLING + GUARD_ONLY + "f5f6");
        assertRejectedByBoth(bytes, "ByronTxOutInContext");
    }

    private void assertRejectedByBoth(byte[] bytes, String error) throws Exception {
        var languages = v4Languages();
        var result = createEvaluator(null, 12).evaluateDijkstra(bytes, Set.of());
        assertFalse(result.isSuccessful());
        assertTrue(result.getResponse().contains(error), result.getResponse());
        var failure = assertThrows(IllegalArgumentException.class,
                () -> JulcTransactionEvaluator.dijkstraArguments(bytes, Set.of(), null, languages));
        assertTrue(failure.getMessage().contains(error), failure.getMessage());
    }

    @Test
    void w51RejectsChunkedReferencesInEveryOutputSource() throws Exception {
        for (String output : CHUNKED_V4_OUTPUTS) {
            var regular = HexFormat.of().parseHex("84a400800181" + output + "02000ed9010281"
                    + guard() + GUARD_ONLY + "f5f6");
            var collateral = HexFormat.of().parseHex("84a500800180020010" + output + "0ed9010281"
                    + guard() + GUARD_ONLY + "f5f6");
            assertRejectedByBoth(regular, "reference script");
            assertRejectedByBoth(collateral, "reference script");
            assertRejectedByBoth(guardWithSibling("83a200800181" + output + "a0f6"), "reference script");
        }
    }

    @Test
    void w51RejectsChunkedSiblingWitnessAndNestedNativeKey() throws Exception {
        var witness = guardWithSibling("83a200800180a108d90102815f46" + V4_UNIT + "fff6");
        assertRejectedByBoth(witness, "definite Plutus byte string");
        // Even an unused native reference in the sibling supplying a valid V4 witness must decode.
        var nativeRef = OUTPUT_WITH_SCRIPT + "5828820082018182005f5818" + "11".repeat(24) + "4411111111ff";
        assertRejectedByBoth(guardWithSibling("83a200800181" + nativeRef + "a1" + V4_WITNESS + "f6"),
                "a native script has an indefinite byte string");
    }

    @Test
    void w51KeepsDefiniteReferencesAndOriginalIdsAcrossSources() throws Exception {
        var evaluator = createEvaluator(null, 12);
        // Include a wider definite header to distinguish original bytes from re-encoded output.
        for (String output : List.of(V4_OUTPUT, OUTPUT_WITH_SCRIPT + "580a82045806" + V4_UNIT)) {
            for (byte[] bytes : List.of(
                    HexFormat.of().parseHex("84a400800181" + output + "02000ed9010281" + guard() + GUARD_ONLY + "f5f6"),
                    HexFormat.of().parseHex("84a500800180020010" + output + "0ed9010281" + guard() + GUARD_ONLY + "f5f6"),
                    guardWithSibling("83a200800181" + output + "a0f6"))) {
                var result = evaluator.evaluateDijkstra(bytes, Set.of());
                assertTrue(result.isSuccessful(), result.getResponse());
                assertEquals(1, result.getValue().size());
                var estimate = result.getValue().getFirst();
                var args = JulcTransactionEvaluator.dijkstraArguments(bytes, Set.of(), null, v4Languages());
                String id = originalIds(bytes).getFirst();
                assertEquals(id, estimate.txId());
                assertEquals(id, args.getFirst().txId());
                assertEquals(BigInteger.valueOf(5), estimate.result().getExUnits().getSteps());
                assertEquals(BigInteger.valueOf(5), estimate.result().getExUnits().getMem());
            }
        }
    }

    private static byte[] batchWithSharedReference(String hash, String parentData) {
        // Two children and their parent use one script advertised only by the parent's reference input.
        String guard = "8201581c" + hash;
        String child = "83a4008001800ed9010281" + guard + "1818a1" + guard;
        return HexFormat.of().parseHex("84a60080018002000ed9010281" + guard
                + "12d9010281825820" + DUMMY_TX_HASH + "0017d9010282"
                + child + "08" + GUARD_ONLY + "f6" + child + "09" + GUARD_ONLY + "f6"
                + "a1" + guardRedeemer(parentData) + "f5f6");
    }

    @Test
    void suppliedScriptIsFetchedOnceAndExpiresAtTheBatchBoundary() throws Exception {
        var hash = HexFormat.of().formatHex(V4_SCRIPT.getScriptHash());
        var input = dummyUtxo(DUMMY_TX_HASH);
        input.setReferenceScriptHash(hash);
        var bytes = batchWithSharedReference(hash, "07");
        var lookups = new ArrayList<String>();
        var evaluator = createEvaluator(requested -> {
            lookups.add(requested);
            return lookups.size() == 1 ? Optional.of(V4_SCRIPT) : Optional.empty();
        }, 12);

        var result = evaluator.evaluateDijkstra(bytes, Set.of(input));
        assertTrue(result.isSuccessful(), result.getResponse());
        assertEquals(List.of(hash), lookups);
        var estimates = result.getValue();
        assertEquals(3, estimates.stream().map(JulcTransactionEvaluator.BodyEstimate::txId).distinct().count());
        assertEquals(List.of(OptionalInt.of(0), OptionalInt.of(1), OptionalInt.empty()),
                estimates.stream().map(JulcTransactionEvaluator.BodyEstimate::subTransactionIndex).toList());
        for (var estimate : estimates) {
            assertEquals(BigInteger.valueOf(5), estimate.result().getExUnits().getSteps());
            assertEquals(BigInteger.valueOf(5), estimate.result().getExUnits().getMem());
        }

        var next = evaluator.evaluateDijkstra(bytes, Set.of(input));
        assertFalse(next.isSuccessful());
        assertTrue(next.getResponse().contains("Script not found"), next.getResponse());
        assertEquals(List.of(hash, hash), lookups);
    }

    @Test
    void cachedScriptStillEvaluatesEachRedeemer() throws Exception {
        // V4 context field 1 is the redeemer. UnIData succeeds for the children and fails on the parent's bytes.
        var fields = Term.apply(Term.builtin(DefaultFun.UnListData), Term.var(1));
        var tail = Term.apply(Term.force(Term.builtin(DefaultFun.TailList)), fields);
        var data = Term.apply(Term.force(Term.builtin(DefaultFun.HeadList)), tail);
        var check = Term.apply(Term.builtin(DefaultFun.UnIData), data);
        var body = Term.apply(Term.lam("ignored", Term.const_(Constant.unit())), check);
        var script = JulcScriptAdapter.toPlutusV4Script(Program.plutusV4(Term.lam("ctx", body)));
        var hash = HexFormat.of().formatHex(script.getScriptHash());
        var input = dummyUtxo(DUMMY_TX_HASH);
        input.setReferenceScriptHash(hash);
        var lookups = new ArrayList<String>();
        var evaluator = createEvaluator(requested -> {
            lookups.add(requested);
            return Optional.of(script);
        }, 12);

        var result = evaluator.evaluateDijkstra(batchWithSharedReference(hash, "4107"), Set.of(input));
        assertFalse(result.isSuccessful());
        assertTrue(result.getResponse().startsWith("parent ")
                && result.getResponse().contains("Script evaluation failed for Guarding[0]"), result.getResponse());
        assertEquals(List.of(hash), lookups);
    }

    @Test
    void cachedWitnessCannotSatisfyAnotherScriptHash() throws Exception {
        // The sibling supplies the first child's witness, then needs a different script at the same pointer.
        var failing = JulcScriptAdapter.toPlutusV4Script(Program.plutusV4(Term.lam("ctx", Term.error())));
        var hash = HexFormat.of().formatHex(failing.getScriptHash());
        var input = dummyUtxo(DUMMY_TX_HASH);
        input.setReferenceScriptHash(hash);
        var bytes = guardWithSibling("83a4008001800ed90102818201581c" + hash
                + "12d9010281825820" + DUMMY_TX_HASH + "00" + GUARD_WITNESSES + "f6");
        var result = createEvaluator(requested -> {
            assertEquals(hash, requested);
            return Optional.of(failing);
        }, 12).evaluateDijkstra(bytes, Set.of(input));
        assertFalse(result.isSuccessful());
        assertTrue(result.getResponse().startsWith("child[1] ")
                && result.getResponse().contains("Script evaluation failed for Guarding[0]"), result.getResponse());
    }

    @Test
    void supplierMustMatchASpendingOrReferenceInputOfTheBatch() throws Exception {
        var input = dummyUtxo(DUMMY_TX_HASH);
        input.setReferenceScriptHash(HexFormat.of().formatHex(V4_SCRIPT.getScriptHash()));
        var evaluator = createEvaluator(h -> Optional.of(V4_SCRIPT), 12);
        String inputs = "81825820" + DUMMY_TX_HASH + "00";
        for (String body : List.of("a200" + inputs + "0180", "a30080018012" + inputs)) {
            var bytes = guardWithSibling("83" + body + "a0f6");
            var result = evaluator.evaluateDijkstra(bytes, Set.of(input));
            assertTrue(result.isSuccessful(), result.getResponse());
            var wrong = createEvaluator(h -> Optional.of(alwaysTrueScript), 12)
                    .evaluateDijkstra(bytes, Set.of(input));
            assertFalse(wrong.isSuccessful());
            assertTrue(wrong.getResponse().contains("mismatched reference"), wrong.getResponse());
        }
        // The caller's UTxO set may include unrelated scripts. Do not even query the supplier for them.
        var unrelated = guardWithSibling("83a200800180a0f6");
        var missing = createEvaluator(h -> fail("Unexpected lookup " + h), 12)
                .evaluateDijkstra(unrelated, Set.of(input));
        assertFalse(missing.isSuccessful());
        assertTrue(missing.getResponse().contains("Script not found"), missing.getResponse());
    }

    @Test
    void dijkstraEstimatesPreserveBodyIdentityAndDoNotFlatten() throws Exception {
        var evaluator = createEvaluator(null, 12);
        assertEquals("PlutusScriptV4", V4_SCRIPT.getType());
        assertEquals("46" + V4_UNIT, V4_SCRIPT.getCborHex());
        byte[] bytes = batch("08");
        var flat = evaluator.evaluateTx(bytes, Set.of());
        assertFalse(flat.isSuccessful());
        assertTrue(flat.getResponse().contains("evaluateDijkstra"), flat.getResponse());
        var result = evaluator.evaluateDijkstra(bytes, Set.of());
        assertTrue(result.isSuccessful(), result.getResponse());
        var estimates = result.getValue();
        assertEquals(3, estimates.size());
        assertEquals(3, estimates.stream().map(e -> e.txId()).distinct().count());
        for (int i = 0; i < 3; i++) {
            var estimate = estimates.get(i);
            assertEquals(i == 2 ? OptionalInt.empty() : OptionalInt.of(i), estimate.subTransactionIndex());
            assertEquals(RedeemerTag.Guarding, estimate.result().getRedeemerTag());
            assertEquals(0, estimate.result().getIndex());
            // CEK startup, apply, lambda, data constant and unit constant at one unit each.
            assertEquals(BigInteger.valueOf(5), estimate.result().getExUnits().getSteps());
            assertEquals(BigInteger.valueOf(5), estimate.result().getExUnits().getMem());
        }
        assertFalse(createEvaluator(null, 11).evaluateDijkstra(bytes, Set.of()).isSuccessful());
    }

    @Test
    void startingBalanceIntervalsRejectOnlyLegacyContextsAtPv12() throws Exception {
        // Node 11.3.0, ledger 3fba3781, Dijkstra/Imp/UtxosSpec.hs.
        // Key 27 alone must trigger this error, independently of ordinary intervals (26).
        String interval = "181ba1581de0" + "22".repeat(28) + "820309";
        String mint = "00800180020009a1581c" + alwaysTrueHash + "a14001";
        String witnesses = "a205a1820100820782000007d9010281" + alwaysTrueScript.getCborHex() + "f5f6";
        var bytes = HexFormat.of().parseHex("84a5" + mint + interval + witnesses);
        var expected = BadTranslationException.ContextError.StartingAccountBalanceIntervalsNotSupported;
        for (var language : List.of(PlutusLanguage.PLUTUS_V1, PlutusLanguage.PLUTUS_V2, PlutusLanguage.PLUTUS_V3)) {
            var failure = assertThrows(IllegalArgumentException.class, () ->
                    JulcTransactionEvaluator.dijkstraArguments(bytes, Set.of(), null, Map.of(alwaysTrueHash, language)));
            assertEquals(expected, assertInstanceOf(BadTranslationException.class, failure.getCause()).contextError());
        }

        var params = new ProtocolParams();
        params.setProtocolMajorVer(12);
        params.setMaxTxExMem("14000000");
        params.setMaxTxExSteps("10000000000");
        params.setCostModelsRaw(new LinkedHashMap<>(Map.of("PlutusV3", Collections.nCopies(369, 1L))));
        var evaluator = new JulcTransactionEvaluator(emptyUtxos(), () -> params, null);
        var control = HexFormat.of().parseHex("84a4" + mint + witnesses);
        assertTrue(evaluator.evaluateTx(control, Set.of()).isSuccessful());
        for (var result : List.of(evaluator.evaluateTx(bytes, Set.of()), evaluator.evaluateDijkstra(bytes, Set.of()))) {
            assertFalse(result.isSuccessful());
            assertTrue(result.getResponse().contains(expected.name()), result.getResponse());
        }

        var v4 = HexFormat.of().parseHex("84a50080018002000ed9010281" + guard() + interval + GUARD_WITNESSES + "f5f6");
        assertEquals(1, JulcTransactionEvaluator.dijkstraArguments(v4, Set.of(), null, v4Languages()).size());
        assertTrue(createEvaluator(null, 12).evaluateDijkstra(v4, Set.of()).isSuccessful());
    }

    @Test
    void pv12MintArgumentsFollowTheResolvedLanguage() {
        String hash = "ab".repeat(28);
        var bytes = HexFormat.of().parseHex("84a400800180020009a1581c" + hash + "a14001a105a18201008207820000f5f6");
        for (var language : List.of(PlutusLanguage.PLUTUS_V1, PlutusLanguage.PLUTUS_V2,
                PlutusLanguage.PLUTUS_V3, PlutusLanguage.PLUTUS_V4)) {
            var scripts = JulcTransactionEvaluator.dijkstraArguments(bytes, Set.of(), null, Map.of(hash, language));
            assertEquals(1, scripts.size());
            var script = scripts.getFirst();
            assertEquals(hash, script.scriptHash());
            assertTrue(script.subTransactionIndex().isEmpty());
            assertEquals(RedeemerTag.Mint, script.tag());
            assertEquals(language.requiresUnitResult() ? 1 : 2, script.arguments().size());
            assertEquals(language == PlutusLanguage.PLUTUS_V4, script.arguments().getLast() instanceof ListData);
        }
    }

    @Test
    void dijkstraArgumentsPreserveMemberIdentityWithoutRunningTheVm() throws Exception {
        var hash = HexFormat.of().formatHex(V4_SCRIPT.getScriptHash());
        var bytes = batch("08");
        var args = JulcTransactionEvaluator.dijkstraArguments(bytes, Set.of(), null,
                Map.of(hash, PlutusLanguage.PLUTUS_V4));
        var estimates = createEvaluator(null, 12).evaluateDijkstra(bytes, Set.of()).getValue();
        var ids = originalIds(bytes);
        assertEquals(3, args.size());
        for (int i = 0; i < 3; i++) {
            var item = args.get(i);
            assertEquals(ids.get(i), estimates.get(i).txId());
            assertEquals(ids.get(i), item.txId());
            assertEquals(estimates.get(i).subTransactionIndex(), item.subTransactionIndex());
            assertEquals(RedeemerTag.Guarding, item.tag());
            assertEquals(0, item.index());
            assertEquals(hash, item.scriptHash());
            assertEquals(1, item.arguments().size());
            assertEquals(4, assertInstanceOf(ListData.class, item.arguments().getFirst()).items().size());
        }
        assertNotEquals(args.getFirst().arguments(), args.getLast().arguments());
        var missing = assertThrows(IllegalArgumentException.class,
                () -> JulcTransactionEvaluator.dijkstraArguments(bytes, Set.of(), null, Map.of()));
        assertTrue(missing.getMessage().contains("child[0]") && missing.getMessage().contains(hash));
        var bad = assertThrows(IllegalArgumentException.class, () -> JulcTransactionEvaluator.dijkstraArguments(
                batch("f6"), Set.of(), null, Map.of(hash, PlutusLanguage.PLUTUS_V4)));
        assertTrue(bad.getMessage().contains("parent") && bad.getMessage().contains("Missing required guard datum"));
    }

    @Test
    void dijkstraMissingGuardDatumIdentifiesTheParent() throws Exception {
        var result = createEvaluator(null, 12).evaluateDijkstra(batch("f6"), Set.of());
        assertFalse(result.isSuccessful());
        assertTrue(result.getResponse().contains("parent") && result.getResponse().contains("Missing required guard datum"),
                result.getResponse());
    }

    @Test
    void dijkstraReferenceRequiresTheAdvertisedV4Hash() throws Exception {
        var utxo = dummyUtxo(DUMMY_TX_HASH);
        utxo.setReferenceScriptHash(HexFormat.of().formatHex(V4_SCRIPT.getScriptHash()));
        var tx = HexFormat.of().parseHex("84a50080018002000ed9010281" + guard()
                + "12d9010281825820" + DUMMY_TX_HASH + "00a1" + GUARD_REDEEMER + "f5f6");
        var evaluator = createEvaluator(h -> Optional.of(V4_SCRIPT), 12);
        var result = evaluator.evaluateTx(tx, Set.of(utxo));
        assertTrue(result.isSuccessful(), result.getResponse());
        assertEquals(1, result.getValue().size());
        var mismatch = createEvaluator(h -> Optional.of(alwaysTrueScript), 12).evaluateTx(tx, Set.of(utxo));
        assertFalse(mismatch.isSuccessful());
        assertTrue(mismatch.getResponse().contains("mismatched reference"), mismatch.getResponse());
        utxo.setReferenceScriptHash(null);
        assertFalse(evaluator.evaluateTx(tx, Set.of(utxo)).isSuccessful());
    }

    @Test
    void dijkstraParentWithoutRedeemersStillEstimatesChildren() throws Exception {
        var bytes = HexFormat.of().parseHex("84a400800180020017d901028183a3008001800ed9010281"
                + guard() + GUARD_WITNESSES + "f6a0f5f6");
        var evaluator = createEvaluator(null, 12);
        assertFalse(evaluator.evaluateTx(bytes, Set.of()).isSuccessful());
        var result = evaluator.evaluateDijkstra(bytes, Set.of());
        assertTrue(result.isSuccessful(), result.getResponse());
        assertEquals(1, result.getValue().size());
        assertEquals(OptionalInt.of(0), result.getValue().getFirst().subTransactionIndex());
    }

    @Test
    void dijkstraRejectsLegacyChildAndMissingModel() throws Exception {
        var evaluator = createEvaluator(null, 12);
        var legacy = HexFormat.of().parseHex("84a400800180020017d901028183a3008001800ed9010281"
                + "8201581c" + alwaysTrueHash + "a2" + GUARD_REDEEMER + "07d9010281"
                + alwaysTrueScript.getCborHex() + "f6a0f5f6");
        var result = evaluator.evaluateDijkstra(legacy, Set.of());
        assertFalse(result.isSuccessful());
        assertTrue(result.getResponse().contains("child[0]") && result.getResponse().contains("legacy script context"),
                result.getResponse());
        var mint = mintTx(List.of(), List.of());
        var missing = evaluator.evaluateTx(mint.serialize(), Set.of());
        assertFalse(missing.isSuccessful());
        assertTrue(missing.getResponse().contains("Missing ordered cost model for PlutusV3"), missing.getResponse());
    }

    @Test
    void dijkstraDoesNotLeakModelIntoConway() throws Exception {
        var params = new ProtocolParams();
        params.setMaxTxExMem("14000000");
        params.setMaxTxExSteps("10000000000");
        var evaluator = new JulcTransactionEvaluator(emptyUtxos(), () -> params, null);
        var tx = mintTx(List.of(), List.of()).serialize();
        params.setProtocolMajorVer(11);
        var before = evaluator.evaluateTx(tx, Set.of());
        assertTrue(before.isSuccessful(), before.getResponse());
        params.setProtocolMajorVer(12);
        var costs = new LinkedHashMap<String, List<Long>>();
        costs.put("PlutusV3", Collections.nCopies(369, 1L));
        params.setCostModelsRaw(costs);
        var during = evaluator.evaluateTx(tx, Set.of());
        assertTrue(during.isSuccessful(), during.getResponse());
        assertNotEquals(before.getValue().getFirst().getExUnits(), during.getValue().getFirst().getExUnits());
        params.setProtocolMajorVer(11);
        params.setCostModelsRaw(null);
        var after = evaluator.evaluateTx(tx, Set.of());
        assertTrue(after.isSuccessful(), after.getResponse());
        assertEquals(before.getValue(), after.getValue());
    }

    private JulcTransactionEvaluator createEvaluator(ScriptSupplier scriptSupplier) {
        return createEvaluator(scriptSupplier, null);
    }

    /** @param protocolMajor the protocol parameters' major version; {@code null} for the evaluator's default */
    private JulcTransactionEvaluator createEvaluator(ScriptSupplier scriptSupplier, Integer protocolMajor) {
        var utxoSupplier = emptyUtxos();
        ProtocolParamsSupplier protocolParamsSupplier = () -> {
            var params = new ProtocolParams();
            params.setMaxTxExMem("14000000");
            params.setMaxTxExSteps("10000000000");
            params.setProtocolMajorVer(protocolMajor);
            if (Integer.valueOf(12).equals(protocolMajor)) {
                var raw = new LinkedHashMap<String, List<Long>>();
                raw.put("PlutusV4", Collections.nCopies(369, 1L));
                params.setCostModelsRaw(raw);
            }
            return params;
        };

        return new JulcTransactionEvaluator(
                utxoSupplier, protocolParamsSupplier, scriptSupplier);
    }

    private static UtxoSupplier emptyUtxos() {
        return new UtxoSupplier() {
            @Override
            public List<Utxo> getPage(
                    String address, Integer nrOfItems, Integer page,
                    OrderEnum order) {
                return List.of();
            }

            @Override
            public Optional<Utxo> getTxOutput(
                    String txHash, int outputIndex) {
                return Optional.empty();
            }
        };
    }

    private static String tagInnerSerialisedScript(String outerCborHex) {
        try {
            byte[] outer = HexFormat.of().parseHex(outerCborHex);
            var outerItem = new CborDecoder(new ByteArrayInputStream(outer)).decodeNext();
            byte[] inner = assertInstanceOf(ByteString.class, outerItem).getBytes();

            byte[] tagged = new byte[inner.length + 2];
            tagged[0] = (byte) 0xd8;
            tagged[1] = 0x18;
            System.arraycopy(inner, 0, tagged, 2, inner.length);

            var encoded = new ByteArrayOutputStream();
            new CborEncoder(encoded).encode(new CborBuilder()
                    .add(tagged)
                    .build());
            return HexFormat.of().formatHex(encoded.toByteArray());
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * Build a testnet script enterprise address from a script hash hex.
     */
    private static String buildScriptAddress(String scriptHashHex) {
        byte[] scriptHash = HexFormat.of().parseHex(scriptHashHex);
        var cclAddr = com.bloxbean.cardano.client.address.AddressProvider
                .getEntAddress(
                        com.bloxbean.cardano.client.address.Credential.fromScript(scriptHash),
                        com.bloxbean.cardano.client.common.model.Networks.testnet());
        return cclAddr.toBech32();
    }
}

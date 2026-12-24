package org.julclang.vm.java.cost;

import org.julclang.core.DefaultFun;
import org.julclang.vm.BuiltinSemanticsVariant;
import org.julclang.vm.PlutusLanguage;
import org.julclang.vm.ProtocolFeatureProfile;
import org.julclang.vm.UplcVersion;

import java.util.EnumMap;
import java.util.Map;

import static org.julclang.vm.java.cost.CostFunction.*;

/**
 * Default Plutus cost model parameters for V1, V2, and V3.
 * <p>
 * Values are pinned to the A-E builtin and CEK models in Plutus 1.63.0.0 at
 * {@code f92b7d7d82622a26caf456a6be33859f697e2cfc}, as shipped by
 * cardano-node 11.0.1. The model-C constants form the common base; exact
 * variant deltas and the historical model-A prefix are selected by profile.
 */
public final class DefaultCostModel {

    private DefaultCostModel() {}

    /** Select CEK machine costs from the complete ledger evaluation profile. */
    public static MachineCosts defaultMachineCosts(ProtocolFeatureProfile profile) {
        if (profile.semanticsVariant() == BuiltinSemanticsVariant.A) {
            return defaultMachineCostsA();
        }
        if (profile.target().ledgerLanguage() == PlutusLanguage.PLUTUS_V3
                || profile.availableUplcVersions().contains(UplcVersion.V1_1_0)) {
            return defaultMachineCosts();
        }
        return defaultMachineCostsV1V2();
    }

    /**
     * Select and filter builtin costs using the same profile that controls
     * runtime semantics and builtin availability.
     */
    public static BuiltinCostModel defaultBuiltinCostModel(ProtocolFeatureProfile profile) {
        var variantModel = defaultBuiltinCostModel(profile.semanticsVariant());
        Map<DefaultFun, BuiltinCostModel.CostPair> filtered = new EnumMap<>(DefaultFun.class);
        for (var fun : profile.availableBuiltins()) {
            var cost = variantModel.get(fun);
            if (cost != null) filtered.put(fun, cost);
        }
        var model = new BuiltinCostModel(filtered);
        model.validateCompleteFor(profile);
        return model;
    }

    /** Select the builtin model shipped for a Haskell semantics variant. */
    public static BuiltinCostModel defaultBuiltinCostModel(BuiltinSemanticsVariant variant) {
        return switch (variant) {
            case A -> builtinCostModelA();
            case B -> builtinCostModelB();
            case C -> defaultBuiltinCostModel();
            case D -> builtinCostModelD();
            case E -> builtinCostModelE();
            case F -> batch7(builtinCostModelD());
            case G -> batch7(builtinCostModelE());
        };
    }

    /**
     * Get the default machine costs for the specified Plutus language version.
     * <p>
     * V1/V2 use the same step costs as V3 for the 8 shared step types,
     * with Constr/Case costs set to 0 (those terms are rejected for V1/V2).
     */
    public static MachineCosts defaultMachineCosts(PlutusLanguage language) {
        return switch (language) {
            case PLUTUS_V1, PLUTUS_V2 -> defaultMachineCostsV1V2();
            case PLUTUS_V3, PLUTUS_V4 -> defaultMachineCosts();
        };
    }

    /**
     * Get the default builtin cost model for the specified Plutus language version.
     * <p>
     * Only includes builtins available in the given version.
     */
    public static BuiltinCostModel defaultBuiltinCostModel(PlutusLanguage language) {
        return switch (language) {
            case PLUTUS_V1 -> defaultBuiltinCostModelV1();
            case PLUTUS_V2 -> defaultBuiltinCostModelV2();
            case PLUTUS_V3 -> defaultBuiltinCostModel();
            case PLUTUS_V4 -> defaultBuiltinCostModel(BuiltinSemanticsVariant.G);
        };
    }

    /** V1/V2 machine costs — same as V3 but without Constr/Case. */
    private static MachineCosts defaultMachineCostsV1V2() {
        return new MachineCosts(
                /* startupCpu */ 100,    /* startupMem */ 100,
                /* varCpu */     16000,  /* varMem */     100,
                /* lamCpu */     16000,  /* lamMem */     100,
                /* applyCpu */   16000,  /* applyMem */   100,
                /* forceCpu */   16000,  /* forceMem */   100,
                /* delayCpu */   16000,  /* delayMem */   100,
                /* constCpu */   16000,  /* constMem */   100,
                /* builtinCpu */ 16000,  /* builtinMem */ 100,
                /* constrCpu */  0,      /* constrMem */  0,
                /* caseCpu */    0,      /* caseMem */    0
        );
    }

    /** Pinned {@code cekMachineCostsA.json}; reachable for V1/V2 before PV9. */
    private static MachineCosts defaultMachineCostsA() {
        return new MachineCosts(
                /* startupCpu */ 100,    /* startupMem */ 100,
                /* varCpu */     23000,  /* varMem */     100,
                /* lamCpu */     23000,  /* lamMem */     100,
                /* applyCpu */   23000,  /* applyMem */   100,
                /* forceCpu */   23000,  /* forceMem */   100,
                /* delayCpu */   23000,  /* delayMem */   100,
                /* constCpu */   23000,  /* constMem */   100,
                /* builtinCpu */ 23000,  /* builtinMem */ 100,
                /* constrCpu */  23000,  /* constrMem */  100,
                /* caseCpu */    23000,  /* caseMem */    100
        );
    }

    /**
     * Default builtin cost model (Plutus V1 — 51 builtins, codes 0-50).
     * <p>
     * Uses Conway-era (PostConway) cost values — same as V3 for most builtins,
     * filtered to V1 builtins only. Division builtins use the V2-era cost model
     * (simpler const_above_diagonal with multiplied_sizes inner model) as carried
     * forward in PostConway defaults. This matches Scalus's
     * {@code defaultPlutusV1PostConwayParams()} behavior.
     */
    public static BuiltinCostModel defaultBuiltinCostModelV1() {
        return filterAndOverrideDivision(1);
    }

    /**
     * Default builtin cost model (Plutus V2 — 54 builtins, codes 0-53).
     * <p>
     * Uses Conway-era (PostConway) cost values — same as V3 for most builtins,
     * filtered to V2 builtins only. Division builtins use the V2-era cost model.
     * This matches Scalus's {@code defaultPlutusV2PostConwayParams()} behavior.
     */
    public static BuiltinCostModel defaultBuiltinCostModelV2() {
        return filterAndOverrideDivision(2);
    }

    /**
     * Filter V3 defaults to the given version and override division builtins
     * with V2-era cost values (used for both V1 and V2 PostConway defaults).
     */
    private static BuiltinCostModel filterAndOverrideDivision(int maxVersion) {
        var v3 = builtinCostModelB();
        Map<DefaultFun, BuiltinCostModel.CostPair> costs = new EnumMap<>(DefaultFun.class);
        for (var fun : DefaultFun.values()) {
            if (fun.isAvailableIn(maxVersion)) {
                var costPair = v3.get(fun);
                if (costPair != null) {
                    costs.put(fun, costPair);
                }
            }
        }

        return new BuiltinCostModel(costs);
    }

    /**
     * Pinned reachable prefix of {@code builtinCostModelA.json}. The values are
     * ordered by the first 175 constructors of the Plutus V2 {@code ParamName}
     * enum at f92b7d7d8. That prefix prices every builtin reachable under
     * variant A (V1/V2 before PV9); later enum positions are unavailable.
     */
    private static BuiltinCostModel builtinCostModelA() {
        long[] params = {
                205665, 812, 1, 1, 1000, 571, 0, 1, 1000, 24177, 4, 1, 1000, 32,
                117366, 10475, 4, 23000, 100, 23000, 100, 23000, 100, 23000, 100,
                23000, 100, 23000, 100, 100, 100, 23000, 100, 19537, 32, 175354,
                32, 46417, 4, 221973, 511, 0, 1, 89141, 32, 497525, 14068, 4, 2,
                196500, 453240, 220, 0, 1, 1, 1000, 28662, 4, 2, 245000, 216773,
                62, 1, 1060367, 12586, 1, 208512, 421, 1, 187000, 1000, 52998, 1,
                80436, 32, 43249, 32, 1000, 32, 80556, 1, 57667, 4, 1000, 10,
                197145, 156, 1, 197145, 156, 1, 204924, 473, 1, 208896, 511, 1,
                52467, 32, 64832, 32, 65493, 32, 22558, 32, 16563, 32, 76511, 32,
                196500, 453240, 220, 0, 1, 1, 69522, 11687, 0, 1, 60091, 32,
                196500, 453240, 220, 0, 1, 1, 196500, 453240, 220, 0, 1, 1,
                1159724, 392670, 0, 2, 806990, 30482, 4, 1927926, 82523, 4,
                265318, 0, 4, 0, 85931, 32, 205665, 812, 1, 1, 41182, 32,
                212342, 32, 31220, 32, 32696, 32, 43357, 32, 32247, 32, 38314,
                32, 35190005, 10, 57996947, 18975, 10, 39121781, 32260, 10
        };
        return CostModelParser.parse(
                params, PlutusLanguage.PLUTUS_V2, 7, 0).builtinCostModel();
    }

    /** Pinned {@code builtinCostModelB.json}: model C with legacy division functions. */
    private static BuiltinCostModel builtinCostModelB() {
        var costs = copy(defaultBuiltinCostModel());
        var divCpu = multipliedSizesConstAboveDiagonal();
        var divMem = new SubtractedSizes(0, 1, 1);
        costs.put(DefaultFun.DivideInteger, pair(divCpu, divMem));
        costs.put(DefaultFun.QuotientInteger, pair(divCpu, divMem));
        costs.put(DefaultFun.RemainderInteger, pair(divCpu, divMem));
        costs.put(DefaultFun.ModInteger, pair(divCpu, divMem));
        return new BuiltinCostModel(costs);
    }

    /** Pinned {@code builtinCostModelD.json} for V1/V2 at PV11. */
    private static BuiltinCostModel builtinCostModelD() {
        var costs = copy(defaultBuiltinCostModel());
        var aboveAndBelow = new AboveAndBelowDiagonal(
                85848, new MultipliedSizes(228465, 122));
        var constAbove = multipliedSizesConstAboveDiagonal();
        var subtractedMem = new SubtractedSizes(0, 1, 1);
        // Model D encodes these positions as linear_in_y2. Its minimum field is
        // deliberately ignored at runtime by Plutus, but retaining the exact
        // constructor shape is required for canonical flat-array round trips.
        var linearYMem = new LinearInY2(0, 1, 1);

        costs.put(DefaultFun.DivideInteger, pair(aboveAndBelow, subtractedMem));
        costs.put(DefaultFun.ModInteger, pair(aboveAndBelow, linearYMem));
        costs.put(DefaultFun.QuotientInteger, pair(constAbove, subtractedMem));
        costs.put(DefaultFun.RemainderInteger, pair(constAbove, linearYMem));
        costs.put(DefaultFun.EqualsByteString, pair(
                new LinearOnDiagonal(30623, 28755, 75),
                new ConstantCost(1)));
        return new BuiltinCostModel(costs);
    }

    /** Pinned {@code builtinCostModelE.json} for V3 at PV11. */
    private static BuiltinCostModel builtinCostModelE() {
        var costs = copy(defaultBuiltinCostModel());
        var aboveAndBelow = new AboveAndBelowDiagonal(85848,
                new QuadraticInXAndY(123203, 7305, -900, 1716, 960, 57, 85848));
        var constAbove = new ConstAboveDiagonal(
                85848, 123203, 7305, -900, 1716, 960, 57, 85848);
        costs.put(DefaultFun.DivideInteger, pair(
                aboveAndBelow, new SubtractedSizes(0, 1, 1)));
        costs.put(DefaultFun.QuotientInteger, pair(
                constAbove, new SubtractedSizes(0, 1, 1)));
        costs.put(DefaultFun.RemainderInteger, pair(
                constAbove, new LinearInY(0, 1)));
        costs.put(DefaultFun.ModInteger, pair(
                aboveAndBelow, new LinearInY(0, 1)));
        costs.put(DefaultFun.EqualsByteString, pair(
                new LinearOnDiagonal(30623, 28755, 75),
                new ConstantCost(1)));
        return new BuiltinCostModel(costs);
    }

    private static CostFunction multipliedSizesConstAboveDiagonal() {
        return new ConstAboveDiagonal(85848, 228465, 0, 0, 0, 122, 0, 0);
    }

    private static Map<DefaultFun, BuiltinCostModel.CostPair> copy(BuiltinCostModel model) {
        Map<DefaultFun, BuiltinCostModel.CostPair> costs = new EnumMap<>(DefaultFun.class);
        for (var fun : DefaultFun.values()) {
            var pair = model.get(fun);
            if (pair != null) costs.put(fun, pair);
        }
        return costs;
    }

    /** Default CEK machine step costs (Plutus V3 Conway era). */
    public static MachineCosts defaultMachineCosts() {
        return new MachineCosts(
                /* startupCpu */ 100,    /* startupMem */ 100,
                /* varCpu */     16000,  /* varMem */     100,
                /* lamCpu */     16000,  /* lamMem */     100,
                /* applyCpu */   16000,  /* applyMem */   100,
                /* forceCpu */   16000,  /* forceMem */   100,
                /* delayCpu */   16000,  /* delayMem */   100,
                /* constCpu */   16000,  /* constMem */   100,
                /* builtinCpu */ 16000,  /* builtinMem */ 100,
                /* constrCpu */  16000,  /* constrMem */  100,
                /* caseCpu */    16000,  /* caseMem */    100
        );
    }

    /** Default builtin cost model (Plutus V3 Conway era). */
    public static BuiltinCostModel defaultBuiltinCostModel() {
        Map<DefaultFun, BuiltinCostModel.CostPair> costs = new EnumMap<>(DefaultFun.class);

        // === Integer arithmetic ===
        costs.put(DefaultFun.AddInteger, pair(
                new MaxSize(100788, 420),
                new MaxSize(1, 1)));
        costs.put(DefaultFun.SubtractInteger, pair(
                new MaxSize(100788, 420),
                new MaxSize(1, 1)));
        costs.put(DefaultFun.MultiplyInteger, pair(
                new MultipliedSizes(90434, 519),
                new AddedSizes(0, 1)));
        costs.put(DefaultFun.DivideInteger, pair(
                new ConstAboveDiagonal(85848, 123203, 7305, -900, 1716, 549, 57, 85848),
                new SubtractedSizes(0, 1, 1)));
        costs.put(DefaultFun.QuotientInteger, pair(
                new ConstAboveDiagonal(85848, 123203, 7305, -900, 1716, 549, 57, 85848),
                new SubtractedSizes(0, 1, 1)));
        costs.put(DefaultFun.RemainderInteger, pair(
                new ConstAboveDiagonal(85848, 123203, 7305, -900, 1716, 549, 57, 85848),
                new LinearInY(0, 1)));
        costs.put(DefaultFun.ModInteger, pair(
                new ConstAboveDiagonal(85848, 123203, 7305, -900, 1716, 549, 57, 85848),
                new LinearInY(0, 1)));
        costs.put(DefaultFun.EqualsInteger, pair(
                new MinSize(51775, 558),
                new ConstantCost(1)));
        costs.put(DefaultFun.LessThanInteger, pair(
                new MinSize(44749, 541),
                new ConstantCost(1)));
        costs.put(DefaultFun.LessThanEqualsInteger, pair(
                new MinSize(43285, 552),
                new ConstantCost(1)));

        // === ByteString operations ===
        costs.put(DefaultFun.AppendByteString, pair(
                new AddedSizes(1000, 173),
                new AddedSizes(0, 1)));
        costs.put(DefaultFun.ConsByteString, pair(
                new LinearInY(72010, 178),
                new AddedSizes(0, 1)));
        costs.put(DefaultFun.SliceByteString, pair(
                new LinearInZ(20467, 1),
                new LinearInZ(4, 0)));
        costs.put(DefaultFun.LengthOfByteString, pair(
                new ConstantCost(22100),
                new ConstantCost(10)));
        costs.put(DefaultFun.IndexByteString, pair(
                new ConstantCost(13169),
                new ConstantCost(4)));
        costs.put(DefaultFun.EqualsByteString, pair(
                new LinearOnDiagonal(24548, 29498, 38),
                new ConstantCost(1)));
        costs.put(DefaultFun.LessThanByteString, pair(
                new MinSize(28999, 74),
                new ConstantCost(1)));
        costs.put(DefaultFun.LessThanEqualsByteString, pair(
                new MinSize(28999, 74),
                new ConstantCost(1)));

        // === Crypto ===
        costs.put(DefaultFun.Sha2_256, pair(
                new LinearInX(270652, 22588),
                new ConstantCost(4)));
        costs.put(DefaultFun.Sha3_256, pair(
                new LinearInX(1457325, 64566),
                new ConstantCost(4)));
        costs.put(DefaultFun.Blake2b_256, pair(
                new LinearInX(201305, 8356),
                new ConstantCost(4)));
        costs.put(DefaultFun.VerifyEd25519Signature, pair(
                new LinearInY(53384111, 14333),
                new ConstantCost(10)));

        // === String ===
        costs.put(DefaultFun.AppendString, pair(
                new AddedSizes(1000, 59957),
                new AddedSizes(4, 1)));
        costs.put(DefaultFun.EqualsString, pair(
                new LinearOnDiagonal(39184, 1000, 60594),
                new ConstantCost(1)));
        costs.put(DefaultFun.EncodeUtf8, pair(
                new LinearInX(1000, 42921),
                new LinearInX(4, 2)));
        costs.put(DefaultFun.DecodeUtf8, pair(
                new LinearInX(91189, 769),
                new LinearInX(4, 2)));

        // === Control ===
        costs.put(DefaultFun.IfThenElse, pair(
                new ConstantCost(76049),
                new ConstantCost(1)));
        costs.put(DefaultFun.ChooseUnit, pair(
                new ConstantCost(61462),
                new ConstantCost(4)));
        costs.put(DefaultFun.Trace, pair(
                new ConstantCost(59498),
                new ConstantCost(32)));

        // === Pair ===
        costs.put(DefaultFun.FstPair, pair(
                new ConstantCost(141895),
                new ConstantCost(32)));
        costs.put(DefaultFun.SndPair, pair(
                new ConstantCost(141992),
                new ConstantCost(32)));

        // === List ===
        costs.put(DefaultFun.ChooseList, pair(
                new ConstantCost(132994),
                new ConstantCost(32)));
        costs.put(DefaultFun.MkCons, pair(
                new ConstantCost(72362),
                new ConstantCost(32)));
        costs.put(DefaultFun.HeadList, pair(
                new ConstantCost(83150),
                new ConstantCost(32)));
        costs.put(DefaultFun.TailList, pair(
                new ConstantCost(81663),
                new ConstantCost(32)));
        costs.put(DefaultFun.NullList, pair(
                new ConstantCost(74433),
                new ConstantCost(32)));

        // === Data ===
        costs.put(DefaultFun.ChooseData, pair(
                new ConstantCost(94375),
                new ConstantCost(32)));
        costs.put(DefaultFun.ConstrData, pair(
                new ConstantCost(22151),
                new ConstantCost(32)));
        costs.put(DefaultFun.MapData, pair(
                new ConstantCost(68246),
                new ConstantCost(32)));
        costs.put(DefaultFun.ListData, pair(
                new ConstantCost(33852),
                new ConstantCost(32)));
        costs.put(DefaultFun.IData, pair(
                new ConstantCost(15299),
                new ConstantCost(32)));
        costs.put(DefaultFun.BData, pair(
                new ConstantCost(11183),
                new ConstantCost(32)));
        costs.put(DefaultFun.UnConstrData, pair(
                new ConstantCost(24588),
                new ConstantCost(32)));
        costs.put(DefaultFun.UnMapData, pair(
                new ConstantCost(24623),
                new ConstantCost(32)));
        costs.put(DefaultFun.UnListData, pair(
                new ConstantCost(25933),
                new ConstantCost(32)));
        costs.put(DefaultFun.UnIData, pair(
                new ConstantCost(20744),
                new ConstantCost(32)));
        costs.put(DefaultFun.UnBData, pair(
                new ConstantCost(20142),
                new ConstantCost(32)));
        costs.put(DefaultFun.EqualsData, pair(
                new MinSize(898148, 27279),
                new ConstantCost(1)));
        costs.put(DefaultFun.MkPairData, pair(
                new ConstantCost(11546),
                new ConstantCost(32)));
        costs.put(DefaultFun.MkNilData, pair(
                new ConstantCost(7243),
                new ConstantCost(32)));
        costs.put(DefaultFun.MkNilPairData, pair(
                new ConstantCost(7391),
                new ConstantCost(32)));

        // === V2 ===
        costs.put(DefaultFun.SerialiseData, pair(
                new LinearInX(955506, 213312),
                new LinearInX(0, 2)));
        costs.put(DefaultFun.VerifyEcdsaSecp256k1Signature, pair(
                new ConstantCost(43053543),
                new ConstantCost(10)));
        costs.put(DefaultFun.VerifySchnorrSecp256k1Signature, pair(
                new LinearInY(43574283, 26308),
                new ConstantCost(10)));

        // === V3 BLS12-381 ===
        costs.put(DefaultFun.Bls12_381_G1_add, pair(
                new ConstantCost(962335),
                new ConstantCost(18)));
        costs.put(DefaultFun.Bls12_381_G1_neg, pair(
                new ConstantCost(267929),
                new ConstantCost(18)));
        costs.put(DefaultFun.Bls12_381_G1_scalarMul, pair(
                new LinearInX(76433006, 8868),
                new ConstantCost(18)));
        costs.put(DefaultFun.Bls12_381_G1_equal, pair(
                new ConstantCost(442008),
                new ConstantCost(1)));
        costs.put(DefaultFun.Bls12_381_G1_compress, pair(
                new ConstantCost(2780678),
                new ConstantCost(6)));
        costs.put(DefaultFun.Bls12_381_G1_uncompress, pair(
                new ConstantCost(52948122),
                new ConstantCost(18)));
        costs.put(DefaultFun.Bls12_381_G1_hashToGroup, pair(
                new LinearInX(52538055, 3756),
                new ConstantCost(18)));
        costs.put(DefaultFun.Bls12_381_G2_add, pair(
                new ConstantCost(1995836),
                new ConstantCost(36)));
        costs.put(DefaultFun.Bls12_381_G2_neg, pair(
                new ConstantCost(284546),
                new ConstantCost(36)));
        costs.put(DefaultFun.Bls12_381_G2_scalarMul, pair(
                new LinearInX(158221314, 26549),
                new ConstantCost(36)));
        costs.put(DefaultFun.Bls12_381_G2_equal, pair(
                new ConstantCost(901022),
                new ConstantCost(1)));
        costs.put(DefaultFun.Bls12_381_G2_compress, pair(
                new ConstantCost(3227919),
                new ConstantCost(12)));
        costs.put(DefaultFun.Bls12_381_G2_uncompress, pair(
                new ConstantCost(74698472),
                new ConstantCost(36)));
        costs.put(DefaultFun.Bls12_381_G2_hashToGroup, pair(
                new LinearInX(166917843, 4307),
                new ConstantCost(36)));
        costs.put(DefaultFun.Bls12_381_millerLoop, pair(
                new ConstantCost(254006273),
                new ConstantCost(72)));
        costs.put(DefaultFun.Bls12_381_mulMlResult, pair(
                new ConstantCost(2174038),
                new ConstantCost(72)));
        costs.put(DefaultFun.Bls12_381_finalVerify, pair(
                new ConstantCost(333849714),
                new ConstantCost(1)));

        // === V3 Crypto ===
        costs.put(DefaultFun.Keccak_256, pair(
                new LinearInX(2261318, 64571),
                new ConstantCost(4)));
        costs.put(DefaultFun.Blake2b_224, pair(
                new LinearInX(207616, 8310),
                new ConstantCost(4)));

        // === V3 Integer/ByteString conversions (CIP-121) ===
        costs.put(DefaultFun.IntegerToByteString, pair(
                new QuadraticInZ(1293828, 28716, 63),
                new LiteralInYOrLinearInZ(0, 1)));
        costs.put(DefaultFun.ByteStringToInteger, pair(
                new QuadraticInY(1006041, 43623, 251),
                new LinearInY(0, 1)));

        // === V3 Bitwise logical (CIP-122) ===
        costs.put(DefaultFun.AndByteString, pair(
                new LinearInYAndZ(100181, 726, 719),
                new LinearInMaxYZ(0, 1)));
        costs.put(DefaultFun.OrByteString, pair(
                new LinearInYAndZ(100181, 726, 719),
                new LinearInMaxYZ(0, 1)));
        costs.put(DefaultFun.XorByteString, pair(
                new LinearInYAndZ(100181, 726, 719),
                new LinearInMaxYZ(0, 1)));
        costs.put(DefaultFun.ComplementByteString, pair(
                new LinearInX(107878, 680),
                new LinearInX(0, 1)));
        costs.put(DefaultFun.ReadBit, pair(
                new ConstantCost(95336),
                new ConstantCost(1)));
        costs.put(DefaultFun.WriteBits, pair(
                new LinearInY(281145, 18848),
                new LinearInX(0, 1)));
        costs.put(DefaultFun.ReplicateByte, pair(
                new LinearInX(180194, 159),
                new LinearInX(1, 1)));

        // === V3 Shift/Rotate (CIP-123) ===
        costs.put(DefaultFun.ShiftByteString, pair(
                new LinearInX(158519, 8942),
                new LinearInX(0, 1)));
        costs.put(DefaultFun.RotateByteString, pair(
                new LinearInX(159378, 8813),
                new LinearInX(0, 1)));
        costs.put(DefaultFun.CountSetBits, pair(
                new LinearInX(107490, 3298),
                new ConstantCost(1)));
        costs.put(DefaultFun.FindFirstSetBit, pair(
                new LinearInX(106057, 655),
                new ConstantCost(1)));

        // === V3 RIPEMD-160 (CIP-127) ===
        costs.put(DefaultFun.Ripemd_160, pair(
                new LinearInX(1964219, 24520),
                new ConstantCost(3)));

        // === PV11 Batch 6: modular exponentiation (CIP-109) ===
        costs.put(DefaultFun.ExpModInteger, pair(
                new ExpModCost(607153, 231697, 53144),
                new LinearInZ(0, 1)));

        // === PV11 Batch 6 builtins ===

        // List extensions (CIP-132)
        costs.put(DefaultFun.DropList, pair(
                new LinearInX(116711, 1957),
                new ConstantCost(4)));

        // Base Array operations (CIP-138)
        costs.put(DefaultFun.LengthOfArray, pair(
                new ConstantCost(231883),
                new ConstantCost(10)));
        costs.put(DefaultFun.ListToArray, pair(
                new LinearInX(1000, 24838),
                new LinearInX(7, 1)));
        costs.put(DefaultFun.IndexArray, pair(
                new ConstantCost(232010),
                new ConstantCost(32)));

        // BLS12-381 multi-scalar multiplication (CIP-133)
        costs.put(DefaultFun.Bls12_381_G1_multiScalarMul, pair(
                new LinearInX(321837444, 25087669),
                new ConstantCost(18)));
        costs.put(DefaultFun.Bls12_381_G2_multiScalarMul, pair(
                new LinearInX(617887431, 67302824),
                new ConstantCost(36)));

        // MaryEraValue operations (CIP-153)
        costs.put(DefaultFun.InsertCoin, pair(
                new LinearInU(356924, 18413),
                new LinearInU(45, 21)));
        costs.put(DefaultFun.LookupCoin, pair(
                new LinearInZ(219951, 9444),
                new ConstantCost(1)));
        costs.put(DefaultFun.UnionValue, pair(
                new WithInteractionInXAndY(1000, 172116, 183150, 6),
                new AddedSizes(24, 21)));
        costs.put(DefaultFun.ValueContains, pair(
                new ConstAboveDiagonalLinear(213283, 618401, 1998, 28258),
                new ConstantCost(1)));
        costs.put(DefaultFun.ValueData, pair(
                new LinearInX(1000, 38159),
                new LinearInX(2, 22)));
        costs.put(DefaultFun.UnValueData, pair(
                new QuadraticInX(1000, 95933, 1),
                new LinearInX(1, 11)));
        costs.put(DefaultFun.ScaleValue, pair(
                new LinearInY(1000, 277577),
                new LinearInY(12, 21)));

        // Future/unreleased MultiIndexArray (CIP-156, code 101). Experimental VM
        // support only; absent from PV11 on-chain cost parameters.
        // Estimated costs based on IndexArray.
        costs.put(DefaultFun.MultiIndexArray, pair(
                new ConstantCost(232010),
                new ConstantCost(32)));

        return new BuiltinCostModel(costs);
    }

    // Plutus 59be1926, builtinCostModelD/E.json. F/G reuse D/E with the batch 7 tail.
    private static BuiltinCostModel batch7(BuiltinCostModel base) {
        var costs = copy(base);
        // The PV12 revision also reprices four existing Value builtins.
        costs.put(DefaultFun.InsertCoin, pair(new LinearInU(390841, 30257), new LinearInU(47, 27)));
        costs.put(DefaultFun.UnionValue, pair(new WithInteractionInXAndY(1000, 228052, 228052, 3), new AddedSizes(26, 29)));
        costs.put(DefaultFun.UnValueData, pair(new QuadraticInX(1000, 128595, 1), new LinearInX(14, 18)));
        costs.put(DefaultFun.ScaleValue, pair(new LinearInY(1000, 383231), new LinearInY(14, 29)));
        costs.put(DefaultFun.MultiIndexArray, pair(new QuadraticInY(326163, 12304, 2), new LinearInY(4, 3)));
        costs.put(DefaultFun.AssetCount, pair(new ConstantCost(129043), new ConstantCost(10)));
        costs.put(DefaultFun.Policies, pair(new LinearInX(930912, 13220), new LinearInX(4, 3)));
        costs.put(DefaultFun.KeepPolicies, pair(new MultipliedSizes(335279, 57077), new MultipliedSizes(32, 32)));
        costs.put(DefaultFun.DropPolicies, pair(new MultipliedSizes(345402, 57932), new MultipliedSizes(32, 36)));
        return new BuiltinCostModel(costs);
    }

    private static BuiltinCostModel.CostPair pair(CostFunction cpu, CostFunction mem) {
        return new BuiltinCostModel.CostPair(cpu, mem);
    }
}

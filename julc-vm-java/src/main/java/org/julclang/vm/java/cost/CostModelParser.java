package org.julclang.vm.java.cost;

import org.julclang.core.DefaultFun;
import org.julclang.vm.CostModelSchema;
import org.julclang.vm.LedgerEvaluationTarget;
import org.julclang.vm.ProtocolFeatureRegistry;
import org.julclang.vm.PlutusLanguage;

import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.julclang.vm.java.cost.CostFunction.*;

/**
 * Parses a flat cost model parameter array (as stored on-chain in Cardano protocol parameters)
 * into {@link MachineCosts} and {@link BuiltinCostModel}.
 * <p>
 * Each flat array follows the canonical ordering of its ledger language's
 * {@code PlutusLedgerApi.V<n>.ParamName} enumeration. Supported schemas extend
 * through PV11. PV12 appends the batch 7 names in ADR-079. The historical ordering was verified against Plutus 1.63.0.0 at commit
 * {@code f92b7d7d82622a26caf456a6be33859f697e2cfc}, as shipped by
 * cardano-node 11.0.1.
 *
 * <p>The order is append-only rather than globally alphabetical. In particular,
 * V1, V2, and V3 have different legacy cost-function shapes and different
 * locations for later machine and builtin parameters.</p>
 *
 * <p>For a known language/protocol target, values are tagged against the full
 * pinned {@code ParamName} enumeration for that language. Missing trailing
 * values are replaced with {@link Long#MAX_VALUE}; excess values are ignored.
 * Both cases produce the same non-fatal warnings as Plutus's
 * {@code tagWithParamNames}.</p>
 */
public final class CostModelParser {

    /** A non-fatal warning produced while applying a known cost-model schema. */
    public sealed interface CostModelParseWarning
            permits TooFewParametersWarning, TooManyParametersWarning {
        PlutusLanguage language();

        int protocolMajorVersion();

        int expected();

        int actual();

        String message();
    }

    /**
     * Equivalent to Plutus's {@code CMTooFewParamsWarn}. Missing trailing
     * parameters are represented by {@link Long#MAX_VALUE} in the parsed model.
     */
    public record TooFewParametersWarning(
            PlutusLanguage language,
            int protocolMajorVersion,
            int expected,
            int actual) implements CostModelParseWarning {

        @Override
        public String message() {
            return language + " PV" + protocolMajorVersion
                    + " cost model has too few parameters: expected " + expected
                    + ", got " + actual
                    + "; missing trailing parameters were set to Long.MAX_VALUE";
        }
    }

    /**
     * Equivalent to Plutus's {@code CMTooManyParamsWarn}. Values after the
     * pinned language's final {@code ParamName} are ignored.
     */
    public record TooManyParametersWarning(
            PlutusLanguage language,
            int protocolMajorVersion,
            int expected,
            int actual) implements CostModelParseWarning {

        @Override
        public String message() {
            return language + " PV" + protocolMajorVersion
                    + " cost model has too many parameters: expected " + expected
                    + ", got " + actual
                    + "; excess trailing parameters were ignored";
        }
    }

    /** Result of parsing a flat cost model array, including non-fatal warnings. */
    public record ParsedCostModel(
            MachineCosts machineCosts,
            BuiltinCostModel builtinCostModel,
            List<CostModelParseWarning> warnings) {

        public ParsedCostModel {
            warnings = List.copyOf(warnings);
        }

        public ParsedCostModel(
                MachineCosts machineCosts, BuiltinCostModel builtinCostModel) {
            this(machineCosts, builtinCostModel, List.of());
        }
    }

    /** Plutus V1 before PV11. Retained under the original public name. */
    public static final int V1_PARAM_COUNT = 166;

    /** Plutus V2 before the PV10 Batch 4b append. Retained for compatibility. */
    public static final int V2_PARAM_COUNT = 175;

    /** Plutus V2 at PV10: legacy V2 plus the two Batch 4b conversions. */
    public static final int V2_PV10_PARAM_COUNT = 185;

    /** Plutus V1 at PV11, in V1.ParamName order. */
    public static final int V1_PV11_PARAM_COUNT = 332;

    /** Plutus V2 at PV11, in V2.ParamName order. */
    public static final int V2_PV11_PARAM_COUNT = 332;

    /** Plutus V3 at PV9 (Chang), before the Plomin Batch 5 append. */
    public static final int PV9_PARAM_COUNT = 251;

    /** Active parameter count for PlutusV3 PV10 (post-Plomin). */
    public static final int PV10_PARAM_COUNT = 297;

    /**
     * Expected parameter count for PlutusV3 PV11 (post-Chang+2).
     * <p>
     * Adds 53 params: ExpModInteger (5, moved from defaults-only to array) + the
     * remaining 13 PV11 Batch 6 builtins (48).
     * Canonical ordering from Haskell ParamName.hs.
     */
    public static final int PV11_PARAM_COUNT = 350;

    private CostModelParser() {}

    /**
     * Parse a flat cost model parameter array for the specified Plutus language version.
     * Uses default protocol version 10.0.
     *
     * @param values   the flat cost model array from protocol parameters
     * @param language the Plutus language version
     * @return parsed machine costs and builtin cost model
     * @throws IllegalArgumentException if the target is unsupported
     */
    public static ParsedCostModel parse(long[] values, PlutusLanguage language) {
        return parse(values, language, 10, 0);
    }

    /**
     * Parse a flat cost model parameter array for the specified Plutus language version
     * and protocol version.
     * <p>
     * Currently supported:
     * <ul>
     *   <li>V1 PV5–PV10: 166 params; PV11: 332 params</li>
     *   <li>V2 PV7–PV9: 175 params; PV10: 185 params; PV11: 332 params</li>
     *   <li>V3 PV9: 251 params; PV10: 297 params; PV11: 350 params</li>
     *   <li>PV12 has 351 parameters for V1/V2 and 369 for V3/V4.</li>
     * </ul>
     *
     * @param values               the flat cost model array from protocol parameters
     * @param language             the Plutus language version
     * @param protocolMajorVersion the protocol major version (e.g. 9 for Chang, 10 for Plomin)
     * @param protocolMinorVersion the protocol minor version
     * @return parsed machine costs and builtin cost model
     * @throws IllegalArgumentException if the target is unsupported
     */
    public static ParsedCostModel parse(long[] values, PlutusLanguage language,
                                         int protocolMajorVersion, int protocolMinorVersion) {
        if (protocolMinorVersion < 0) {
            throw new IllegalArgumentException("Protocol minor version must be non-negative");
        }
        return switch (language) {
            case PLUTUS_V1 -> parseV1(values, protocolMajorVersion);
            case PLUTUS_V2 -> parseV2(values, protocolMajorVersion);
            case PLUTUS_V3, PLUTUS_V4 -> parseModern(values, language, protocolMajorVersion);
        };
    }

    /**
     * Return the exact flat-array length for a known language/protocol schema.
     * Unknown targets are not inferred from an array length.
     */
    public static int expectedParameterCount(
            PlutusLanguage language, int protocolMajorVersion) {
        if (protocolMajorVersion == 12) {
            return ProtocolFeatureRegistry.resolve(LedgerEvaluationTarget.pv12(language))
                    .costModelSchema().parameterCount();
        }
        return switch (language) {
            case PLUTUS_V4 -> throw unsupportedSchema(language, protocolMajorVersion);
            case PLUTUS_V1 -> {
                if (protocolMajorVersion >= 5 && protocolMajorVersion <= 10) {
                    yield V1_PARAM_COUNT;
                }
                if (protocolMajorVersion == 11) {
                    yield V1_PV11_PARAM_COUNT;
                }
                throw unsupportedSchema(language, protocolMajorVersion);
            }
            case PLUTUS_V2 -> {
                if (protocolMajorVersion >= 7 && protocolMajorVersion <= 9) {
                    yield V2_PARAM_COUNT;
                }
                if (protocolMajorVersion == 10) {
                    yield V2_PV10_PARAM_COUNT;
                }
                if (protocolMajorVersion == 11) {
                    yield V2_PV11_PARAM_COUNT;
                }
                throw unsupportedSchema(language, protocolMajorVersion);
            }
            case PLUTUS_V3 -> {
                if (protocolMajorVersion == 9) {
                    yield PV9_PARAM_COUNT;
                }
                if (protocolMajorVersion == 10) {
                    yield PV10_PARAM_COUNT;
                }
                if (protocolMajorVersion == 11) {
                    yield PV11_PARAM_COUNT;
                }
                throw unsupportedSchema(language, protocolMajorVersion);
            }
        };
    }

    /** Full pinned {@code ParamName} enum size used by Plutus warning logic. */
    public static int paramNameCount(PlutusLanguage language) {
        return switch (language) {
            case PLUTUS_V1, PLUTUS_V2 -> V1_PV11_PARAM_COUNT;
            case PLUTUS_V3 -> PV11_PARAM_COUNT;
            case PLUTUS_V4 -> CostModelSchema.PLUTUS_V4_PV12.parameterCount();
        };
    }

    private static ParsedCostModel parseV1(long[] values, int protocolMajorVersion) {
        var schema = normalizeSchema(
                values, PlutusLanguage.PLUTUS_V1, protocolMajorVersion);
        values = schema.values();
        Map<DefaultFun, BuiltinCostModel.CostPair> costs = new EnumMap<>(DefaultFun.class);
        int[] cursor = {0};
        LegacySemantics semantics = legacySemantics(protocolMajorVersion);
        CommonMachineCosts machine = parseLegacyCommon(values, cursor, costs, semantics);
        parseV1LegacyTail(values, cursor, costs, semantics);

        // Plutus 1.63 tags every input against the complete 332-name V1 enum,
        // independently of the protocol version that will select semantics.
        parseSerialiseAndSecp(values, cursor, costs);
        long constrCpu = next(values, cursor);
        long constrMem = next(values, cursor);
        long caseCpu = next(values, cursor);
        long caseMem = next(values, cursor);
        parseBlsAndCrypto(values, cursor, costs);
        parseConversions(values, cursor, costs);
        parseBitwise(values, cursor, costs);
        parseBatch6(values, cursor, costs);
        if (protocolMajorVersion == 12) parseBatch7(values, cursor, costs);

        assertConsumed(cursor, values.length, PlutusLanguage.PLUTUS_V1, protocolMajorVersion);
        return parsed(machine, constrCpu, constrMem, caseCpu, caseMem,
                costs, schema.warnings());
    }

    private static ParsedCostModel parseV2(long[] values, int protocolMajorVersion) {
        var schema = normalizeSchema(
                values, PlutusLanguage.PLUTUS_V2, protocolMajorVersion);
        values = schema.values();
        Map<DefaultFun, BuiltinCostModel.CostPair> costs = new EnumMap<>(DefaultFun.class);
        int[] cursor = {0};
        LegacySemantics semantics = legacySemantics(protocolMajorVersion);
        CommonMachineCosts machine = parseLegacyCommon(values, cursor, costs, semantics);
        parseV2LegacyTail(values, cursor, costs, semantics);

        // As for V1, consume the complete pinned enum. Availability remains a
        // separate protocol-profile decision.
        parseConversions(values, cursor, costs);
        long constrCpu = next(values, cursor);
        long constrMem = next(values, cursor);
        long caseCpu = next(values, cursor);
        long caseMem = next(values, cursor);
        parseBlsAndCrypto(values, cursor, costs);
        parseBitwise(values, cursor, costs);
        parseBatch6(values, cursor, costs);
        if (protocolMajorVersion == 12) parseBatch7(values, cursor, costs);

        assertConsumed(cursor, values.length, PlutusLanguage.PLUTUS_V2, protocolMajorVersion);
        return parsed(machine, constrCpu, constrMem, caseCpu, caseMem,
                costs, schema.warnings());
    }

    /**
     * Parse a PlutusV3 flat cost model parameter array into machine costs and builtin cost model.
     * <p>
     * The pinned V3 {@code ParamName} enum contains {@link #PV11_PARAM_COUNT}
     * (350) elements. Shorter arrays are padded with {@link Long#MAX_VALUE};
     * longer arrays are truncated. Both cases produce the same warning class
     * of behavior as Plutus 1.63. Protocol version selects runtime semantics,
     * not how many names the node recognizes.
     *
     * @param values the flat cost model array from protocol parameters
     * @return parsed machine costs and builtin cost model
     * @throws IllegalArgumentException if the target is unsupported
     */
    public static ParsedCostModel parse(long[] values) {
        return parse(values, 10);
    }

    /**
     * Parse a PlutusV3 flat cost model parameter array with protocol major version.
     * <p>
     * Supports the active PV9 (251), PV10 (297), PV11 (350), and PV12 (369) serialization
     * lengths using the target revision’s complete parameter enum.
     *
     * @param values               the flat cost model array from protocol parameters
     * @param protocolMajorVersion the protocol major version
     * @return parsed machine costs and builtin cost model
     * @throws IllegalArgumentException if the target is unsupported
     */
    public static ParsedCostModel parse(long[] values, int protocolMajorVersion) {
        return parseModern(values, PlutusLanguage.PLUTUS_V3, protocolMajorVersion);
    }

    private static ParsedCostModel parseModern(long[] values, PlutusLanguage language, int protocolMajorVersion) {
        var schema = normalizeSchema(
                values, language, protocolMajorVersion);
        values = schema.values();

        // Seed JuLC-only/non-ledger entries. Every Plutus 1.63 ParamName entry
        // below is overwritten, including maxBound padding for absent tails.
        var defaultModel = DefaultCostModel.defaultBuiltinCostModel(
                protocolMajorVersion >= 11
                        ? org.julclang.vm.BuiltinSemanticsVariant.E
                        : org.julclang.vm.BuiltinSemanticsVariant.C);
        Map<DefaultFun, BuiltinCostModel.CostPair> costs = new EnumMap<>(DefaultFun.class);
        for (var fun : DefaultFun.values()) {
            var pair = defaultModel.get(fun);
            if (pair != null) {
                costs.put(fun, pair);
            }
        }

        int[] c = {0}; // mutable cursor

        // === V1/V2 builtins (indices 0–16) ===
        // 0-3: AddInteger — MaxSize(cpu) + MaxSize(mem)
        costs.put(DefaultFun.AddInteger, pair(readMaxSize(values, c), readMaxSize(values, c)));
        // 4-7: AppendByteString — AddedSizes(cpu) + AddedSizes(mem)
        costs.put(DefaultFun.AppendByteString, pair(readAddedSizes(values, c), readAddedSizes(values, c)));
        // 8-11: AppendString — AddedSizes(cpu) + AddedSizes(mem)
        costs.put(DefaultFun.AppendString, pair(readAddedSizes(values, c), readAddedSizes(values, c)));
        // 12-13: BData — Const(cpu) + Const(mem)
        costs.put(DefaultFun.BData, pair(readConst(values, c), readConst(values, c)));
        // 14-16: Blake2b_256 — LinearInX(cpu) + Const(mem)
        costs.put(DefaultFun.Blake2b_256, pair(readLinearInX(values, c), readConst(values, c)));

        // === V1/V2 Machine costs (indices 17–32): 8 step types × 2 ===
        long applyCpu = next(values, c);    long applyMem = next(values, c);
        long builtinCpu = next(values, c);  long builtinMem = next(values, c);
        long constCpu = next(values, c);    long constMem = next(values, c);
        long delayCpu = next(values, c);    long delayMem = next(values, c);
        long forceCpu = next(values, c);    long forceMem = next(values, c);
        long lamCpu = next(values, c);      long lamMem = next(values, c);
        long startupCpu = next(values, c);  long startupMem = next(values, c);
        long varCpu = next(values, c);      long varMem = next(values, c);

        // === V1/V2 builtins continued (indices 33–192) ===
        // 33-34: ChooseData
        costs.put(DefaultFun.ChooseData, pair(readConst(values, c), readConst(values, c)));
        // 35-36: ChooseList
        costs.put(DefaultFun.ChooseList, pair(readConst(values, c), readConst(values, c)));
        // 37-38: ChooseUnit
        costs.put(DefaultFun.ChooseUnit, pair(readConst(values, c), readConst(values, c)));
        // 39-42: ConsByteString — LinearInY(cpu) + AddedSizes(mem)
        costs.put(DefaultFun.ConsByteString, pair(readLinearInY(values, c), readAddedSizes(values, c)));
        // 43-44: ConstrData
        costs.put(DefaultFun.ConstrData, pair(readConst(values, c), readConst(values, c)));
        // 45-48: DecodeUtf8 — LinearInX(cpu) + LinearInX(mem)
        costs.put(DefaultFun.DecodeUtf8, pair(readLinearInX(values, c), readLinearInX(values, c)));
        // 49-59: DivideInteger — the same flat coefficients select a
        // protocol-specific diagonal model shape.
        costs.put(DefaultFun.DivideInteger, pair(
                readDivisionCpu(values, c, protocolMajorVersion, DefaultFun.DivideInteger),
                readSubtractedSizes(values, c)));
        // 60-63: EncodeUtf8 — LinearInX(cpu) + LinearInX(mem)
        costs.put(DefaultFun.EncodeUtf8, pair(readLinearInX(values, c), readLinearInX(values, c)));
        // 64-67: EqualsByteString — LinearOnDiagonal(cpu) + Const(mem)
        costs.put(DefaultFun.EqualsByteString, pair(readLinearOnDiag(values, c), readConst(values, c)));
        // 68-70: EqualsData — MinSize(cpu) + Const(mem)
        costs.put(DefaultFun.EqualsData, pair(readMinSize(values, c), readConst(values, c)));
        // 71-73: EqualsInteger — MinSize(cpu) + Const(mem)
        costs.put(DefaultFun.EqualsInteger, pair(readMinSize(values, c), readConst(values, c)));
        // 74-77: EqualsString — LinearOnDiagonal(cpu) + Const(mem)
        costs.put(DefaultFun.EqualsString, pair(readLinearOnDiag(values, c), readConst(values, c)));
        // 78-79: FstPair
        costs.put(DefaultFun.FstPair, pair(readConst(values, c), readConst(values, c)));
        // 80-81: HeadList
        costs.put(DefaultFun.HeadList, pair(readConst(values, c), readConst(values, c)));
        // 82-83: IData
        costs.put(DefaultFun.IData, pair(readConst(values, c), readConst(values, c)));
        // 84-85: IfThenElse
        costs.put(DefaultFun.IfThenElse, pair(readConst(values, c), readConst(values, c)));
        // 86-87: IndexByteString
        costs.put(DefaultFun.IndexByteString, pair(readConst(values, c), readConst(values, c)));
        // 88-89: LengthOfByteString
        costs.put(DefaultFun.LengthOfByteString, pair(readConst(values, c), readConst(values, c)));
        // 90-92: LessThanByteString — MinSize(cpu) + Const(mem)
        costs.put(DefaultFun.LessThanByteString, pair(readMinSize(values, c), readConst(values, c)));
        // 93-95: LessThanEqualsByteString — MinSize(cpu) + Const(mem)
        costs.put(DefaultFun.LessThanEqualsByteString, pair(readMinSize(values, c), readConst(values, c)));
        // 96-98: LessThanEqualsInteger — MinSize(cpu) + Const(mem)
        costs.put(DefaultFun.LessThanEqualsInteger, pair(readMinSize(values, c), readConst(values, c)));
        // 99-101: LessThanInteger — MinSize(cpu) + Const(mem)
        costs.put(DefaultFun.LessThanInteger, pair(readMinSize(values, c), readConst(values, c)));
        // 102-103: ListData
        costs.put(DefaultFun.ListData, pair(readConst(values, c), readConst(values, c)));
        // 104-105: MapData
        costs.put(DefaultFun.MapData, pair(readConst(values, c), readConst(values, c)));
        // 106-107: MkCons
        costs.put(DefaultFun.MkCons, pair(readConst(values, c), readConst(values, c)));
        // 108-109: MkNilData
        costs.put(DefaultFun.MkNilData, pair(readConst(values, c), readConst(values, c)));
        // 110-111: MkNilPairData
        costs.put(DefaultFun.MkNilPairData, pair(readConst(values, c), readConst(values, c)));
        // 112-113: MkPairData
        costs.put(DefaultFun.MkPairData, pair(readConst(values, c), readConst(values, c)));
        // 114-123: ModInteger — ConstAboveDiagonal(8, cpu) + LinearInY(2, mem)
        costs.put(DefaultFun.ModInteger, pair(
                readDivisionCpu(values, c, protocolMajorVersion, DefaultFun.ModInteger),
                readLinearInY(values, c)));
        // 124-127: MultiplyInteger — MultipliedSizes(cpu) + AddedSizes(mem)
        costs.put(DefaultFun.MultiplyInteger, pair(readMultipliedSizes(values, c), readAddedSizes(values, c)));
        // 128-129: NullList
        costs.put(DefaultFun.NullList, pair(readConst(values, c), readConst(values, c)));
        // 130-140: QuotientInteger — ConstAboveDiagonal(8, cpu) + SubtractedSizes(3, mem)
        costs.put(DefaultFun.QuotientInteger, pair(
                readDivisionCpu(values, c, protocolMajorVersion, DefaultFun.QuotientInteger),
                readSubtractedSizes(values, c)));
        // 141-150: RemainderInteger — ConstAboveDiagonal(8, cpu) + LinearInY(2, mem)
        costs.put(DefaultFun.RemainderInteger, pair(
                readDivisionCpu(values, c, protocolMajorVersion, DefaultFun.RemainderInteger),
                readLinearInY(values, c)));
        // 151-154: SerialiseData — LinearInX(cpu) + LinearInX(mem)
        costs.put(DefaultFun.SerialiseData, pair(readLinearInX(values, c), readLinearInX(values, c)));
        // 155-157: Sha2_256 — LinearInX(cpu) + Const(mem)
        costs.put(DefaultFun.Sha2_256, pair(readLinearInX(values, c), readConst(values, c)));
        // 158-160: Sha3_256 — LinearInX(cpu) + Const(mem)
        costs.put(DefaultFun.Sha3_256, pair(readLinearInX(values, c), readConst(values, c)));
        // 161-164: SliceByteString — LinearInZ(cpu) + LinearInZ(mem)
        costs.put(DefaultFun.SliceByteString, pair(readLinearInZ(values, c), readLinearInZ(values, c)));
        // 165-166: SndPair
        costs.put(DefaultFun.SndPair, pair(readConst(values, c), readConst(values, c)));
        // 167-170: SubtractInteger — MaxSize(cpu) + MaxSize(mem)
        costs.put(DefaultFun.SubtractInteger, pair(readMaxSize(values, c), readMaxSize(values, c)));
        // 171-172: TailList
        costs.put(DefaultFun.TailList, pair(readConst(values, c), readConst(values, c)));
        // 173-174: Trace
        costs.put(DefaultFun.Trace, pair(readConst(values, c), readConst(values, c)));
        // 175-176: UnBData
        costs.put(DefaultFun.UnBData, pair(readConst(values, c), readConst(values, c)));
        // 177-178: UnConstrData
        costs.put(DefaultFun.UnConstrData, pair(readConst(values, c), readConst(values, c)));
        // 179-180: UnIData
        costs.put(DefaultFun.UnIData, pair(readConst(values, c), readConst(values, c)));
        // 181-182: UnListData
        costs.put(DefaultFun.UnListData, pair(readConst(values, c), readConst(values, c)));
        // 183-184: UnMapData
        costs.put(DefaultFun.UnMapData, pair(readConst(values, c), readConst(values, c)));
        // 185-186: VerifyEcdsaSecp256k1Signature — Const(cpu) + Const(mem)
        costs.put(DefaultFun.VerifyEcdsaSecp256k1Signature, pair(readConst(values, c), readConst(values, c)));
        // 187-189: VerifyEd25519Signature — LinearInY(cpu) + Const(mem)
        costs.put(DefaultFun.VerifyEd25519Signature, pair(readLinearInY(values, c), readConst(values, c)));
        // 190-192: VerifySchnorrSecp256k1Signature — LinearInY(cpu) + Const(mem)
        costs.put(DefaultFun.VerifySchnorrSecp256k1Signature, pair(readLinearInY(values, c), readConst(values, c)));

        // === V3 Machine costs (indices 193–196) ===
        long constrCpu = next(values, c);   long constrMem = next(values, c);
        long caseCpu = next(values, c);     long caseMem = next(values, c);

        // === V3 BLS12-381 + crypto + conversions (indices 197–250) ===
        // 197-198: Bls12_381_G1_add
        costs.put(DefaultFun.Bls12_381_G1_add, pair(readConst(values, c), readConst(values, c)));
        // 199-200: Bls12_381_G1_compress
        costs.put(DefaultFun.Bls12_381_G1_compress, pair(readConst(values, c), readConst(values, c)));
        // 201-202: Bls12_381_G1_equal
        costs.put(DefaultFun.Bls12_381_G1_equal, pair(readConst(values, c), readConst(values, c)));
        // 203-205: Bls12_381_G1_hashToGroup — LinearInX(cpu) + Const(mem)
        costs.put(DefaultFun.Bls12_381_G1_hashToGroup, pair(readLinearInX(values, c), readConst(values, c)));
        // 206-207: Bls12_381_G1_neg
        costs.put(DefaultFun.Bls12_381_G1_neg, pair(readConst(values, c), readConst(values, c)));
        // 208-210: Bls12_381_G1_scalarMul — LinearInX(cpu) + Const(mem)
        costs.put(DefaultFun.Bls12_381_G1_scalarMul, pair(readLinearInX(values, c), readConst(values, c)));
        // 211-212: Bls12_381_G1_uncompress
        costs.put(DefaultFun.Bls12_381_G1_uncompress, pair(readConst(values, c), readConst(values, c)));
        // 213-214: Bls12_381_G2_add
        costs.put(DefaultFun.Bls12_381_G2_add, pair(readConst(values, c), readConst(values, c)));
        // 215-216: Bls12_381_G2_compress
        costs.put(DefaultFun.Bls12_381_G2_compress, pair(readConst(values, c), readConst(values, c)));
        // 217-218: Bls12_381_G2_equal
        costs.put(DefaultFun.Bls12_381_G2_equal, pair(readConst(values, c), readConst(values, c)));
        // 219-221: Bls12_381_G2_hashToGroup — LinearInX(cpu) + Const(mem)
        costs.put(DefaultFun.Bls12_381_G2_hashToGroup, pair(readLinearInX(values, c), readConst(values, c)));
        // 222-223: Bls12_381_G2_neg
        costs.put(DefaultFun.Bls12_381_G2_neg, pair(readConst(values, c), readConst(values, c)));
        // 224-226: Bls12_381_G2_scalarMul — LinearInX(cpu) + Const(mem)
        costs.put(DefaultFun.Bls12_381_G2_scalarMul, pair(readLinearInX(values, c), readConst(values, c)));
        // 227-228: Bls12_381_G2_uncompress
        costs.put(DefaultFun.Bls12_381_G2_uncompress, pair(readConst(values, c), readConst(values, c)));
        // 229-230: Bls12_381_finalVerify
        costs.put(DefaultFun.Bls12_381_finalVerify, pair(readConst(values, c), readConst(values, c)));
        // 231-232: Bls12_381_millerLoop
        costs.put(DefaultFun.Bls12_381_millerLoop, pair(readConst(values, c), readConst(values, c)));
        // 233-234: Bls12_381_mulMlResult
        costs.put(DefaultFun.Bls12_381_mulMlResult, pair(readConst(values, c), readConst(values, c)));
        // 235-237: Keccak_256 — LinearInX(cpu) + Const(mem)
        costs.put(DefaultFun.Keccak_256, pair(readLinearInX(values, c), readConst(values, c)));
        // 238-240: Blake2b_224 — LinearInX(cpu) + Const(mem)
        costs.put(DefaultFun.Blake2b_224, pair(readLinearInX(values, c), readConst(values, c)));
        // 241-245: IntegerToByteString — QuadraticInZ(cpu) + LiteralInYOrLinearInZ(mem)
        costs.put(DefaultFun.IntegerToByteString, pair(readQuadraticInZ(values, c), readLiteralInYOrLinearInZ(values, c)));
        // 246-250: ByteStringToInteger — QuadraticInY(cpu) + LinearInY(mem)
        costs.put(DefaultFun.ByteStringToInteger, pair(readQuadraticInY(values, c), readLinearInY(values, c)));

        {
            // === Plomin-appended bitwise parameters (indices 251–296) ===
            // Parsed even below PV10 when supplied early; availability remains
            // controlled by the resolved protocol profile.
            // 251-255: AndByteString — LinearInYAndZ(cpu) + LinearInMaxYZ(mem)
            costs.put(DefaultFun.AndByteString, pair(readLinearInYAndZ(values, c), readLinearInMaxYZ(values, c)));
            // 256-260: OrByteString
            costs.put(DefaultFun.OrByteString, pair(readLinearInYAndZ(values, c), readLinearInMaxYZ(values, c)));
            // 261-265: XorByteString
            costs.put(DefaultFun.XorByteString, pair(readLinearInYAndZ(values, c), readLinearInMaxYZ(values, c)));
            // 266-269: ComplementByteString — LinearInX(cpu) + LinearInX(mem)
            costs.put(DefaultFun.ComplementByteString, pair(readLinearInX(values, c), readLinearInX(values, c)));
            // 270-271: ReadBit
            costs.put(DefaultFun.ReadBit, pair(readConst(values, c), readConst(values, c)));
            // 272-275: WriteBits — LinearInY(cpu) + LinearInX(mem)
            costs.put(DefaultFun.WriteBits, pair(readLinearInY(values, c), readLinearInX(values, c)));
            // 276-279: ReplicateByte — LinearInX(cpu) + LinearInX(mem)
            costs.put(DefaultFun.ReplicateByte, pair(readLinearInX(values, c), readLinearInX(values, c)));
            // 280-283: ShiftByteString — LinearInX(cpu) + LinearInX(mem)
            costs.put(DefaultFun.ShiftByteString, pair(readLinearInX(values, c), readLinearInX(values, c)));
            // 284-287: RotateByteString — LinearInX(cpu) + LinearInX(mem)
            costs.put(DefaultFun.RotateByteString, pair(readLinearInX(values, c), readLinearInX(values, c)));
            // 288-290: CountSetBits — LinearInX(cpu) + Const(mem)
            costs.put(DefaultFun.CountSetBits, pair(readLinearInX(values, c), readConst(values, c)));
            // 291-293: FindFirstSetBit — LinearInX(cpu) + Const(mem)
            costs.put(DefaultFun.FindFirstSetBit, pair(readLinearInX(values, c), readConst(values, c)));
            // 294-296: Ripemd_160 — LinearInX(cpu) + Const(mem)
            costs.put(DefaultFun.Ripemd_160, pair(readLinearInX(values, c), readConst(values, c)));
        }

        if (c[0] != PV10_PARAM_COUNT) {
            throw new IllegalStateException(
                    "V3 parser consumed " + c[0]
                            + " pre-PV11 parameters; expected " + PV10_PARAM_COUNT);
        }

        // === PV11-appended parameters (indices 297–349) ===
        // These names are present in the 1.63 enum for every V3 context. In
        // particular an early 350-value update is retained before the PV11
        // hard fork, while availability remains controlled by the profile.
        {
            // 297-301: ExpModInteger — ExpModCost(cpu) + LinearInZ(mem)
            costs.put(DefaultFun.ExpModInteger, pair(readExpModCost(values, c), readLinearInZ(values, c)));
            // 302-304: DropList — LinearInX(cpu) + Const(mem)
            costs.put(DefaultFun.DropList, pair(readLinearInX(values, c), readConst(values, c)));
            // 305-306: LengthOfArray — Const(cpu) + Const(mem)
            costs.put(DefaultFun.LengthOfArray, pair(readConst(values, c), readConst(values, c)));
            // 307-310: ListToArray — LinearInX(cpu) + LinearInX(mem)
            costs.put(DefaultFun.ListToArray, pair(readLinearInX(values, c), readLinearInX(values, c)));
            // 311-312: IndexArray — Const(cpu) + Const(mem)
            costs.put(DefaultFun.IndexArray, pair(readConst(values, c), readConst(values, c)));
            // 313-315: Bls12_381_G1_multiScalarMul — LinearInX(cpu) + Const(mem)
            costs.put(DefaultFun.Bls12_381_G1_multiScalarMul, pair(readLinearInX(values, c), readConst(values, c)));
            // 316-318: Bls12_381_G2_multiScalarMul — LinearInX(cpu) + Const(mem)
            costs.put(DefaultFun.Bls12_381_G2_multiScalarMul, pair(readLinearInX(values, c), readConst(values, c)));
            // 319-322: InsertCoin — LinearInU(cpu) + LinearInU(mem)
            costs.put(DefaultFun.InsertCoin, pair(readLinearInU(values, c), readLinearInU(values, c)));
            // 323-325: LookupCoin — LinearInZ(cpu) + Const(mem)
            costs.put(DefaultFun.LookupCoin, pair(readLinearInZ(values, c), readConst(values, c)));
            // 326-331: UnionValue — WithInteractionInXAndY(cpu) + AddedSizes(mem)
            costs.put(DefaultFun.UnionValue, pair(readWithInteraction(values, c), readAddedSizes(values, c)));
            // 332-336: ValueContains — ConstAboveDiagLinear(cpu) + Const(mem)
            costs.put(DefaultFun.ValueContains, pair(readConstAboveDiagLinear(values, c), readConst(values, c)));
            // 337-340: ValueData — LinearInX(cpu) + LinearInX(mem)
            costs.put(DefaultFun.ValueData, pair(readLinearInX(values, c), readLinearInX(values, c)));
            // 341-345: UnValueData — QuadraticInX(cpu) + LinearInX(mem)
            costs.put(DefaultFun.UnValueData, pair(readQuadraticInX(values, c), readLinearInX(values, c)));
            // 346-349: ScaleValue — LinearInY(cpu) + LinearInY(mem)
            costs.put(DefaultFun.ScaleValue, pair(readLinearInY(values, c), readLinearInY(values, c)));

            if (protocolMajorVersion == 12) parseBatch7(values, c, costs);
            assertConsumed(c, values.length, language,
                    protocolMajorVersion);
        }

        // Build MachineCosts
        MachineCosts mc = new MachineCosts(
                startupCpu, startupMem,
                varCpu, varMem,
                lamCpu, lamMem,
                applyCpu, applyMem,
                forceCpu, forceMem,
                delayCpu, delayMem,
                constCpu, constMem,
                builtinCpu, builtinMem,
                constrCpu, constrMem,
                caseCpu, caseMem
        );

        return new ParsedCostModel(
                mc, new BuiltinCostModel(costs), schema.warnings());
    }

    // ========== V1/V2 authoritative ParamName readers ==========

    /** The eight CEK step pairs shared by every historical schema. */
    private record CommonMachineCosts(
            long applyCpu, long applyMem,
            long builtinCpu, long builtinMem,
            long constCpu, long constMem,
            long delayCpu, long delayMem,
            long forceCpu, long forceMem,
            long lamCpu, long lamMem,
            long startupCpu, long startupMem,
            long varCpu, long varMem) {

        MachineCosts withConstrAndCase(
                long constrCpu, long constrMem, long caseCpu, long caseMem) {
            return new MachineCosts(
                    startupCpu, startupMem,
                    varCpu, varMem,
                    lamCpu, lamMem,
                    applyCpu, applyMem,
                    forceCpu, forceMem,
                    delayCpu, delayMem,
                    constCpu, constMem,
                    builtinCpu, builtinMem,
                    constrCpu, constrMem,
                    caseCpu, caseMem);
        }
    }

    private enum LegacySemantics { A, B, D }

    private static LegacySemantics legacySemantics(int protocolMajorVersion) {
        if (protocolMajorVersion >= 11) {
            return LegacySemantics.D;
        }
        return protocolMajorVersion >= 9 ? LegacySemantics.B : LegacySemantics.A;
    }

    /**
     * Parse the ParamName prefix shared by V1 and V2 (indices 0–132).
     * Their division-family coefficients describe a multiplied-sizes inner
     * model. Semantics A/B wrap it with {@code const_above_diagonal}; D selects
     * {@code above_and_below_diagonal} for divide/mod while retaining the same
     * flat parameter positions.
     */
    private static CommonMachineCosts parseLegacyCommon(
            long[] values,
            int[] c,
            Map<DefaultFun, BuiltinCostModel.CostPair> costs,
            LegacySemantics semantics) {
        costs.put(DefaultFun.AddInteger,
                pair(readMaxSize(values, c), readMaxSize(values, c)));
        costs.put(DefaultFun.AppendByteString,
                pair(readAddedSizes(values, c), readAddedSizes(values, c)));
        costs.put(DefaultFun.AppendString,
                pair(readAddedSizes(values, c), readAddedSizes(values, c)));
        costs.put(DefaultFun.BData,
                pair(readConst(values, c), readConst(values, c)));
        costs.put(DefaultFun.Blake2b_256,
                pair(readLinearInX(values, c), readConst(values, c)));

        var machine = new CommonMachineCosts(
                next(values, c), next(values, c),
                next(values, c), next(values, c),
                next(values, c), next(values, c),
                next(values, c), next(values, c),
                next(values, c), next(values, c),
                next(values, c), next(values, c),
                next(values, c), next(values, c),
                next(values, c), next(values, c));

        costs.put(DefaultFun.ChooseData,
                pair(readConst(values, c), readConst(values, c)));
        costs.put(DefaultFun.ChooseList,
                pair(readConst(values, c), readConst(values, c)));
        costs.put(DefaultFun.ChooseUnit,
                pair(readConst(values, c), readConst(values, c)));
        costs.put(DefaultFun.ConsByteString,
                pair(readLinearInY(values, c), readAddedSizes(values, c)));
        costs.put(DefaultFun.ConstrData,
                pair(readConst(values, c), readConst(values, c)));
        costs.put(DefaultFun.DecodeUtf8,
                pair(readLinearInX(values, c), readLinearInX(values, c)));
        costs.put(DefaultFun.DivideInteger,
                readLegacyDivision(values, c, semantics, DefaultFun.DivideInteger));
        costs.put(DefaultFun.EncodeUtf8,
                pair(readLinearInX(values, c), readLinearInX(values, c)));
        costs.put(DefaultFun.EqualsByteString,
                pair(readLinearOnDiag(values, c), readConst(values, c)));
        costs.put(DefaultFun.EqualsData,
                pair(readMinSize(values, c), readConst(values, c)));
        costs.put(DefaultFun.EqualsInteger,
                pair(readMinSize(values, c), readConst(values, c)));
        costs.put(DefaultFun.EqualsString,
                pair(readLinearOnDiag(values, c), readConst(values, c)));
        costs.put(DefaultFun.FstPair,
                pair(readConst(values, c), readConst(values, c)));
        costs.put(DefaultFun.HeadList,
                pair(readConst(values, c), readConst(values, c)));
        costs.put(DefaultFun.IData,
                pair(readConst(values, c), readConst(values, c)));
        costs.put(DefaultFun.IfThenElse,
                pair(readConst(values, c), readConst(values, c)));
        costs.put(DefaultFun.IndexByteString,
                pair(readConst(values, c), readConst(values, c)));
        costs.put(DefaultFun.LengthOfByteString,
                pair(readConst(values, c), readConst(values, c)));
        costs.put(DefaultFun.LessThanByteString,
                pair(readMinSize(values, c), readConst(values, c)));
        costs.put(DefaultFun.LessThanEqualsByteString,
                pair(readMinSize(values, c), readConst(values, c)));
        costs.put(DefaultFun.LessThanEqualsInteger,
                pair(readMinSize(values, c), readConst(values, c)));
        costs.put(DefaultFun.LessThanInteger,
                pair(readMinSize(values, c), readConst(values, c)));
        costs.put(DefaultFun.ListData,
                pair(readConst(values, c), readConst(values, c)));
        costs.put(DefaultFun.MapData,
                pair(readConst(values, c), readConst(values, c)));
        costs.put(DefaultFun.MkCons,
                pair(readConst(values, c), readConst(values, c)));
        costs.put(DefaultFun.MkNilData,
                pair(readConst(values, c), readConst(values, c)));
        costs.put(DefaultFun.MkNilPairData,
                pair(readConst(values, c), readConst(values, c)));
        costs.put(DefaultFun.MkPairData,
                pair(readConst(values, c), readConst(values, c)));
        costs.put(DefaultFun.ModInteger,
                readLegacyDivision(values, c, semantics, DefaultFun.ModInteger));
        CostFunction multiplyCpu = semantics == LegacySemantics.A
                ? readAddedSizes(values, c)
                : readMultipliedSizes(values, c);
        costs.put(DefaultFun.MultiplyInteger,
                pair(multiplyCpu, readAddedSizes(values, c)));
        costs.put(DefaultFun.NullList,
                pair(readConst(values, c), readConst(values, c)));
        costs.put(DefaultFun.QuotientInteger,
                readLegacyDivision(values, c, semantics, DefaultFun.QuotientInteger));
        costs.put(DefaultFun.RemainderInteger,
                readLegacyDivision(values, c, semantics, DefaultFun.RemainderInteger));
        return machine;
    }

    /** V1 indices 133–165. */
    private static void parseV1LegacyTail(
            long[] values,
            int[] c,
            Map<DefaultFun, BuiltinCostModel.CostPair> costs,
            LegacySemantics semantics) {
        costs.put(DefaultFun.Sha2_256,
                pair(readLinearInX(values, c), readConst(values, c)));
        costs.put(DefaultFun.Sha3_256,
                pair(readLinearInX(values, c), readConst(values, c)));
        parseSliceThroughUnMap(values, c, costs);
        parseVerifyEd25519(values, c, costs, semantics);
    }

    /** V2 indices 133–174. */
    private static void parseV2LegacyTail(
            long[] values,
            int[] c,
            Map<DefaultFun, BuiltinCostModel.CostPair> costs,
            LegacySemantics semantics) {
        costs.put(DefaultFun.SerialiseData,
                pair(readLinearInX(values, c), readLinearInX(values, c)));
        costs.put(DefaultFun.Sha2_256,
                pair(readLinearInX(values, c), readConst(values, c)));
        costs.put(DefaultFun.Sha3_256,
                pair(readLinearInX(values, c), readConst(values, c)));
        parseSliceThroughUnMap(values, c, costs);
        costs.put(DefaultFun.VerifyEcdsaSecp256k1Signature,
                pair(readConst(values, c), readConst(values, c)));
        parseVerifyEd25519(values, c, costs, semantics);
        costs.put(DefaultFun.VerifySchnorrSecp256k1Signature,
                pair(readLinearInY(values, c), readConst(values, c)));
    }

    private static void parseSliceThroughUnMap(
            long[] values,
            int[] c,
            Map<DefaultFun, BuiltinCostModel.CostPair> costs) {
        costs.put(DefaultFun.SliceByteString,
                pair(readLinearInZ(values, c), readLinearInZ(values, c)));
        costs.put(DefaultFun.SndPair,
                pair(readConst(values, c), readConst(values, c)));
        costs.put(DefaultFun.SubtractInteger,
                pair(readMaxSize(values, c), readMaxSize(values, c)));
        costs.put(DefaultFun.TailList,
                pair(readConst(values, c), readConst(values, c)));
        costs.put(DefaultFun.Trace,
                pair(readConst(values, c), readConst(values, c)));
        costs.put(DefaultFun.UnBData,
                pair(readConst(values, c), readConst(values, c)));
        costs.put(DefaultFun.UnConstrData,
                pair(readConst(values, c), readConst(values, c)));
        costs.put(DefaultFun.UnIData,
                pair(readConst(values, c), readConst(values, c)));
        costs.put(DefaultFun.UnListData,
                pair(readConst(values, c), readConst(values, c)));
        costs.put(DefaultFun.UnMapData,
                pair(readConst(values, c), readConst(values, c)));
    }

    /** V1 indices 166–174; these entries already occur in V2's legacy prefix. */
    private static void parseSerialiseAndSecp(
            long[] values,
            int[] c,
            Map<DefaultFun, BuiltinCostModel.CostPair> costs) {
        costs.put(DefaultFun.SerialiseData,
                pair(readLinearInX(values, c), readLinearInX(values, c)));
        costs.put(DefaultFun.VerifyEcdsaSecp256k1Signature,
                pair(readConst(values, c), readConst(values, c)));
        costs.put(DefaultFun.VerifySchnorrSecp256k1Signature,
                pair(readLinearInY(values, c), readConst(values, c)));
    }

    private static void parseVerifyEd25519(
            long[] values,
            int[] c,
            Map<DefaultFun, BuiltinCostModel.CostPair> costs,
            LegacySemantics semantics) {
        CostFunction cpu = semantics == LegacySemantics.A
                ? readLinearInZ(values, c)
                : readLinearInY(values, c);
        costs.put(DefaultFun.VerifyEd25519Signature,
                pair(cpu, readConst(values, c)));
    }

    /** BLS12-381 and direct hash parameters (44 entries). */
    private static void parseBlsAndCrypto(
            long[] values,
            int[] c,
            Map<DefaultFun, BuiltinCostModel.CostPair> costs) {
        costs.put(DefaultFun.Bls12_381_G1_add,
                pair(readConst(values, c), readConst(values, c)));
        costs.put(DefaultFun.Bls12_381_G1_compress,
                pair(readConst(values, c), readConst(values, c)));
        costs.put(DefaultFun.Bls12_381_G1_equal,
                pair(readConst(values, c), readConst(values, c)));
        costs.put(DefaultFun.Bls12_381_G1_hashToGroup,
                pair(readLinearInX(values, c), readConst(values, c)));
        costs.put(DefaultFun.Bls12_381_G1_neg,
                pair(readConst(values, c), readConst(values, c)));
        costs.put(DefaultFun.Bls12_381_G1_scalarMul,
                pair(readLinearInX(values, c), readConst(values, c)));
        costs.put(DefaultFun.Bls12_381_G1_uncompress,
                pair(readConst(values, c), readConst(values, c)));
        costs.put(DefaultFun.Bls12_381_G2_add,
                pair(readConst(values, c), readConst(values, c)));
        costs.put(DefaultFun.Bls12_381_G2_compress,
                pair(readConst(values, c), readConst(values, c)));
        costs.put(DefaultFun.Bls12_381_G2_equal,
                pair(readConst(values, c), readConst(values, c)));
        costs.put(DefaultFun.Bls12_381_G2_hashToGroup,
                pair(readLinearInX(values, c), readConst(values, c)));
        costs.put(DefaultFun.Bls12_381_G2_neg,
                pair(readConst(values, c), readConst(values, c)));
        costs.put(DefaultFun.Bls12_381_G2_scalarMul,
                pair(readLinearInX(values, c), readConst(values, c)));
        costs.put(DefaultFun.Bls12_381_G2_uncompress,
                pair(readConst(values, c), readConst(values, c)));
        costs.put(DefaultFun.Bls12_381_finalVerify,
                pair(readConst(values, c), readConst(values, c)));
        costs.put(DefaultFun.Bls12_381_millerLoop,
                pair(readConst(values, c), readConst(values, c)));
        costs.put(DefaultFun.Bls12_381_mulMlResult,
                pair(readConst(values, c), readConst(values, c)));
        costs.put(DefaultFun.Keccak_256,
                pair(readLinearInX(values, c), readConst(values, c)));
        costs.put(DefaultFun.Blake2b_224,
                pair(readLinearInX(values, c), readConst(values, c)));
    }

    /** Integer/ByteString conversions (10 entries). */
    private static void parseConversions(
            long[] values,
            int[] c,
            Map<DefaultFun, BuiltinCostModel.CostPair> costs) {
        costs.put(DefaultFun.IntegerToByteString,
                pair(readQuadraticInZ(values, c),
                        readLiteralInYOrLinearInZ(values, c)));
        costs.put(DefaultFun.ByteStringToInteger,
                pair(readQuadraticInY(values, c), readLinearInY(values, c)));
    }

    /** Bitwise, shift/rotate, and RIPEMD parameters (46 entries). */
    private static void parseBitwise(
            long[] values,
            int[] c,
            Map<DefaultFun, BuiltinCostModel.CostPair> costs) {
        costs.put(DefaultFun.AndByteString,
                pair(readLinearInYAndZ(values, c), readLinearInMaxYZ(values, c)));
        costs.put(DefaultFun.OrByteString,
                pair(readLinearInYAndZ(values, c), readLinearInMaxYZ(values, c)));
        costs.put(DefaultFun.XorByteString,
                pair(readLinearInYAndZ(values, c), readLinearInMaxYZ(values, c)));
        costs.put(DefaultFun.ComplementByteString,
                pair(readLinearInX(values, c), readLinearInX(values, c)));
        costs.put(DefaultFun.ReadBit,
                pair(readConst(values, c), readConst(values, c)));
        costs.put(DefaultFun.WriteBits,
                pair(readLinearInY(values, c), readLinearInX(values, c)));
        costs.put(DefaultFun.ReplicateByte,
                pair(readLinearInX(values, c), readLinearInX(values, c)));
        costs.put(DefaultFun.ShiftByteString,
                pair(readLinearInX(values, c), readLinearInX(values, c)));
        costs.put(DefaultFun.RotateByteString,
                pair(readLinearInX(values, c), readLinearInX(values, c)));
        costs.put(DefaultFun.CountSetBits,
                pair(readLinearInX(values, c), readConst(values, c)));
        costs.put(DefaultFun.FindFirstSetBit,
                pair(readLinearInX(values, c), readConst(values, c)));
        costs.put(DefaultFun.Ripemd_160,
                pair(readLinearInX(values, c), readConst(values, c)));
    }

    // V1–V4 ParamName order differs from FLAT tag order (AssetCount precedes Policies).
    private static void parseBatch7(long[] v, int[] c, Map<DefaultFun, BuiltinCostModel.CostPair> costs) {
        costs.put(DefaultFun.MultiIndexArray, pair(readQuadraticInY(v, c), readLinearInY(v, c)));
        costs.put(DefaultFun.AssetCount, pair(readConst(v, c), readConst(v, c)));
        costs.put(DefaultFun.Policies, pair(readLinearInX(v, c), readLinearInX(v, c)));
        costs.put(DefaultFun.KeepPolicies, pair(readMultipliedSizes(v, c), readMultipliedSizes(v, c)));
        costs.put(DefaultFun.DropPolicies, pair(readMultipliedSizes(v, c), readMultipliedSizes(v, c)));
    }

    private static void writeBatch7(long[] v, int[] c, BuiltinCostModel model) {
        writeParams(v, c, model.get(DefaultFun.MultiIndexArray));
        writeParams(v, c, model.get(DefaultFun.AssetCount));
        writeParams(v, c, model.get(DefaultFun.Policies));
        writeParams(v, c, model.get(DefaultFun.KeepPolicies));
        writeParams(v, c, model.get(DefaultFun.DropPolicies));
    }

    /** PV11 Batch 6 parameters (53 entries). */
    private static void parseBatch6(
            long[] values,
            int[] c,
            Map<DefaultFun, BuiltinCostModel.CostPair> costs) {
        costs.put(DefaultFun.ExpModInteger,
                pair(readExpModCost(values, c), readLinearInZ(values, c)));
        costs.put(DefaultFun.DropList,
                pair(readLinearInX(values, c), readConst(values, c)));
        costs.put(DefaultFun.LengthOfArray,
                pair(readConst(values, c), readConst(values, c)));
        costs.put(DefaultFun.ListToArray,
                pair(readLinearInX(values, c), readLinearInX(values, c)));
        costs.put(DefaultFun.IndexArray,
                pair(readConst(values, c), readConst(values, c)));
        costs.put(DefaultFun.Bls12_381_G1_multiScalarMul,
                pair(readLinearInX(values, c), readConst(values, c)));
        costs.put(DefaultFun.Bls12_381_G2_multiScalarMul,
                pair(readLinearInX(values, c), readConst(values, c)));
        costs.put(DefaultFun.InsertCoin,
                pair(readLinearInU(values, c), readLinearInU(values, c)));
        costs.put(DefaultFun.LookupCoin,
                pair(readLinearInZ(values, c), readConst(values, c)));
        costs.put(DefaultFun.UnionValue,
                pair(readWithInteraction(values, c), readAddedSizes(values, c)));
        costs.put(DefaultFun.ValueContains,
                pair(readConstAboveDiagLinear(values, c), readConst(values, c)));
        costs.put(DefaultFun.ValueData,
                pair(readLinearInX(values, c), readLinearInX(values, c)));
        costs.put(DefaultFun.UnValueData,
                pair(readQuadraticInX(values, c), readLinearInX(values, c)));
        costs.put(DefaultFun.ScaleValue,
                pair(readLinearInY(values, c), readLinearInY(values, c)));
    }

    private static BuiltinCostModel.CostPair readLegacyDivision(
            long[] values,
            int[] c,
            LegacySemantics semantics,
            DefaultFun builtin) {
        long constant = next(values, c);
        long intercept = next(values, c);
        long slope = next(values, c);
        CostFunction cpu;
        if (semantics == LegacySemantics.D
                && (builtin == DefaultFun.DivideInteger
                || builtin == DefaultFun.ModInteger)) {
            cpu = new AboveAndBelowDiagonal(
                    constant, new MultipliedSizes(intercept, slope));
        } else {
            // Reuse the polynomial representation with only c00 and c11
            // active. Long.MIN_VALUE disables its newer minimum clamp.
            cpu = new ConstAboveDiagonal(
                    constant, intercept, 0, 0, 0, slope, 0, Long.MIN_VALUE);
        }

        long memoryIntercept = next(values, c);
        long memoryMinimum = next(values, c);
        long memorySlope = next(values, c);
        CostFunction memory;
        if (semantics == LegacySemantics.D
                && (builtin == DefaultFun.ModInteger
                || builtin == DefaultFun.RemainderInteger)) {
            memory = new LinearInY2(
                    memoryIntercept, memorySlope, memoryMinimum);
        } else {
            memory = new SubtractedSizes(
                    memoryIntercept, memorySlope, memoryMinimum);
        }
        return pair(cpu, memory);
    }

    private static ParsedCostModel parsed(
            CommonMachineCosts common,
            long constrCpu,
            long constrMem,
            long caseCpu,
            long caseMem,
            Map<DefaultFun, BuiltinCostModel.CostPair> costs,
            List<CostModelParseWarning> warnings) {
        return new ParsedCostModel(
                common.withConstrAndCase(constrCpu, constrMem, caseCpu, caseMem),
                new BuiltinCostModel(costs),
                warnings);
    }

    private record NormalizedSchema(
            long[] values, List<CostModelParseWarning> warnings) {
    }

    private static NormalizedSchema normalizeSchema(
            long[] values, PlutusLanguage language, int protocolMajorVersion) {
        Objects.requireNonNull(values, "Cost model parameters must not be null");
        // Validate that the requested language/protocol target itself is known.
        int active = expectedParameterCount(language, protocolMajorVersion);
        int expected = protocolMajorVersion == 12 ? active : paramNameCount(language);
        if (values.length > expected) {
            int actual = values.length;
            return new NormalizedSchema(
                    Arrays.copyOf(values, expected),
                    List.of(new TooManyParametersWarning(
                            language, protocolMajorVersion, expected, actual)));
        }
        if (values.length == expected) {
            return new NormalizedSchema(values, List.of());
        }

        int actual = values.length;
        long[] padded = Arrays.copyOf(values, expected);
        Arrays.fill(padded, actual, expected, Long.MAX_VALUE);
        return new NormalizedSchema(
                padded,
                List.of(new TooFewParametersWarning(
                        language, protocolMajorVersion, expected, actual)));
    }

    private static void assertConsumed(
            int[] cursor,
            int expected,
            PlutusLanguage language,
            int protocolMajorVersion) {
        if (cursor[0] != expected) {
            throw new IllegalStateException(
                    language + " PV" + protocolMajorVersion + " parser consumed "
                            + cursor[0] + " parameters; schema contains " + expected);
        }
    }

    private static IllegalArgumentException unsupportedSchema(
            PlutusLanguage language, int protocolMajorVersion) {
        return new IllegalArgumentException(
                "Unsupported cost-model schema for " + language + " at protocol version "
                        + protocolMajorVersion
                        + "; parser supports schemas through PV12");
    }

    // ========== V1/V2 authoritative ParamName writers ==========

    /**
     * Serialize a parsed/configured model in the exact ParamName order for its
     * ledger language and protocol version. This overload is the round-trip
     * counterpart to {@link #parse(long[], PlutusLanguage, int, int)}.
     */
    public static long[] toFlatArray(
            MachineCosts mc,
            BuiltinCostModel bcm,
            PlutusLanguage language,
            int protocolMajorVersion) {
        if (language == PlutusLanguage.PLUTUS_V3 || language == PlutusLanguage.PLUTUS_V4) {
            expectedParameterCount(language, protocolMajorVersion);
            return toFlatArray(mc, bcm, protocolMajorVersion);
        }

        long[] values = new long[expectedParameterCount(language, protocolMajorVersion)];
        int[] c = {0};
        writeLegacyCommon(values, c, mc, bcm);

        if (language == PlutusLanguage.PLUTUS_V1) {
            writeV1LegacyTail(values, c, bcm);
            if (protocolMajorVersion >= 11) {
                writeSerialiseAndSecp(values, c, bcm);
                writeConstrAndCase(values, c, mc);
                writeBlsAndCrypto(values, c, bcm);
                writeConversions(values, c, bcm);
                writeBitwise(values, c, bcm);
                writeBatch6(values, c, bcm);
            }
        } else {
            writeV2LegacyTail(values, c, bcm);
            if (protocolMajorVersion >= 10) {
                writeConversions(values, c, bcm);
            }
            if (protocolMajorVersion >= 11) {
                writeConstrAndCase(values, c, mc);
                writeBlsAndCrypto(values, c, bcm);
                writeBitwise(values, c, bcm);
                writeBatch6(values, c, bcm);
            }
        }

        if (protocolMajorVersion == 12) writeBatch7(values, c, bcm);
        assertConsumed(c, values.length, language, protocolMajorVersion);
        return values;
    }

    private static void writeLegacyCommon(
            long[] values,
            int[] c,
            MachineCosts mc,
            BuiltinCostModel bcm) {
        writeParams(values, c, bcm.get(DefaultFun.AddInteger));
        writeParams(values, c, bcm.get(DefaultFun.AppendByteString));
        writeParams(values, c, bcm.get(DefaultFun.AppendString));
        writeParams(values, c, bcm.get(DefaultFun.BData));
        writeParams(values, c, bcm.get(DefaultFun.Blake2b_256));
        writeCommonMachine(values, c, mc);
        writeParams(values, c, bcm.get(DefaultFun.ChooseData));
        writeParams(values, c, bcm.get(DefaultFun.ChooseList));
        writeParams(values, c, bcm.get(DefaultFun.ChooseUnit));
        writeParams(values, c, bcm.get(DefaultFun.ConsByteString));
        writeParams(values, c, bcm.get(DefaultFun.ConstrData));
        writeParams(values, c, bcm.get(DefaultFun.DecodeUtf8));
        writeLegacyDivision(values, c, bcm.get(DefaultFun.DivideInteger));
        writeParams(values, c, bcm.get(DefaultFun.EncodeUtf8));
        writeParams(values, c, bcm.get(DefaultFun.EqualsByteString));
        writeParams(values, c, bcm.get(DefaultFun.EqualsData));
        writeParams(values, c, bcm.get(DefaultFun.EqualsInteger));
        writeParams(values, c, bcm.get(DefaultFun.EqualsString));
        writeParams(values, c, bcm.get(DefaultFun.FstPair));
        writeParams(values, c, bcm.get(DefaultFun.HeadList));
        writeParams(values, c, bcm.get(DefaultFun.IData));
        writeParams(values, c, bcm.get(DefaultFun.IfThenElse));
        writeParams(values, c, bcm.get(DefaultFun.IndexByteString));
        writeParams(values, c, bcm.get(DefaultFun.LengthOfByteString));
        writeParams(values, c, bcm.get(DefaultFun.LessThanByteString));
        writeParams(values, c, bcm.get(DefaultFun.LessThanEqualsByteString));
        writeParams(values, c, bcm.get(DefaultFun.LessThanEqualsInteger));
        writeParams(values, c, bcm.get(DefaultFun.LessThanInteger));
        writeParams(values, c, bcm.get(DefaultFun.ListData));
        writeParams(values, c, bcm.get(DefaultFun.MapData));
        writeParams(values, c, bcm.get(DefaultFun.MkCons));
        writeParams(values, c, bcm.get(DefaultFun.MkNilData));
        writeParams(values, c, bcm.get(DefaultFun.MkNilPairData));
        writeParams(values, c, bcm.get(DefaultFun.MkPairData));
        writeLegacyDivision(values, c, bcm.get(DefaultFun.ModInteger));
        writeParams(values, c, bcm.get(DefaultFun.MultiplyInteger));
        writeParams(values, c, bcm.get(DefaultFun.NullList));
        writeLegacyDivision(values, c, bcm.get(DefaultFun.QuotientInteger));
        writeLegacyDivision(values, c, bcm.get(DefaultFun.RemainderInteger));
    }

    private static void writeV1LegacyTail(
            long[] values, int[] c, BuiltinCostModel bcm) {
        writeParams(values, c, bcm.get(DefaultFun.Sha2_256));
        writeParams(values, c, bcm.get(DefaultFun.Sha3_256));
        writeSliceThroughUnMap(values, c, bcm);
        writeParams(values, c, bcm.get(DefaultFun.VerifyEd25519Signature));
    }

    private static void writeV2LegacyTail(
            long[] values, int[] c, BuiltinCostModel bcm) {
        writeParams(values, c, bcm.get(DefaultFun.SerialiseData));
        writeParams(values, c, bcm.get(DefaultFun.Sha2_256));
        writeParams(values, c, bcm.get(DefaultFun.Sha3_256));
        writeSliceThroughUnMap(values, c, bcm);
        writeParams(values, c, bcm.get(DefaultFun.VerifyEcdsaSecp256k1Signature));
        writeParams(values, c, bcm.get(DefaultFun.VerifyEd25519Signature));
        writeParams(values, c, bcm.get(DefaultFun.VerifySchnorrSecp256k1Signature));
    }

    private static void writeSliceThroughUnMap(
            long[] values, int[] c, BuiltinCostModel bcm) {
        writeParams(values, c, bcm.get(DefaultFun.SliceByteString));
        writeParams(values, c, bcm.get(DefaultFun.SndPair));
        writeParams(values, c, bcm.get(DefaultFun.SubtractInteger));
        writeParams(values, c, bcm.get(DefaultFun.TailList));
        writeParams(values, c, bcm.get(DefaultFun.Trace));
        writeParams(values, c, bcm.get(DefaultFun.UnBData));
        writeParams(values, c, bcm.get(DefaultFun.UnConstrData));
        writeParams(values, c, bcm.get(DefaultFun.UnIData));
        writeParams(values, c, bcm.get(DefaultFun.UnListData));
        writeParams(values, c, bcm.get(DefaultFun.UnMapData));
    }

    private static void writeSerialiseAndSecp(
            long[] values, int[] c, BuiltinCostModel bcm) {
        writeParams(values, c, bcm.get(DefaultFun.SerialiseData));
        writeParams(values, c, bcm.get(DefaultFun.VerifyEcdsaSecp256k1Signature));
        writeParams(values, c, bcm.get(DefaultFun.VerifySchnorrSecp256k1Signature));
    }

    private static void writeBlsAndCrypto(
            long[] values, int[] c, BuiltinCostModel bcm) {
        writeParams(values, c, bcm.get(DefaultFun.Bls12_381_G1_add));
        writeParams(values, c, bcm.get(DefaultFun.Bls12_381_G1_compress));
        writeParams(values, c, bcm.get(DefaultFun.Bls12_381_G1_equal));
        writeParams(values, c, bcm.get(DefaultFun.Bls12_381_G1_hashToGroup));
        writeParams(values, c, bcm.get(DefaultFun.Bls12_381_G1_neg));
        writeParams(values, c, bcm.get(DefaultFun.Bls12_381_G1_scalarMul));
        writeParams(values, c, bcm.get(DefaultFun.Bls12_381_G1_uncompress));
        writeParams(values, c, bcm.get(DefaultFun.Bls12_381_G2_add));
        writeParams(values, c, bcm.get(DefaultFun.Bls12_381_G2_compress));
        writeParams(values, c, bcm.get(DefaultFun.Bls12_381_G2_equal));
        writeParams(values, c, bcm.get(DefaultFun.Bls12_381_G2_hashToGroup));
        writeParams(values, c, bcm.get(DefaultFun.Bls12_381_G2_neg));
        writeParams(values, c, bcm.get(DefaultFun.Bls12_381_G2_scalarMul));
        writeParams(values, c, bcm.get(DefaultFun.Bls12_381_G2_uncompress));
        writeParams(values, c, bcm.get(DefaultFun.Bls12_381_finalVerify));
        writeParams(values, c, bcm.get(DefaultFun.Bls12_381_millerLoop));
        writeParams(values, c, bcm.get(DefaultFun.Bls12_381_mulMlResult));
        writeParams(values, c, bcm.get(DefaultFun.Keccak_256));
        writeParams(values, c, bcm.get(DefaultFun.Blake2b_224));
    }

    private static void writeConversions(
            long[] values, int[] c, BuiltinCostModel bcm) {
        writeParams(values, c, bcm.get(DefaultFun.IntegerToByteString));
        writeParams(values, c, bcm.get(DefaultFun.ByteStringToInteger));
    }

    private static void writeBitwise(
            long[] values, int[] c, BuiltinCostModel bcm) {
        writeParams(values, c, bcm.get(DefaultFun.AndByteString));
        writeParams(values, c, bcm.get(DefaultFun.OrByteString));
        writeParams(values, c, bcm.get(DefaultFun.XorByteString));
        writeParams(values, c, bcm.get(DefaultFun.ComplementByteString));
        writeParams(values, c, bcm.get(DefaultFun.ReadBit));
        writeParams(values, c, bcm.get(DefaultFun.WriteBits));
        writeParams(values, c, bcm.get(DefaultFun.ReplicateByte));
        writeParams(values, c, bcm.get(DefaultFun.ShiftByteString));
        writeParams(values, c, bcm.get(DefaultFun.RotateByteString));
        writeParams(values, c, bcm.get(DefaultFun.CountSetBits));
        writeParams(values, c, bcm.get(DefaultFun.FindFirstSetBit));
        writeParams(values, c, bcm.get(DefaultFun.Ripemd_160));
    }

    private static void writeBatch6(
            long[] values, int[] c, BuiltinCostModel bcm) {
        writeParams(values, c, bcm.get(DefaultFun.ExpModInteger));
        writeParams(values, c, bcm.get(DefaultFun.DropList));
        writeParams(values, c, bcm.get(DefaultFun.LengthOfArray));
        writeParams(values, c, bcm.get(DefaultFun.ListToArray));
        writeParams(values, c, bcm.get(DefaultFun.IndexArray));
        writeParams(values, c, bcm.get(DefaultFun.Bls12_381_G1_multiScalarMul));
        writeParams(values, c, bcm.get(DefaultFun.Bls12_381_G2_multiScalarMul));
        writeParams(values, c, bcm.get(DefaultFun.InsertCoin));
        writeParams(values, c, bcm.get(DefaultFun.LookupCoin));
        writeParams(values, c, bcm.get(DefaultFun.UnionValue));
        writeParams(values, c, bcm.get(DefaultFun.ValueContains));
        writeParams(values, c, bcm.get(DefaultFun.ValueData));
        writeParams(values, c, bcm.get(DefaultFun.UnValueData));
        writeParams(values, c, bcm.get(DefaultFun.ScaleValue));
    }

    private static void writeCommonMachine(
            long[] values, int[] c, MachineCosts mc) {
        values[c[0]++] = mc.applyCpu();
        values[c[0]++] = mc.applyMem();
        values[c[0]++] = mc.builtinCpu();
        values[c[0]++] = mc.builtinMem();
        values[c[0]++] = mc.constCpu();
        values[c[0]++] = mc.constMem();
        values[c[0]++] = mc.delayCpu();
        values[c[0]++] = mc.delayMem();
        values[c[0]++] = mc.forceCpu();
        values[c[0]++] = mc.forceMem();
        values[c[0]++] = mc.lamCpu();
        values[c[0]++] = mc.lamMem();
        values[c[0]++] = mc.startupCpu();
        values[c[0]++] = mc.startupMem();
        values[c[0]++] = mc.varCpu();
        values[c[0]++] = mc.varMem();
    }

    private static void writeConstrAndCase(
            long[] values, int[] c, MachineCosts mc) {
        values[c[0]++] = mc.constrCpu();
        values[c[0]++] = mc.constrMem();
        values[c[0]++] = mc.caseCpu();
        values[c[0]++] = mc.caseMem();
    }

    private static void writeLegacyDivision(
            long[] values, int[] c, BuiltinCostModel.CostPair pair) {
        if (pair.cpu() instanceof ConstAboveDiagonal cpu) {
            if (cpu.c01() != 0 || cpu.c02() != 0
                    || cpu.c10() != 0 || cpu.c20() != 0) {
                throw new IllegalArgumentException(
                        "V1/V2 division schema can encode only multiplied_sizes inner models");
            }
            values[c[0]++] = cpu.constant();
            values[c[0]++] = cpu.c00();
            values[c[0]++] = cpu.c11();
        } else if (pair.cpu() instanceof AboveAndBelowDiagonal cpu) {
            if (!(cpu.model() instanceof MultipliedSizes model)) {
                throw new IllegalArgumentException(
                        "V1/V2 division schema requires a multiplied_sizes inner model");
            }
            values[c[0]++] = cpu.constant();
            values[c[0]++] = model.intercept();
            values[c[0]++] = model.slope();
        } else {
            throw new IllegalArgumentException(
                    "V1/V2 division CPU must use a legacy diagonal model");
        }

        if (pair.mem() instanceof SubtractedSizes mem) {
            values[c[0]++] = mem.intercept();
            values[c[0]++] = mem.minimum();
            values[c[0]++] = mem.slope();
        } else if (pair.mem() instanceof LinearInY2 mem) {
            values[c[0]++] = mem.intercept();
            values[c[0]++] = mem.minimum();
            values[c[0]++] = mem.slope();
        } else {
            throw new IllegalArgumentException(
                    "V1/V2 division memory must use subtracted_sizes or linear_in_y2");
        }
    }

    /**
     * Build a flat cost model parameter array from the default cost model (PV10).
     * Useful for testing round-trip parsing.
     *
     * @return the flat array in canonical PV10 order (297 elements)
     */
    public static long[] defaultToFlatArray() {
        return defaultToFlatArray(10);
    }

    /**
     * Build a flat cost model parameter array from the default cost model
     * for the specified protocol version.
     *
     * @param protocolMajorVersion the protocol major version (9, 10, or 11)
     * @return the flat array (251 elements for PV9, 297 for PV10, 350 for PV11, 369 for PV12)
     */
    public static long[] defaultToFlatArray(int protocolMajorVersion) {
        MachineCosts mc = DefaultCostModel.defaultMachineCosts();
        BuiltinCostModel bcm = DefaultCostModel.defaultBuiltinCostModel(
                protocolMajorVersion >= 11
                        ? org.julclang.vm.BuiltinSemanticsVariant.E
                        : org.julclang.vm.BuiltinSemanticsVariant.C);
        return toFlatArray(mc, bcm, protocolMajorVersion);
    }

    /**
     * Build a flat cost model parameter array from the given cost model (PV10).
     *
     * @return the flat array in canonical PV10 order (297 elements)
     */
    public static long[] toFlatArray(MachineCosts mc, BuiltinCostModel bcm) {
        return toFlatArray(mc, bcm, 10);
    }

    /**
     * Build a flat cost model parameter array from the given cost model.
     *
     * @param protocolMajorVersion the protocol major version
     * @return the flat array (251 elements for PV9, 297 for PV10, 350 for PV11, 369 for PV12)
     */
    public static long[] toFlatArray(MachineCosts mc, BuiltinCostModel bcm, int protocolMajorVersion) {
        int paramCount = expectedParameterCount(
                PlutusLanguage.PLUTUS_V3, protocolMajorVersion);
        long[] values = new long[paramCount];
        int[] c = {0};

        // V1/V2 builtins
        writeParams(values, c, bcm.get(DefaultFun.AddInteger));
        writeParams(values, c, bcm.get(DefaultFun.AppendByteString));
        writeParams(values, c, bcm.get(DefaultFun.AppendString));
        writeParams(values, c, bcm.get(DefaultFun.BData));
        writeParams(values, c, bcm.get(DefaultFun.Blake2b_256));

        // V1/V2 Machine costs (alphabetical: apply, builtin, const, delay, force, lam, startup, var)
        values[c[0]++] = mc.applyCpu();    values[c[0]++] = mc.applyMem();
        values[c[0]++] = mc.builtinCpu();  values[c[0]++] = mc.builtinMem();
        values[c[0]++] = mc.constCpu();    values[c[0]++] = mc.constMem();
        values[c[0]++] = mc.delayCpu();    values[c[0]++] = mc.delayMem();
        values[c[0]++] = mc.forceCpu();    values[c[0]++] = mc.forceMem();
        values[c[0]++] = mc.lamCpu();      values[c[0]++] = mc.lamMem();
        values[c[0]++] = mc.startupCpu();  values[c[0]++] = mc.startupMem();
        values[c[0]++] = mc.varCpu();      values[c[0]++] = mc.varMem();

        // V1/V2 builtins continued
        writeParams(values, c, bcm.get(DefaultFun.ChooseData));
        writeParams(values, c, bcm.get(DefaultFun.ChooseList));
        writeParams(values, c, bcm.get(DefaultFun.ChooseUnit));
        writeParams(values, c, bcm.get(DefaultFun.ConsByteString));
        writeParams(values, c, bcm.get(DefaultFun.ConstrData));
        writeParams(values, c, bcm.get(DefaultFun.DecodeUtf8));
        writeDivisionParams(values, c, bcm.get(DefaultFun.DivideInteger), true);
        writeParams(values, c, bcm.get(DefaultFun.EncodeUtf8));
        writeParams(values, c, bcm.get(DefaultFun.EqualsByteString));
        writeParams(values, c, bcm.get(DefaultFun.EqualsData));
        writeParams(values, c, bcm.get(DefaultFun.EqualsInteger));
        writeParams(values, c, bcm.get(DefaultFun.EqualsString));
        writeParams(values, c, bcm.get(DefaultFun.FstPair));
        writeParams(values, c, bcm.get(DefaultFun.HeadList));
        writeParams(values, c, bcm.get(DefaultFun.IData));
        writeParams(values, c, bcm.get(DefaultFun.IfThenElse));
        writeParams(values, c, bcm.get(DefaultFun.IndexByteString));
        writeParams(values, c, bcm.get(DefaultFun.LengthOfByteString));
        writeParams(values, c, bcm.get(DefaultFun.LessThanByteString));
        writeParams(values, c, bcm.get(DefaultFun.LessThanEqualsByteString));
        writeParams(values, c, bcm.get(DefaultFun.LessThanEqualsInteger));
        writeParams(values, c, bcm.get(DefaultFun.LessThanInteger));
        writeParams(values, c, bcm.get(DefaultFun.ListData));
        writeParams(values, c, bcm.get(DefaultFun.MapData));
        writeParams(values, c, bcm.get(DefaultFun.MkCons));
        writeParams(values, c, bcm.get(DefaultFun.MkNilData));
        writeParams(values, c, bcm.get(DefaultFun.MkNilPairData));
        writeParams(values, c, bcm.get(DefaultFun.MkPairData));
        writeDivisionParams(values, c, bcm.get(DefaultFun.ModInteger), false);
        writeParams(values, c, bcm.get(DefaultFun.MultiplyInteger));
        writeParams(values, c, bcm.get(DefaultFun.NullList));
        writeDivisionParams(values, c, bcm.get(DefaultFun.QuotientInteger), true);
        writeDivisionParams(values, c, bcm.get(DefaultFun.RemainderInteger), false);
        writeParams(values, c, bcm.get(DefaultFun.SerialiseData));
        writeParams(values, c, bcm.get(DefaultFun.Sha2_256));
        writeParams(values, c, bcm.get(DefaultFun.Sha3_256));
        writeParams(values, c, bcm.get(DefaultFun.SliceByteString));
        writeParams(values, c, bcm.get(DefaultFun.SndPair));
        writeParams(values, c, bcm.get(DefaultFun.SubtractInteger));
        writeParams(values, c, bcm.get(DefaultFun.TailList));
        writeParams(values, c, bcm.get(DefaultFun.Trace));
        writeParams(values, c, bcm.get(DefaultFun.UnBData));
        writeParams(values, c, bcm.get(DefaultFun.UnConstrData));
        writeParams(values, c, bcm.get(DefaultFun.UnIData));
        writeParams(values, c, bcm.get(DefaultFun.UnListData));
        writeParams(values, c, bcm.get(DefaultFun.UnMapData));
        writeParams(values, c, bcm.get(DefaultFun.VerifyEcdsaSecp256k1Signature));
        writeParams(values, c, bcm.get(DefaultFun.VerifyEd25519Signature));
        writeParams(values, c, bcm.get(DefaultFun.VerifySchnorrSecp256k1Signature));

        // V3 Machine costs (constr, case)
        values[c[0]++] = mc.constrCpu();   values[c[0]++] = mc.constrMem();
        values[c[0]++] = mc.caseCpu();     values[c[0]++] = mc.caseMem();

        // V3 BLS + crypto + conversions
        writeParams(values, c, bcm.get(DefaultFun.Bls12_381_G1_add));
        writeParams(values, c, bcm.get(DefaultFun.Bls12_381_G1_compress));
        writeParams(values, c, bcm.get(DefaultFun.Bls12_381_G1_equal));
        writeParams(values, c, bcm.get(DefaultFun.Bls12_381_G1_hashToGroup));
        writeParams(values, c, bcm.get(DefaultFun.Bls12_381_G1_neg));
        writeParams(values, c, bcm.get(DefaultFun.Bls12_381_G1_scalarMul));
        writeParams(values, c, bcm.get(DefaultFun.Bls12_381_G1_uncompress));
        writeParams(values, c, bcm.get(DefaultFun.Bls12_381_G2_add));
        writeParams(values, c, bcm.get(DefaultFun.Bls12_381_G2_compress));
        writeParams(values, c, bcm.get(DefaultFun.Bls12_381_G2_equal));
        writeParams(values, c, bcm.get(DefaultFun.Bls12_381_G2_hashToGroup));
        writeParams(values, c, bcm.get(DefaultFun.Bls12_381_G2_neg));
        writeParams(values, c, bcm.get(DefaultFun.Bls12_381_G2_scalarMul));
        writeParams(values, c, bcm.get(DefaultFun.Bls12_381_G2_uncompress));
        writeParams(values, c, bcm.get(DefaultFun.Bls12_381_finalVerify));
        writeParams(values, c, bcm.get(DefaultFun.Bls12_381_millerLoop));
        writeParams(values, c, bcm.get(DefaultFun.Bls12_381_mulMlResult));
        writeParams(values, c, bcm.get(DefaultFun.Keccak_256));
        writeParams(values, c, bcm.get(DefaultFun.Blake2b_224));
        writeParams(values, c, bcm.get(DefaultFun.IntegerToByteString));
        writeParams(values, c, bcm.get(DefaultFun.ByteStringToInteger));

        if (protocolMajorVersion >= 10) {
            // Plomin bitwise builtins
            writeParams(values, c, bcm.get(DefaultFun.AndByteString));
            writeParams(values, c, bcm.get(DefaultFun.OrByteString));
            writeParams(values, c, bcm.get(DefaultFun.XorByteString));
            writeParams(values, c, bcm.get(DefaultFun.ComplementByteString));
            writeParams(values, c, bcm.get(DefaultFun.ReadBit));
            writeParams(values, c, bcm.get(DefaultFun.WriteBits));
            writeParams(values, c, bcm.get(DefaultFun.ReplicateByte));
            writeParams(values, c, bcm.get(DefaultFun.ShiftByteString));
            writeParams(values, c, bcm.get(DefaultFun.RotateByteString));
            writeParams(values, c, bcm.get(DefaultFun.CountSetBits));
            writeParams(values, c, bcm.get(DefaultFun.FindFirstSetBit));
            writeParams(values, c, bcm.get(DefaultFun.Ripemd_160));
        }

        int prePv11Count = protocolMajorVersion == 9 ? PV9_PARAM_COUNT : PV10_PARAM_COUNT;
        if (c[0] != prePv11Count) {
            throw new IllegalStateException(
                    "V3 writer produced " + c[0]
                            + " pre-PV11 parameters; expected " + prePv11Count);
        }

        if (protocolMajorVersion >= 11) writeBatch6(values, c, bcm);
        if (protocolMajorVersion == 12) writeBatch7(values, c, bcm);

        assertConsumed(c, values.length, PlutusLanguage.PLUTUS_V3,
                protocolMajorVersion);
        return values;
    }

    // ========== Read helpers (array → CostFunction) ==========

    private static long next(long[] v, int[] c) {
        return v[c[0]++];
    }

    private static CostFunction readConst(long[] v, int[] c) {
        return new ConstantCost(next(v, c));
    }

    private static CostFunction readLinearInX(long[] v, int[] c) {
        return new LinearInX(next(v, c), next(v, c));
    }

    private static CostFunction readLinearInY(long[] v, int[] c) {
        return new LinearInY(next(v, c), next(v, c));
    }

    private static CostFunction readLinearInZ(long[] v, int[] c) {
        return new LinearInZ(next(v, c), next(v, c));
    }

    private static CostFunction readAddedSizes(long[] v, int[] c) {
        return new AddedSizes(next(v, c), next(v, c));
    }

    private static CostFunction readMultipliedSizes(long[] v, int[] c) {
        return new MultipliedSizes(next(v, c), next(v, c));
    }

    private static CostFunction readMinSize(long[] v, int[] c) {
        return new MinSize(next(v, c), next(v, c));
    }

    private static CostFunction readMaxSize(long[] v, int[] c) {
        return new MaxSize(next(v, c), next(v, c));
    }

    /**
     * Read SubtractedSizes. Array order: intercept, minimum, slope.
     * Constructor order: intercept, slope, minimum — needs swap.
     */
    private static CostFunction readSubtractedSizes(long[] v, int[] c) {
        long intercept = next(v, c);
        long minimum = next(v, c);
        long slope = next(v, c);
        return new SubtractedSizes(intercept, slope, minimum);
    }

    private static CostFunction readConstAboveDiag(long[] v, int[] c) {
        return new ConstAboveDiagonal(
                next(v, c), next(v, c), next(v, c), next(v, c),
                next(v, c), next(v, c), next(v, c), next(v, c));
    }

    private static CostFunction readDivisionCpu(
            long[] v, int[] c, int protocolMajorVersion, DefaultFun builtin) {
        // Model E changes only divideInteger and modInteger to the symmetric
        // above_and_below_diagonal shape. quotientInteger and remainderInteger
        // remain const_above_diagonal at PV11.
        if (protocolMajorVersion < 11
                || builtin == DefaultFun.QuotientInteger
                || builtin == DefaultFun.RemainderInteger) {
            return readConstAboveDiag(v, c);
        }
        long constant = next(v, c);
        return new AboveAndBelowDiagonal(constant, new QuadraticInXAndY(
                next(v, c), next(v, c), next(v, c), next(v, c),
                next(v, c), next(v, c), next(v, c)));
    }

    private static CostFunction readLinearOnDiag(long[] v, int[] c) {
        return new LinearOnDiagonal(next(v, c), next(v, c), next(v, c));
    }

    private static CostFunction readQuadraticInY(long[] v, int[] c) {
        return new QuadraticInY(next(v, c), next(v, c), next(v, c));
    }

    private static CostFunction readQuadraticInZ(long[] v, int[] c) {
        return new QuadraticInZ(next(v, c), next(v, c), next(v, c));
    }

    private static CostFunction readLiteralInYOrLinearInZ(long[] v, int[] c) {
        return new LiteralInYOrLinearInZ(next(v, c), next(v, c));
    }

    private static CostFunction readLinearInMaxYZ(long[] v, int[] c) {
        return new LinearInMaxYZ(next(v, c), next(v, c));
    }

    private static CostFunction readLinearInYAndZ(long[] v, int[] c) {
        return new LinearInYAndZ(next(v, c), next(v, c), next(v, c));
    }

    private static CostFunction readExpModCost(long[] v, int[] c) {
        return new ExpModCost(next(v, c), next(v, c), next(v, c));
    }

    private static CostFunction readLinearInU(long[] v, int[] c) {
        return new LinearInU(next(v, c), next(v, c));
    }

    private static CostFunction readQuadraticInX(long[] v, int[] c) {
        return new QuadraticInX(next(v, c), next(v, c), next(v, c));
    }

    private static CostFunction readWithInteraction(long[] v, int[] c) {
        return new WithInteractionInXAndY(next(v, c), next(v, c), next(v, c), next(v, c));
    }

    private static CostFunction readConstAboveDiagLinear(long[] v, int[] c) {
        return new ConstAboveDiagonalLinear(next(v, c), next(v, c), next(v, c), next(v, c));
    }

    // ========== Write helpers (CostFunction → array) ==========

    private static void writeParams(long[] values, int[] c, BuiltinCostModel.CostPair pair) {
        writeCostFunction(values, c, pair.cpu());
        writeCostFunction(values, c, pair.mem());
    }

    /**
     * Write params for division builtins (DivideInteger, QuotientInteger, ModInteger, RemainderInteger).
     * These have ConstAboveDiagonal CPU and either SubtractedSizes or LinearInY memory.
     * SubtractedSizes array order: intercept, minimum, slope (swapped from constructor).
     */
    private static void writeDivisionParams(long[] values, int[] c, BuiltinCostModel.CostPair pair,
                                            boolean memIsSubtractedSizes) {
        writeCostFunction(values, c, pair.cpu());
        if (memIsSubtractedSizes && pair.mem() instanceof SubtractedSizes ss) {
            values[c[0]++] = ss.intercept();
            values[c[0]++] = ss.minimum();
            values[c[0]++] = ss.slope();
        } else {
            writeCostFunction(values, c, pair.mem());
        }
    }

    private static void writeCostFunction(long[] values, int[] c, CostFunction cf) {
        switch (cf) {
            case ConstantCost cc -> values[c[0]++] = cc.cost();
            case LinearInX li -> { values[c[0]++] = li.intercept(); values[c[0]++] = li.slope(); }
            case LinearInY li -> { values[c[0]++] = li.intercept(); values[c[0]++] = li.slope(); }
            case LinearInZ li -> { values[c[0]++] = li.intercept(); values[c[0]++] = li.slope(); }
            case AddedSizes as -> { values[c[0]++] = as.intercept(); values[c[0]++] = as.slope(); }
            case MultipliedSizes ms -> { values[c[0]++] = ms.intercept(); values[c[0]++] = ms.slope(); }
            case MinSize ms -> { values[c[0]++] = ms.intercept(); values[c[0]++] = ms.slope(); }
            case MaxSize ms -> { values[c[0]++] = ms.intercept(); values[c[0]++] = ms.slope(); }
            case SubtractedSizes ss -> {
                // Default write order: intercept, slope, minimum (constructor order)
                // Division builtins use writeDivisionParams for the swapped order
                values[c[0]++] = ss.intercept();
                values[c[0]++] = ss.slope();
                values[c[0]++] = ss.minimum();
            }
            case ConstAboveDiagonal ca -> {
                values[c[0]++] = ca.constant(); values[c[0]++] = ca.c00();
                values[c[0]++] = ca.c01();      values[c[0]++] = ca.c02();
                values[c[0]++] = ca.c10();      values[c[0]++] = ca.c11();
                values[c[0]++] = ca.c20();      values[c[0]++] = ca.minimum();
            }
            case AboveAndBelowDiagonal ab -> {
                values[c[0]++] = ab.constant();
                writeCostFunction(values, c, ab.model());
            }
            case QuadraticInXAndY q -> {
                values[c[0]++] = q.c00(); values[c[0]++] = q.c01();
                values[c[0]++] = q.c02(); values[c[0]++] = q.c10();
                values[c[0]++] = q.c11(); values[c[0]++] = q.c20();
                values[c[0]++] = q.minimum();
            }
            case LinearInY2 li -> {
                values[c[0]++] = li.intercept();
                values[c[0]++] = li.slope();
                values[c[0]++] = li.minimum();
            }
            case LinearOnDiagonal ld -> {
                values[c[0]++] = ld.constant(); values[c[0]++] = ld.intercept(); values[c[0]++] = ld.slope();
            }
            case QuadraticInY q -> { values[c[0]++] = q.c0(); values[c[0]++] = q.c1(); values[c[0]++] = q.c2(); }
            case QuadraticInZ q -> { values[c[0]++] = q.c0(); values[c[0]++] = q.c1(); values[c[0]++] = q.c2(); }
            case LiteralInYOrLinearInZ li -> { values[c[0]++] = li.intercept(); values[c[0]++] = li.slope(); }
            case LinearInMaxYZ lm -> { values[c[0]++] = lm.intercept(); values[c[0]++] = lm.slope(); }
            case LinearInYAndZ lyz -> {
                values[c[0]++] = lyz.intercept(); values[c[0]++] = lyz.slope1(); values[c[0]++] = lyz.slope2();
            }
            case ExpModCost em -> { values[c[0]++] = em.c00(); values[c[0]++] = em.c11(); values[c[0]++] = em.c12(); }
            case LinearInU li -> { values[c[0]++] = li.intercept(); values[c[0]++] = li.slope(); }
            case QuadraticInX q -> { values[c[0]++] = q.c0(); values[c[0]++] = q.c1(); values[c[0]++] = q.c2(); }
            case ConstAboveDiagonalLinear ca -> {
                values[c[0]++] = ca.constant(); values[c[0]++] = ca.intercept();
                values[c[0]++] = ca.slope1(); values[c[0]++] = ca.slope2();
            }
            case WithInteractionInXAndY wi -> {
                values[c[0]++] = wi.c00(); values[c[0]++] = wi.c10();
                values[c[0]++] = wi.c01(); values[c[0]++] = wi.c11();
            }
        }
    }

    private static BuiltinCostModel.CostPair pair(CostFunction cpu, CostFunction mem) {
        return new BuiltinCostModel.CostPair(cpu, mem);
    }
}

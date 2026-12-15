package org.julclang.vm.java.cost;

import org.julclang.core.Constant;
import org.julclang.core.DefaultFun;
import org.julclang.core.PlutusData;
import org.julclang.vm.java.CekValue;
import org.julclang.vm.BuiltinSemanticsVariant;
import org.julclang.vm.ProtocolFeatureProfile;

import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Maps each builtin function to its CPU and memory cost functions.
 * <p>
 * Cost functions take argument sizes as input and produce a cost value.
 * Argument sizes are computed from the evaluated {@link CekValue} arguments
 * following the Plutus specification's {@code ExMemoryUsage} instances. The
 * evaluator computes a size only when one of the builtin's cost functions
 * reads it ({@link CostFunction#sizedArguments()}), as Haskell computes them
 * lazily: a constant-cost builtin never walks its {@code Data} arguments.
 * <p>
 * All sizes are in 64-bit machine words (8 bytes), matching the Plutus/Scalus
 * memory usage model. Data values additionally include a 4-word node overhead
 * for each constructor.
 */
public final class BuiltinCostModel {

    /** CPU and memory cost function pair for a builtin. */
    public record CostPair(CostFunction cpu, CostFunction mem) {
        public CostPair {
            if (cpu == null || mem == null) {
                throw new IncompleteCostModelException(
                        "A builtin cost pair must contain both CPU and memory costs"
                                + " (cpu=" + cpu + ", mem=" + mem + ")");
            }
        }
    }

    /** Every argument position, for {@link #argSizes(BuiltinSemanticsVariant, DefaultFun, List, int)}. */
    private static final int ALL_ARGUMENTS = -1;

    private final Map<DefaultFun, CostPair> costs;

    public BuiltinCostModel(Map<DefaultFun, CostPair> costs) {
        Objects.requireNonNull(costs, "costs");
        var copy = new EnumMap<DefaultFun, CostPair>(DefaultFun.class);
        for (var entry : costs.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) {
                throw new IncompleteCostModelException(
                        "Builtin cost model entries must have a builtin and both CPU/memory costs"
                                + " (builtin=" + entry.getKey() + ", cost=" + entry.getValue() + ")");
            }
            copy.put(entry.getKey(), entry.getValue());
        }
        this.costs = copy;
    }

    /** Get the cost pair for a builtin, or null if not registered. */
    public CostPair get(DefaultFun fun) {
        return costs.get(fun);
    }

    /** The builtins which have complete CPU/memory prices in this model. */
    public Set<DefaultFun> costedBuiltins() {
        var costed = EnumSet.noneOf(DefaultFun.class);
        costed.addAll(costs.keySet());
        return Collections.unmodifiableSet(costed);
    }

    /**
     * Return the available builtins that have no complete price in this model.
     * Builtins unavailable to the profile are deliberately ignored.
     */
    public Set<DefaultFun> missingCostsFor(ProtocolFeatureProfile profile) {
        Objects.requireNonNull(profile, "profile");
        var missing = EnumSet.noneOf(DefaultFun.class);
        missing.addAll(profile.availableBuiltins());
        missing.removeAll(costs.keySet());
        return Collections.unmodifiableSet(missing);
    }

    /** Fail unless every builtin available to the profile has a price. */
    public void validateCompleteFor(ProtocolFeatureProfile profile) {
        var missing = missingCostsFor(profile);
        if (!missing.isEmpty()) {
            throw IncompleteCostModelException.missing(profile, missing);
        }
    }

    /**
     * Compute the "size" of a {@link CekValue} for cost model purposes.
     * <p>
     * Follows the Plutus {@code ExMemoryUsage} specification:
     * <ul>
     *   <li>Integer: number of 64-bit words needed</li>
     *   <li>ByteString: number of 8-byte words needed</li>
     *   <li>String: length in characters</li>
     *   <li>Bool, Unit: 1</li>
     *   <li>Data: recursive size with 4-word node overhead per constructor</li>
     *   <li>List: length of the list</li>
     *   <li>Pair: maxBound — Plutus poisons pair sizing since all pair
     *       builtins are constant-cost</li>
     *   <li>BLS elements: fixed sizes (in-memory bytes / 8)</li>
     * </ul>
     */
    public static long sizeOf(CekValue value) {
        if (value instanceof CekValue.VCon vcon) {
            return sizeOfConstant(vcon.constant());
        }
        // Non-constant values (closures, etc.) have size 1
        return 1;
    }

    /** Compute the size of a Constant value. */
    public static long sizeOfConstant(Constant c) {
        return switch (c) {
            case Constant.IntegerConst ic -> integerSize(ic.value());
            case Constant.ByteStringConst bs -> byteStringSize(bs.size());
            // Plutus counts Unicode code points (Text.length), not UTF-16 units
            case Constant.StringConst s -> s.value().codePointCount(0, s.value().length());
            case Constant.BoolConst _ -> 1;
            case Constant.UnitConst _ -> 1;
            case Constant.DataConst dc -> sizeOfData(dc.value());
            case Constant.ListConst lc -> lc.values().size();
            // Plutus sets pair memory usage to maxBound: all pair builtins are
            // expected to be constant-cost, and the poison value makes any
            // violation of that assumption blow up instead of undercharging
            case Constant.PairConst _ -> Long.MAX_VALUE;
            // In-memory sizes in 8-byte words: G1 = 144 bytes, G2 = 288 bytes, MlResult = 576 bytes
            case Constant.Bls12_381_G1Element _ -> 18;
            case Constant.Bls12_381_G2Element _ -> 36;
            case Constant.Bls12_381_MlResult _ -> 72;
            case Constant.ArrayConst ac -> ac.values().size();
            case Constant.ValueConst vc -> {
                long size = 0;
                for (var entry : vc.entries()) size += entry.tokens().size();
                yield size;
            }
        };
    }

    /**
     * Compute the size of a PlutusData value: every node in it, at any depth.
     * <p>
     * Every Data node has a 4-word overhead (including IntData and BytesData).
     * This matches the Plutus {@code memoryUsage @Data} implementation.
     * Byte strings are measured by their length, without copying them, and
     * the (immutable, random-access) child lists are walked by index.
     * <p>
     * The walk keeps its pending nodes on a heap stack rather than the call
     * stack, so no nesting depth can overflow the thread's stack while a
     * builtin is charged. The size is a sum over the nodes, so the order in
     * which they are visited does not change it.
     */
    public static long sizeOfData(PlutusData data) {
        switch (data) {
            case PlutusData.IntData id -> {
                return 4 + integerSize(id.value());
            }
            case PlutusData.BytesData bd -> {
                return 4 + byteStringSize(bd.size());
            }
            default -> {
            }
        }
        long size = 0;
        ArrayDeque<PlutusData> pending = new ArrayDeque<>();
        pending.push(data);
        while (!pending.isEmpty()) {
            size += 4;
            switch (pending.pop()) {
                case PlutusData.IntData id -> size += integerSize(id.value());
                case PlutusData.BytesData bd -> size += byteStringSize(bd.size());
                case PlutusData.ConstrData cd -> pushAll(pending, cd.fields());
                case PlutusData.ListData ld -> pushAll(pending, ld.items());
                case PlutusData.MapData md -> {
                    List<PlutusData.Pair> entries = md.entries();
                    for (int i = 0; i < entries.size(); i++) {
                        PlutusData.Pair entry = entries.get(i);
                        pending.push(entry.key());
                        pending.push(entry.value());
                    }
                }
            }
        }
        return size;
    }

    private static void pushAll(ArrayDeque<PlutusData> pending, List<PlutusData> items) {
        for (int i = 0; i < items.size(); i++) {
            pending.push(items.get(i));
        }
    }

    /**
     * Memory usage of an integer in 64-bit machine words.
     * <p>
     * Matches Plutus: {@code (integerLog2(abs(n))) `div` 64 + 1}, or equivalently
     * {@code (abs(n).bitLength() - 1) / 64 + 1}. Zero has size 1.
     * <p>
     * The absolute value matters: Java's {@code bitLength()} of a negative
     * number {@code n} is that of {@code -n - 1}, one less than that of
     * {@code -n} exactly when {@code -n} is a power of two (e.g. -2^64 gives
     * 64, not 65). That case is detected from the lowest set bit instead of
     * allocating {@code abs()}.
     */
    static long integerSize(BigInteger value) {
        int signum = value.signum();
        if (signum == 0) return 1;
        int bits = value.bitLength();
        // -n is a power of two 2^k exactly when n's lowest set bit is k = bitLength(-n - 1)
        if (signum < 0 && value.getLowestSetBit() == bits) bits++;
        return (bits - 1) / 64 + 1;
    }

    /**
     * Memory usage of a byte string of the given length in 8-byte (64-bit) words.
     * <p>
     * Matches Plutus: {@code ((BS.length bs - 1) `quot` 8) + 1}.
     * This is ceiling division of byte length by 8, with empty strings giving 1.
     * <p>
     * Note: Java's integer division truncates toward zero (same as Haskell's {@code quot}),
     * so {@code (0 - 1) / 8 + 1 = 1} correctly handles empty byte strings.
     */
    static long byteStringSize(int length) {
        return (length - 1) / 8 + 1;
    }

    /**
     * Compute generic argument sizes for a builtin call, one per argument,
     * without any builtin-specific sizing.
     */
    public static long[] argSizes(List<CekValue> args) {
        long[] sizes = new long[args.size()];
        for (int i = 0; i < args.size(); i++) {
            sizes[i] = sizeOf(args.get(i));
        }
        return sizes;
    }

    /**
     * Compute argument sizes for a builtin call, applying builtin-specific
     * sizing where Plutus deviates from the generic {@code ExMemoryUsage}
     * instances:
     * <ul>
     *   <li>{@code ReplicateByte} arg0 (requested length) and
     *       {@code IntegerToByteString} arg1 (requested width) are costed by
     *       the requested byte count converted to 8-byte words
     *       (Plutus {@code NumBytesCostedAsNumWords})</li>
     *   <li>{@code ShiftByteString}/{@code RotateByteString} arg1 (shift) and
     *       {@code DropList} arg0 (count) are costed by the literal absolute
     *       value (Plutus {@code IntegerCostedLiterally})</li>
     *   <li>{@code InsertCoin} arg3 and {@code LookupCoin} arg2 (the value)
     *       are costed by binary-search depth (Plutus {@code ValueMaxDepth})</li>
     *   <li>{@code UnValueData} arg0 is costed by the number of Data nodes
     *       (Plutus {@code DataNodeCount})</li>
     * </ul>
     * {@code WriteBits} arg1 is costed by list length (Plutus
     * {@code ListCostedByLength}), which coincides with the generic list
     * sizing above, so it needs no override here.
     */
    public static long[] argSizes(DefaultFun fun, List<CekValue> args) {
        long[] sizes = new long[args.size()];
        for (int i = 0; i < args.size(); i++) {
            sizes[i] = argSize(false, fun, args, i);
        }
        return sizes;
    }

    /**
     * Variant-aware argument sizes for a builtin call, one per argument: the
     * sizing of {@link #argSizes(DefaultFun, List)}, plus UTF-8 byte-length
     * costing of {@code Text} arguments for the variants that use it.
     */
    public static long[] argSizes(BuiltinSemanticsVariant variant, DefaultFun fun,
                                  List<CekValue> args) {
        return argSizes(variant, fun, args, ALL_ARGUMENTS);
    }

    /**
     * Variant-aware argument sizes for a builtin call, computed only for the
     * arguments whose bit is set in {@code sizedArguments} (see
     * {@link CostFunction#sizedArguments()}). The other positions are 0: a
     * cost function that does not read an argument's size never pays for
     * computing it, which for {@code Data} is a walk of the whole value.
     */
    public static long[] argSizes(BuiltinSemanticsVariant variant, DefaultFun fun,
                                  List<CekValue> args, int sizedArguments) {
        boolean utf8Text = variant.usesUtf8StringCosting();
        long[] sizes = new long[args.size()];
        for (int i = 0; i < args.size(); i++) {
            if ((sizedArguments & (1 << i)) != 0) {
                sizes[i] = argSize(utf8Text, fun, args, i);
            }
        }
        return sizes;
    }

    /**
     * The costing size of argument {@code index} of a call to {@code fun}.
     * A wrong-typed argument is a type error (the builtin fails right after
     * charging), so each special case falls back to the generic size on a
     * type mismatch.
     */
    private static long argSize(boolean utf8Text, DefaultFun fun, List<CekValue> args, int index) {
        switch (fun) {
            case ReplicateByte -> {
                if (index == 0 && integerArg(args, 0) instanceof BigInteger n) return literalByteSize(n);
            }
            case IntegerToByteString -> {
                if (index == 1 && integerArg(args, 1) instanceof BigInteger n) return literalByteSize(n);
            }
            case ShiftByteString, RotateByteString -> {
                if (index == 1 && integerArg(args, 1) instanceof BigInteger n) return literalValue(n);
            }
            case DropList -> {
                if (index == 0 && integerArg(args, 0) instanceof BigInteger n) return literalValue(n);
            }
            case Policies -> {
                if (index == 0 && valueArg(args, 0) instanceof Constant.ValueConst vc) return vc.entries().size();
            }
            case KeepPolicies, DropPolicies -> {
                if (index == 1 && valueArg(args, 1) instanceof Constant.ValueConst vc)
                    return Math.max(1, Integer.SIZE - Integer.numberOfLeadingZeros(vc.entries().size()));
            }
            case InsertCoin -> {
                if (index == 3 && valueArg(args, 3) instanceof Constant.ValueConst vc) return valueMaxDepth(vc);
            }
            case LookupCoin -> {
                if (index == 2 && valueArg(args, 2) instanceof Constant.ValueConst vc) return valueMaxDepth(vc);
            }
            case UnValueData -> {
                if (index == 0 && idx(args, 0) instanceof Constant.DataConst dc) return dataNodeCount(dc.value());
            }
            case AppendString, EqualsString -> {
                if (utf8Text && index <= 1) {
                    Long textSize = TextCostedByByteLength.sizeOf(args.get(index));
                    if (textSize != null) return textSize;
                }
            }
            case EncodeUtf8 -> {
                if (utf8Text && index == 0) {
                    Long textSize = TextCostedByByteLength.sizeOf(args.get(index));
                    if (textSize != null) return textSize;
                }
            }
            default -> { }
        }
        return sizeOf(args.get(index));
    }

    private static Constant idx(List<CekValue> args, int i) {
        if (i < args.size() && args.get(i) instanceof CekValue.VCon vcon) {
            return vcon.constant();
        }
        return null;
    }

    private static BigInteger integerArg(List<CekValue> args, int i) {
        return idx(args, i) instanceof Constant.IntegerConst ic ? ic.value() : null;
    }

    private static Constant.ValueConst valueArg(List<CekValue> args, int i) {
        return idx(args, i) instanceof Constant.ValueConst vc ? vc : null;
    }

    /**
     * Memory usage of an integer interpreted as a requested byte count, in
     * 8-byte words (Plutus {@code NumBytesCostedAsNumWords}):
     * {@code ((abs n - 1) `div` 8) + 1}, so zero gives 0 and everything else
     * is ceiling division of the absolute value by 8. Saturates at
     * {@code Long.MAX_VALUE} like Haskell's {@code SatInt} conversion.
     */
    static long literalByteSize(BigInteger value) {
        BigInteger abs = value.abs();
        if (abs.bitLength() <= 63) {
            long l = abs.longValue();
            return l == 0 ? 0 : (l - 1) / 8 + 1;
        }
        BigInteger words = abs.subtract(BigInteger.ONE).shiftRight(3).add(BigInteger.ONE);
        return words.bitLength() <= 63 ? words.longValue() : Long.MAX_VALUE;
    }

    /**
     * Memory usage of an integer as its literal absolute value, saturating
     * at {@code Long.MAX_VALUE} (Plutus {@code IntegerCostedLiterally}).
     */
    static long literalValue(BigInteger value) {
        BigInteger abs = value.abs();
        return abs.bitLength() <= 63 ? abs.longValue() : Long.MAX_VALUE;
    }

    /**
     * Memory usage of a builtin Value as its binary-search depth (Plutus
     * {@code ValueMaxDepth}): {@code integerLog2(outerSize) + 1} plus
     * {@code integerLog2(maxInnerSize) + 1}, each term zero when the
     * corresponding map is empty.
     */
    static long valueMaxDepth(Constant.ValueConst value) {
        long outer = value.entries().size();
        long inner = 0;
        for (var entry : value.entries()) {
            inner = Math.max(inner, entry.tokens().size());
        }
        long logOuter = outer > 0 ? 64 - Long.numberOfLeadingZeros(outer) : 0;
        long logInner = inner > 0 ? 64 - Long.numberOfLeadingZeros(inner) : 0;
        return logOuter + logInner;
    }

    /**
     * Number of nodes in a Data value (Plutus {@code DataNodeCount}):
     * every constructor, list, map, integer, and bytestring node counts 1.
     */
    static long dataNodeCount(PlutusData data) {
        return switch (data) {
            case PlutusData.IntData _ -> 1;
            case PlutusData.BytesData _ -> 1;
            case PlutusData.ConstrData cd -> {
                long n = 1;
                for (var field : cd.fields()) n += dataNodeCount(field);
                yield n;
            }
            case PlutusData.ListData ld -> {
                long n = 1;
                for (var item : ld.items()) n += dataNodeCount(item);
                yield n;
            }
            case PlutusData.MapData md -> {
                long n = 1;
                for (var entry : md.entries()) {
                    n += dataNodeCount(entry.key()) + dataNodeCount(entry.value());
                }
                yield n;
            }
        };
    }
}

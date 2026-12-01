package org.julclang.compiler.uplc.compact;

import org.julclang.compiler.CompilationContext;
import org.julclang.compiler.CompilerException;
import org.julclang.compiler.uplc.UplcOptimizer;
import org.julclang.compiler.uplc.UplcTargetValidator;
import org.julclang.core.Constant;
import org.julclang.core.DefaultUni;
import org.julclang.core.PlutusData;
import org.julclang.core.Program;
import org.julclang.core.Term;
import org.julclang.core.flat.UplcFlatDecoder;
import org.julclang.core.flat.UplcFlatEncoder;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * ADR-079's eligible program: one that the <b>ledger's</b> deserializer accepts, and reads as the same term. A rule that
 * drops a subterm would otherwise turn a script that cannot be deserialized, and so always fails, into one that can.
 * JuLC's decoder is not that deserializer: it accepts constants that Plutus rejects. So beside a round trip through the
 * decoder with the target's limits, each constant must be of a type on an allowlist and in the form Plutus decodes.
 * <p>
 * Read from Plutus at {@code f92b7d7d}: the limits in {@code ProtocolFeatureRegistry}, the kinds of a constant's type in
 * {@code PlutusCore/Default/Universe.hs}, which has no literals of the BLS types, and a Value's form in
 * {@code PlutusCore/Value.hs}.
 */
final class LedgerEligibility {

    /** The bytes of a policy ID or token name of a Value, at most ({@code Value.hs}, {@code maxKeyLen}). */
    static final int MAX_VALUE_KEY_BYTES = 32;
    /** The magnitude bits of a Value's quantity, at most: a signed 128-bit integer ({@code Value.hs}, {@code Quantity}). */
    static final int MAX_VALUE_QUANTITY_BITS = 127;
    /**
     * The nesting of a {@code Data} constant, at most. Plutus has no such limit: JuLC's CBOR decoder and the equality
     * of {@code PlutusData} recurse on the Java stack, and whether a program is eligible must not depend on the stack.
     */
    static final int MAX_DATA_DEPTH = 256;

    private LedgerEligibility() {
    }

    /** Why {@code program} is not eligible, or empty if it is. */
    static Optional<String> problem(Program program, CompilationContext context) {
        try {
            UplcTargetValidator.validate(program, context, "compact eligibility");
        } catch (CompilerException e) {
            return Optional.of("not a program of the target: " + e.getMessage());
        }
        var constants = new ArrayDeque<Constant>();
        if (!closed(program.term(), constants)) return Optional.of("a free variable");
        for (var constant : constants) {
            var problem = constant(constant);
            if (problem != null) return Optional.of(problem);
        }
        try {
            var limits = context.resolvedTarget().featureProfile().decodeLimits().toFlatDecodeLimits();
            var decoded = UplcFlatDecoder.decodeProgram(UplcFlatEncoder.encodeProgram(program), limits);
            return UplcOptimizer.alphaEquals(program.term(), decoded.term()) ? Optional.empty()
                    : Optional.of("its FLAT encoding decodes to another term");
        } catch (RuntimeException e) {
            return Optional.of("its FLAT encoding does not decode: " + e.getMessage());
        }
    }

    /** Whether {@code root} has no free variable; its constants are added to {@code constants}. */
    private static boolean closed(Term root, ArrayDeque<Constant> constants) {
        record Visit(Term term, int depth) {
        }
        var pending = new ArrayDeque<Visit>();
        pending.push(new Visit(root, 0));
        while (!pending.isEmpty()) {
            var visit = pending.pop();
            int depth = visit.depth();
            switch (visit.term()) {
                case Term.Var(var name) -> {
                    if (name.index() < 1 || name.index() > depth) return false;
                }
                case Term.Const(var constant) -> constants.add(constant);
                case Term.Lam(_, var body) -> pending.push(new Visit(body, depth + 1));
                case Term.Apply(var function, var argument) -> {
                    pending.push(new Visit(function, depth));
                    pending.push(new Visit(argument, depth));
                }
                case Term.Force(var inner) -> pending.push(new Visit(inner, depth));
                case Term.Delay(var inner) -> pending.push(new Visit(inner, depth));
                case Term.Constr(_, var fields) -> fields.forEach(field -> pending.push(new Visit(field, depth)));
                case Term.Case(var scrutinee, var branches) -> {
                    pending.push(new Visit(scrutinee, depth));
                    branches.forEach(branch -> pending.push(new Visit(branch, depth)));
                }
                case Term.Builtin _, Term.Error _ -> { }
            }
        }
        return true;
    }

    /** What is wrong with a constant, or null. Nesting is bounded by the type's 32 nodes, so this recursion is too. */
    private static String constant(Constant root) {
        var pending = new ArrayDeque<Constant>();
        pending.push(root);
        if (kind(root.type(), 0) != 0) return "a constant of an ill-kinded type or of a type with no literals";
        while (!pending.isEmpty()) {
            switch (pending.pop()) {
                case Constant.IntegerConst _, Constant.ByteStringConst _, Constant.StringConst _, Constant.UnitConst _,
                     Constant.BoolConst _ -> { }
                case Constant.DataConst(var data) -> {
                    if (depth(data) > MAX_DATA_DEPTH) return "a Data constant nested deeper than " + MAX_DATA_DEPTH;
                }
                case Constant.ListConst list -> {
                    if (!ofType(list.values(), list.elemType())) return "a list constant with an element of another type";
                    list.values().forEach(pending::push);
                }
                case Constant.ArrayConst array -> {
                    if (!ofType(array.values(), array.elemType())) return "an array constant with an element of another type";
                    array.values().forEach(pending::push);
                }
                case Constant.PairConst(var first, var second) -> {
                    pending.push(first);
                    pending.push(second);
                }
                case Constant.ValueConst value -> {
                    if (!normal(value)) return "a Value constant that Plutus does not decode";
                }
                case Constant.Bls12_381_G1Element _, Constant.Bls12_381_G2Element _, Constant.Bls12_381_MlResult _ -> {
                    return "a BLS constant, which Plutus has no literals of";
                }
            }
        }
        return null;
    }

    private static boolean ofType(List<Constant> values, DefaultUni type) {
        return values.stream().allMatch(value -> value.type().equals(type));
    }

    /**
     * How many types {@code type} still takes, or -1 if it is ill-kinded, has a type with no literals in it, or is deeper
     * than any type the decoder reads.
     */
    private static int kind(DefaultUni type, int depth) {
        if (depth > 64) return -1;
        return switch (type) {
            case DefaultUni.Integer _, DefaultUni.ByteString _, DefaultUni.String _, DefaultUni.Unit _, DefaultUni.Bool _,
                 DefaultUni.Data _, DefaultUni.ProtoValue _ -> 0;
            case DefaultUni.ProtoList _, DefaultUni.ProtoArray _ -> 1;
            case DefaultUni.ProtoPair _ -> 2;
            case DefaultUni.Apply(var function, var argument) -> {
                int takes = kind(function, depth + 1);
                yield takes > 0 && kind(argument, depth + 1) == 0 ? takes - 1 : -1;
            }
            case DefaultUni.Bls12_381_G1_Element _, DefaultUni.Bls12_381_G2_Element _, DefaultUni.Bls12_381_MlResult _ -> -1;
        };
    }

    /** Whether keys ascend strictly and are short enough, no entry is empty, and no quantity is zero or too wide. */
    private static boolean normal(Constant.ValueConst value) {
        byte[] policy = null;
        for (var entry : value.entries()) {
            if (!follows(policy, entry.policyId()) || entry.tokens().isEmpty()) return false;
            policy = entry.policyId();
            byte[] name = null;
            for (var token : entry.tokens()) {
                if (!follows(name, token.tokenName()) || token.quantity().signum() == 0
                        || token.quantity().bitLength() > MAX_VALUE_QUANTITY_BITS) return false;
                name = token.tokenName();
            }
        }
        return true;
    }

    private static boolean follows(byte[] previous, byte[] key) {
        return key.length <= MAX_VALUE_KEY_BYTES && (previous == null || Arrays.compareUnsigned(previous, key) < 0);
    }

    private static int depth(PlutusData root) {
        record Visit(PlutusData data, int depth) {
        }
        int deepest = 0;
        var pending = new ArrayDeque<Visit>();
        pending.push(new Visit(root, 1));
        while (!pending.isEmpty()) {
            var visit = pending.pop();
            deepest = Math.max(deepest, visit.depth());
            int inner = visit.depth() + 1;
            switch (visit.data()) {
                case PlutusData.ConstrData constr -> constr.fields().forEach(field -> pending.push(new Visit(field, inner)));
                case PlutusData.ListData list -> list.items().forEach(item -> pending.push(new Visit(item, inner)));
                case PlutusData.MapData map -> map.entries().forEach(entry -> {
                    pending.push(new Visit(entry.key(), inner));
                    pending.push(new Visit(entry.value(), inner));
                });
                case PlutusData.IntData _, PlutusData.BytesData _ -> { }
            }
        }
        return deepest;
    }
}

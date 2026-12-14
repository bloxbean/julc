package org.julclang.compiler.boundary;

import org.julclang.compiler.pir.PirType;
import org.julclang.core.PlutusData;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * What a {@code strict-data-v1} datum or redeemer boundary accepts, as plain Java over {@link PlutusData}: the third
 * checker of ADR-079's boundary oracle (V3). It is written from verification ADR-015 ("Strict schema semantics") and the
 * PV11 operand limits, and deliberately shares nothing with {@code StrictBoundaryGenerator}: no UPLC, no builtins, no
 * evaluation order. It says what is accepted, never how a rejection is reported.
 *
 * <h2>Where ADR-015 is silent or ambiguous, and what is decided here</h2>
 * <ol>
 *   <li><b>Byte strings longer than 65,536 bytes.</b> ADR-015 asks only for "the corresponding Data shape". ADR-079 I8
 *       makes the operand limits part of the boundary ("accepts and rejects exactly the same Data, operand limits
 *       included"), and D3 keeps the byte string and string equalities for that reason. Decision: a {@code ByteString} is a
 *       {@code B} of at most 65,536 bytes; 65,537 is rejected.</li>
 *   <li><b>Strings.</b> ADR-015's list has no entry for {@code String}. Decision: a {@code B} of at most 65,536 bytes
 *       ({@code DecodeUtf8}'s operand limit) that is well-formed UTF-8 (no overlong form, no surrogate, nothing above
 *       U+10FFFF), since a string that does not decode cannot reach the handler as the declared type. Any character
 *       count is accepted: {@code EqualsString} has no operand limit at PV11.</li>
 *   <li><b>Integers at and beyond 2^262143.</b> ADR-015: "integers ... require the corresponding Data shape". The PV11
 *       limit belongs to particular builtins ({@code LessThanInteger}, {@code AddInteger}, ...), and none of them is part
 *       of the boundary; {@code EqualsInteger} has none. Decision: every {@code I} is accepted, of any size and sign. A
 *       handler that later computes with such an integer fails there, which is not a boundary rejection. ADR-079 D3
 *       conditions the removal of {@code equalsInteger v v} on exactly this, and M4b is to pin it against Plutus.</li>
 *   <li><b>Unit.</b> Not in ADR-015's list. Decision: {@code Constr 0 []} only, the encoding the compiler gives
 *       {@code ()}.</li>
 *   <li><b>Booleans</b> ("the canonical constructor and arity encoding"): {@code Constr 0 []} is false and
 *       {@code Constr 1 []} is true; both are accepted and nothing else.</li>
 *   <li><b>Optionals</b> ("canonical Some/None tags and arities"): {@code Constr 0 [x]} with a valid {@code x}, or
 *       {@code Constr 1 []}, as Plutus encodes {@code Maybe}.</li>
 *   <li><b>Record tag</b> ("the declared constructor index"): 0. A variant record cannot stand alone at a boundary
 *       (ADR-015 rejects it at source), so a {@code RecordType} never has another index.</li>
 *   <li><b>Constructor tags are unbounded integers.</b> {@code Data}'s tag is an {@code Integer}; -1, 2^32, 2^63 and
 *       2^64 are compared as numbers, never truncated to a machine word.</li>
 *   <li><b>Opaque {@code Data}</b> ("remains opaque"): everything, to any depth, including what no limit would
 *       admit elsewhere.</li>
 *   <li><b>Maps</b> ("validate every raw key and value while preserving duplicate entries"): duplicate and unordered
 *       keys are accepted.</li>
 *   <li><b>Sums with duplicate tags.</b> ADR-015 assumes a constructor index names one variant ("a known constructor
 *       index and its exact arity"), and Java sources cannot declare anything else; only the generic backend's
 *       {@code SumType} can. Where the first constructor carrying the value's tag accepts, the answer is
 *       {@link Verdict#ACCEPT}; where none carrying it accepts, {@link Verdict#REJECT}. Where the first one rejects and
 *       a later one with the same tag accepts, ADR-015 gives no answer and this decoder gives none either:
 *       {@link Verdict#UNSPECIFIED}. The oracle then requires only that the old and the new checker agree exactly.
 *       (Today's checker accepts such a value if the earlier alternative answers false, and rejects it if the earlier
 *       alternative fails, for instance on a short field list. ADR-079 D3 keeps today's dispatcher whole for such a
 *       root.)</li>
 *   <li><b>Named types</b> resolve through the definitions given; a reference without a definition is an error of the
 *       caller, not a rejection.</li>
 * </ol>
 */
public final class BoundaryReference {
    /** {@code EqualsByteString}'s and {@code DecodeUtf8}'s operand limit at PV11, in bytes. */
    public static final int BYTE_STRING_LIMIT = 65_536;

    public enum Verdict { ACCEPT, REJECT, UNSPECIFIED }

    /** A verdict, and whether a constructor of a dense sum, Bool or Optional had an undeclared tag (ADR-079 I4). */
    public record Decision(Verdict verdict, boolean undeclaredDenseTag) { }

    private final Map<String, PirType> named;
    private boolean undeclaredDenseTag;

    private BoundaryReference(Map<String, PirType> named) {
        this.named = named;
    }

    public static Decision decide(PirType type, Map<String, PirType> named, PlutusData data) {
        var reference = new BoundaryReference(named);
        Verdict verdict = reference.value(type, data);
        return new Decision(verdict, reference.undeclaredDenseTag);
    }

    public static Verdict verdict(PirType type, Map<String, PirType> named, PlutusData data) {
        return decide(type, named, data).verdict();
    }

    private Verdict value(PirType declared, PlutusData data) {
        PirType type = resolve(declared);
        return switch (type) {
            case PirType.DataType _ -> Verdict.ACCEPT;
            case PirType.IntegerType _ -> of(data instanceof PlutusData.IntData);
            case PirType.ByteStringType _ -> of(data instanceof PlutusData.BytesData b && b.size() <= BYTE_STRING_LIMIT);
            case PirType.StringType _ -> of(data instanceof PlutusData.BytesData b && b.size() <= BYTE_STRING_LIMIT
                    && wellFormedUtf8(b.value()));
            case PirType.UnitType _ -> of(data instanceof PlutusData.ConstrData c && isTag(c, 0) && c.fields().isEmpty());
            case PirType.BoolType _ -> {
                if (!(data instanceof PlutusData.ConstrData c)) yield Verdict.REJECT;
                if (!isTag(c, 0) && !isTag(c, 1)) {
                    undeclaredDenseTag = true;
                    yield Verdict.REJECT;
                }
                yield of(c.fields().isEmpty());
            }
            case PirType.OptionalType optional -> {
                if (!(data instanceof PlutusData.ConstrData c)) yield Verdict.REJECT;
                if (isTag(c, 0)) yield c.fields().size() == 1 ? value(optional.elemType(), c.fields().getFirst()) : Verdict.REJECT;
                if (isTag(c, 1)) yield of(c.fields().isEmpty());
                undeclaredDenseTag = true;
                yield Verdict.REJECT;
            }
            case PirType.ListType list -> {
                if (!(data instanceof PlutusData.ListData l)) yield Verdict.REJECT;
                Verdict all = Verdict.ACCEPT;
                for (var item : l.items()) all = both(all, value(list.elemType(), item));
                yield all;
            }
            case PirType.MapType map -> {
                if (!(data instanceof PlutusData.MapData m)) yield Verdict.REJECT;
                Verdict all = Verdict.ACCEPT;
                for (var entry : m.entries())
                    all = both(all, both(value(map.keyType(), entry.key()), value(map.valueType(), entry.value())));
                yield all;
            }
            case PirType.RecordType record -> data instanceof PlutusData.ConstrData c && isTag(c, 0)
                    ? fields(record.fields(), c.fields()) : Verdict.REJECT;
            case PirType.SumType sum -> data instanceof PlutusData.ConstrData c ? sum(sum, c) : Verdict.REJECT;
            default -> throw new IllegalArgumentException("No strict boundary is defined for " + type);
        };
    }

    private Verdict sum(PirType.SumType sum, PlutusData.ConstrData data) {
        boolean first = true, declared = false;
        Verdict result = Verdict.REJECT;
        for (var constructor : sum.constructors()) {
            if (!isTag(data, constructor.tag())) continue;
            declared = true;
            Verdict verdict = fields(constructor.fields(), data.fields());
            if (first && verdict == Verdict.ACCEPT) return Verdict.ACCEPT;
            // A later constructor with the same tag, after one that did not accept: ADR-015 does not say (item 11).
            if (verdict != Verdict.REJECT) result = Verdict.UNSPECIFIED;
            first = false;
        }
        if (!declared && isDense(sum)) undeclaredDenseTag = true;
        return result;
    }

    private Verdict fields(List<PirType.Field> declared, List<PlutusData> values) {
        if (declared.size() != values.size()) return Verdict.REJECT;
        Verdict all = Verdict.ACCEPT;
        for (int i = 0; i < declared.size(); i++) all = both(all, value(declared.get(i).type(), values.get(i)));
        return all;
    }

    /** Tags {@code 0..n-1} in order, with {@code n >= 2}: ADR-079 D3's dense sum. */
    public static boolean isDense(PirType.SumType sum) {
        var constructors = sum.constructors();
        if (constructors.size() < 2) return false;
        for (int i = 0; i < constructors.size(); i++) if (constructors.get(i).tag() != i) return false;
        return true;
    }

    private PirType resolve(PirType type) {
        if (!(type instanceof PirType.NamedTypeRef ref)) return type;
        PirType definition = named.get(ref.stableId());
        if (definition == null) throw new IllegalArgumentException("No definition of " + ref.stableId());
        return definition;
    }

    private static boolean isTag(PlutusData.ConstrData data, int tag) {
        return data.constructorTag().equals(BigInteger.valueOf(tag));
    }

    private static Verdict of(boolean accepted) {
        return accepted ? Verdict.ACCEPT : Verdict.REJECT;
    }

    private static Verdict both(Verdict left, Verdict right) {
        if (left == Verdict.REJECT || right == Verdict.REJECT) return Verdict.REJECT;
        return left == Verdict.UNSPECIFIED || right == Verdict.UNSPECIFIED ? Verdict.UNSPECIFIED : Verdict.ACCEPT;
    }

    static boolean wellFormedUtf8(byte[] bytes) {
        try {
            StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes));
            return true;
        } catch (CharacterCodingException e) {
            return false;
        }
    }
}

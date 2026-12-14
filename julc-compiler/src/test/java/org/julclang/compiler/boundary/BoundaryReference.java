package org.julclang.compiler.boundary;

import org.julclang.core.recursion.Trampoline;
import java.util.function.Supplier;
import org.julclang.compiler.pir.PirType;
import org.julclang.core.PlutusData;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * What a {@code strict-data-v1} datum or redeemer boundary accepts, as plain Java over {@link PlutusData}: the third
 * checker of ADR-079's boundary oracle (V3). It is written from verification ADR-015 ("Strict schema semantics") and the
 * PV11 operand limits, and deliberately shares nothing with {@code StrictBoundaryGenerator}: no UPLC, no builtins. It
 * says what is accepted, never how a rejection is reported. Of a rejection it also says which failure the checkers reach
 * first, in the order written at {@link #decide(Map, List, List)}: ADR-079 I4's exception is judged by that alone.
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

    /** What a rejection is: I4's undeclared tag of a dense sum, Bool or Optional, or anything else. */
    public enum Failure { UNDECLARED_DENSE_TAG, OTHER }

    /**
     * A verdict and, of a rejection, the first failure the checkers reach (see {@link #decide(Map, List, List)}).
     * {@code first} is never null for {@link Verdict#REJECT} and is null otherwise: a failure that a later alternative
     * of the same tag recovered from is not kept (review CX-R5).
     */
    public record Decision(Verdict verdict, Failure first, int root, BigInteger tag, int branches, boolean dispatcher) {
        /**
         * Whether ADR-079 I4's exception may explain a difference of failure texts: only the first failure reached counts,
         * and only in a root that D3 writes as functions. A root that keeps today's dispatcher whole (two types that reach
         * each other, or a sum with two constructors of one tag) fails exactly as today (Codex CX-R17).
         */
        public boolean firstFailureIsUndeclaredDenseTag() {
            return verdict == Verdict.REJECT && first == Failure.UNDECLARED_DENSE_TAG && !dispatcher;
        }

        /** The Java VM's text for the case that an undeclared dense tag fails at: this tag, of this many branches. */
        public String caseText() {
            return "Case: tag " + tag + " out of range for " + branches + " branches";
        }
    }

    /**
     * Whether D3 leaves the check of {@code root} as today's dispatcher, written from ADR-079 D3's text and not from the
     * compiler: any two of its types reach each other (a type that reads itself directly is a fixpoint and does not
     * count), or a sum in it has two constructors of one tag. Types are told apart by their stable ids, never by whether
     * their definitions are equal or one object: two names of equal definitions that read each other reach each other
     * (Codex CX-R22). A type written in place has no name and is on no cycle but through a name.
     */
    public static boolean keepsDispatcher(Map<String, PirType> named, PirType root) {
        return new BoundaryReference(named).keeps(root);
    }

    /** A type being read by {@link #keeps}: its stable id if it was reached by name, and its children still to read. */
    private static final class Reading {
        final PirType inline;
        final String name;
        final List<PirType> children;
        int next;

        Reading(PirType inline, String name, List<PirType> children) {
            this.inline = inline;
            this.name = name;
            this.children = children;
        }
    }

    /**
     * One walk on the heap, which reads a named type once and a type written in place once (Codex CX-R33). A type in
     * place is remembered when it has been read to the end, and not before: one still being read is read again, since a
     * name below it may be on the path this time; it has no cycle of its own, so that ends.
     */
    private boolean keeps(PirType root) {
        var onPath = new java.util.HashSet<String>();
        var read = new java.util.HashSet<String>();
        java.util.Set<PirType> readInPlace = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        var stack = new ArrayList<Reading>();
        PirType declared = root;
        String reader = null;
        while (true) {
            // Enter declared, which the named type reader reads directly (null: a type in place does).
            String name = declared instanceof PirType.NamedTypeRef ref ? ref.stableId() : null;
            boolean skip;
            if (name != null) {
                if (name.equals(reader)) skip = true; // a fixpoint
                else if (onPath.contains(name)) return true; // two types that reach each other
                else skip = !read.add(name);
            } else {
                skip = readInPlace.contains(declared);
            }
            if (!skip) {
                PirType type = resolve(declared);
                List<PirType> children = switch (type) {
                    case PirType.RecordType record -> record.fields().stream().map(PirType.Field::type).toList();
                    case PirType.SumType sum -> {
                        if (sum.constructors().stream().map(PirType.Constructor::tag).distinct().count() < sum.constructors().size()) yield null;
                        yield sum.constructors().stream().flatMap(c -> c.fields().stream()).map(PirType.Field::type).toList();
                    }
                    case PirType.ListType list -> List.of(list.elemType());
                    case PirType.MapType map -> List.of(map.keyType(), map.valueType());
                    case PirType.OptionalType optional -> List.of(optional.elemType());
                    default -> List.of();
                };
                if (children == null) return true; // two constructors of one tag
                if (name != null) onPath.add(name);
                stack.add(new Reading(name == null ? declared : null, name, children));
            }
            // The next child of the innermost type still being read.
            while (!stack.isEmpty() && stack.getLast().next == stack.getLast().children.size()) {
                var ended = stack.removeLast();
                if (ended.name != null) onPath.remove(ended.name);
                else readInPlace.add(ended.inline);
            }
            if (stack.isEmpty()) return false;
            var reading = stack.getLast();
            declared = reading.children.get(reading.next++);
            reader = reading.name;
        }
    }

    private final Map<String, PirType> named;

    private BoundaryReference(Map<String, PirType> named) {
        this.named = named;
    }

    /**
     * What one value, or one run of values, comes to: the verdict and, of a rejection only, the failure that ends the
     * decode there. A failure belongs to the value that rejects and travels up with the rejection; it is never kept
     * beside a verdict that is not a rejection (review CX-R5: an alternative that rejects and that a later alternative
     * of the same tag recovers from has ended nothing, and its failure must not explain a later, unrelated rejection).
     */
    private record Result(Verdict verdict, Failure failure, BigInteger tag, int branches) {
        static final Result ACCEPT = new Result(Verdict.ACCEPT, null, null, 0);
        static final Result UNSPECIFIED = new Result(Verdict.UNSPECIFIED, null, null, 0);

        Result {
            if ((verdict == Verdict.REJECT) != (failure != null))
                throw new IllegalStateException("a rejection without a failure, or a failure without one: " + verdict + ", " + failure);
            if ((failure == Failure.UNDECLARED_DENSE_TAG) != (tag != null)) throw new IllegalStateException("an undeclared tag is named");
        }

        static Result reject(Failure failure) {
            if (failure == Failure.UNDECLARED_DENSE_TAG) throw new IllegalArgumentException("which tag, of how many?");
            return new Result(Verdict.REJECT, failure, null, 0);
        }

        /** An undeclared tag of a Bool, an Optional or a dense sum: the tag given, and how many alternatives there are. */
        static Result undeclared(BigInteger tag, int branches) {
            return new Result(Verdict.REJECT, Failure.UNDECLARED_DENSE_TAG, tag, branches);
        }

        static Result of(boolean accepted) {
            return accepted ? ACCEPT : reject(Failure.OTHER);
        }

        boolean rejects() {
            return verdict == Verdict.REJECT;
        }

        /** This, and then {@code next}, which is read only if this does not reject: the first rejection is the result. */
        Result then(Result next) {
            if (rejects()) return this;
            if (next.rejects()) return next;
            return verdict == Verdict.UNSPECIFIED || next.verdict == Verdict.UNSPECIFIED ? UNSPECIFIED : ACCEPT;
        }
    }

    /**
     * The verdict on several roots, given in the order the route checks them, and the first failure reached.
     * <p>
     * The order is the one part of the checkers this decoder follows, and only to say which failure is met first (review
     * P2-6): I4 lets a failure text differ only where the failure reached first is an undeclared tag of a dense sum, Bool or
     * Optional. A root after one that rejects is not read. Within a value: the constructor tag; then the fields present, in
     * order, to the first that rejects; then the field count. An Optional's {@code Some} likewise reads its first field
     * before its count. A list's items, and a map's keys and values entry by entry, are read to the first that rejects.
     * <p>
     * The failure reported is the one of the rejection that decides the verdict, and of nothing else: see {@link Result}
     * and {@link #sum(PirType.SumType, PlutusData.ConstrData)}.
     */
    public static Decision decide(Map<String, PirType> named, List<PirType> types, List<PlutusData> roots) {
        if (types.size() != roots.size()) throw new IllegalArgumentException("a type for each root");
        var reference = new BoundaryReference(named);
        Result result = Result.ACCEPT;
        int root = -1;
        for (int i = 0; i < types.size() && !result.rejects(); i++) {
            result = result.then(reference.value(types.get(i), roots.get(i)));
            if (result.rejects()) root = i;
        }
        return new Decision(result.verdict(), result.failure(), root, result.tag(), result.branches(),
                root >= 0 && keepsDispatcher(named, types.get(root)));
    }

    public static Decision decide(PirType type, Map<String, PirType> named, PlutusData data) {
        return decide(named, List.of(type), List.of(data));
    }

    public static Verdict verdict(PirType type, Map<String, PirType> named, PlutusData data) {
        return decide(type, named, data).verdict();
    }

    /**
     * The decode of one value. It runs on the heap ({@link Trampoline}): a value nests as deeply as its type lets it, and
     * an oracle must not fail where the checkers do not (Codex CX-R33).
     */
    private Result value(PirType declared, PlutusData data) {
        return read(declared, data).run();
    }

    /** The steps in order, each read only if none before it rejects: the first rejection is the result ({@link Result#then}). */
    private static Trampoline<Result> inOrder(List<Supplier<Trampoline<Result>>> steps, int from, Result all) {
        if (from == steps.size() || all.rejects()) return Trampoline.done(all);
        return Trampoline.defer(steps.get(from)).then(next -> inOrder(steps, from + 1, all.then(next)));
    }

    /**
     * What each value read as each type came to: the decode of a value as a type depends on nothing else, and the
     * constructors of one tag in a sum read the same fields as the same types (Codex CX-R42). By the objects, as a memo.
     */
    private final Map<PlutusData, Map<PirType, Result>> decoded = new java.util.IdentityHashMap<>();

    private Trampoline<Result> read(PirType declared, PlutusData data) {
        PirType type = resolve(declared);
        Result known = decoded.getOrDefault(data, Map.of()).get(type);
        if (known != null) return Trampoline.done(known);
        return decode(type, data).map(result -> {
            decoded.computeIfAbsent(data, _ -> new java.util.IdentityHashMap<>()).put(type, result);
            return result;
        });
    }

    private Trampoline<Result> decode(PirType type, PlutusData data) {
        return switch (type) {
            case PirType.DataType _ -> Trampoline.done(Result.ACCEPT);
            case PirType.IntegerType _ -> Trampoline.done(Result.of(data instanceof PlutusData.IntData));
            case PirType.ByteStringType _ -> Trampoline.done(Result.of(data instanceof PlutusData.BytesData b && b.size() <= BYTE_STRING_LIMIT));
            case PirType.StringType _ -> Trampoline.done(Result.of(data instanceof PlutusData.BytesData b && b.size() <= BYTE_STRING_LIMIT
                    && wellFormedUtf8(b.value())));
            case PirType.UnitType _ -> Trampoline.done(Result.of(data instanceof PlutusData.ConstrData c && isTag(c, 0) && c.fields().isEmpty()));
            case PirType.BoolType _ -> {
                if (!(data instanceof PlutusData.ConstrData c)) yield Trampoline.done(Result.reject(Failure.OTHER));
                if (!isTag(c, 0) && !isTag(c, 1)) yield Trampoline.done(Result.undeclared(c.constructorTag(), 2));
                yield Trampoline.done(Result.of(c.fields().isEmpty()));
            }
            case PirType.OptionalType optional -> {
                if (!(data instanceof PlutusData.ConstrData c)) yield Trampoline.done(Result.reject(Failure.OTHER));
                if (isTag(c, 0)) yield fields(List.of(new PirType.Field("value", optional.elemType())), c.fields());
                if (isTag(c, 1)) yield Trampoline.done(Result.of(c.fields().isEmpty()));
                yield Trampoline.done(Result.undeclared(c.constructorTag(), 2));
            }
            case PirType.ListType list -> {
                if (!(data instanceof PlutusData.ListData l)) yield Trampoline.done(Result.reject(Failure.OTHER));
                var steps = new ArrayList<Supplier<Trampoline<Result>>>();
                for (var item : l.items()) steps.add(() -> read(list.elemType(), item));
                yield inOrder(steps, 0, Result.ACCEPT);
            }
            case PirType.MapType map -> {
                if (!(data instanceof PlutusData.MapData m)) yield Trampoline.done(Result.reject(Failure.OTHER));
                var steps = new ArrayList<Supplier<Trampoline<Result>>>();
                for (var entry : m.entries()) {
                    steps.add(() -> read(map.keyType(), entry.key()));
                    steps.add(() -> read(map.valueType(), entry.value()));
                }
                yield inOrder(steps, 0, Result.ACCEPT);
            }
            case PirType.RecordType record -> data instanceof PlutusData.ConstrData c && isTag(c, 0)
                    ? fields(record.fields(), c.fields()) : Trampoline.done(Result.reject(Failure.OTHER));
            case PirType.SumType sum -> data instanceof PlutusData.ConstrData c ? sum(sum, c) : Trampoline.done(Result.reject(Failure.OTHER));
            default -> throw new IllegalArgumentException("No strict boundary is defined for " + type);
        };
    }

    /**
     * A sum's alternatives carrying the value's tag, each judged apart with its own failure (review CX-R5).
     * <ul>
     *   <li>One alternative carries the tag: its result, with its failure if it rejects.</li>
     *   <li>None does: a rejection, by an undeclared tag of a dense sum or otherwise.</li>
     *   <li>Several do, and the first accepts: accepted. The first does not and a later one does not reject: no answer
     *       (item 11), and <b>no failure</b>; what the first one rejected by ended nothing.</li>
     *   <li>Several do, and all reject: a rejection. Which alternative's failure ends the decode depends on whether an
     *       earlier one fails or answers false, which this decoder does not model. So the failure is I4's undeclared
     *       dense tag only if it is that of <b>every</b> alternative tried, and is otherwise {@link Failure#OTHER}, which
     *       allows no difference of failure texts.</li>
     * </ul>
     */
    private Trampoline<Result> sum(PirType.SumType sum, PlutusData.ConstrData data) {
        var alternatives = new ArrayList<PirType.Constructor>();
        for (var constructor : sum.constructors()) if (isTag(data, constructor.tag())) alternatives.add(constructor);
        if (alternatives.isEmpty())
            return Trampoline.done(isDense(sum) ? Result.undeclared(data.constructorTag(), sum.constructors().size()) : Result.reject(Failure.OTHER));
        // The first alternative of the tag that accepts is the answer, as in today's chain: the others are not read then.
        return fields(alternatives.getFirst().fields(), data.fields()).then(first -> first.verdict() == Verdict.ACCEPT || alternatives.size() == 1
                ? Trampoline.done(first) : others(alternatives, data, first));
    }

    private Trampoline<Result> others(List<PirType.Constructor> alternatives, PlutusData.ConstrData data, Result first) {
        return Trampoline.each(alternatives.subList(1, alternatives.size()),
                constructor -> Trampoline.defer(() -> fields(constructor.fields(), data.fields()))).map(rest -> {
            var tried = new ArrayList<Result>(List.of(first));
            tried.addAll(rest);
            // A later constructor with the same tag, after one that did not accept: ADR-015 does not say (item 11).
            if (!tried.stream().allMatch(Result::rejects)) return Result.UNSPECIFIED;
            return tried.stream().allMatch(r -> r.failure() == Failure.UNDECLARED_DENSE_TAG) ? tried.getFirst() : Result.reject(Failure.OTHER);
        });
    }

    /**
     * The fields in order, as both checkers read them: each field present is judged until one rejects, and then a count
     * that differs rejects. A field read before the count is known can meet I4's undeclared dense tag (review FB-D3-2), so
     * the shared prefix is walked first; nothing after a rejection is, as neither checker reads it.
     */
    private Trampoline<Result> fields(List<PirType.Field> declared, List<PlutusData> values) {
        var steps = new ArrayList<Supplier<Trampoline<Result>>>();
        for (int i = 0; i < Math.min(declared.size(), values.size()); i++) {
            int index = i;
            steps.add(() -> read(declared.get(index).type(), values.get(index)));
        }
        return inOrder(steps, 0, Result.ACCEPT).map(all -> all.rejects() ? all
                : declared.size() != values.size() ? Result.reject(Failure.OTHER) : all);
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

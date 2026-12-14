package org.julclang.compiler.boundary;

import org.julclang.compiler.pir.PirType;
import org.julclang.core.PlutusData;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Random boundary type graphs, {@code Data} for them, single mutations of that {@code Data}, and the Java source that
 * declares the same types (ADR-079 V3). Everything is a function of the {@link Random} given.
 */
final class BoundarySchemas {
    static final PirType INT = new PirType.IntegerType();
    static final PirType BYTES = new PirType.ByteStringType();
    static final PirType STRING = new PirType.StringType();
    static final PirType BOOL = new PirType.BoolType();
    static final PirType UNIT = new PirType.UnitType();
    static final PirType DATA = new PirType.DataType();
    static final BigInteger INTEGER_LIMIT = BigInteger.ONE.shiftLeft(262143);
    static final List<BigInteger> ODD_TAGS = List.of(BigInteger.valueOf(-1), BigInteger.ONE.shiftLeft(32),
            BigInteger.ONE.shiftLeft(63), BigInteger.ONE.shiftLeft(64));
    private static final int INFINITE = 1_000_000;

    /** What a generated graph may contain. Java sources have no unit type and number their variants 0, 1, 2, ... */
    enum Profile { JAVA, GENERIC }

    /**
     * A type graph with a datum and a redeemer root. {@code named} are the definitions a producer declares: every record,
     * and every sum with tags 0..n-1. The generic backend refuses a named sum with other tags (JULC0050), so a sparse or
     * duplicate-tag sum is only ever written in place. {@code all} has those too.
     */
    record Schema(Map<String, PirType> named, Map<String, PirType> all, PirType datum, PirType redeemer,
                  Map<String, Integer> heights, boolean recursive) {
        Schema(Map<String, PirType> named, PirType datum, PirType redeemer) {
            this(named, named, datum, redeemer, BoundarySchemas.heights(named), false);
        }

        PirType resolve(PirType type) {
            return type instanceof PirType.NamedTypeRef ref ? named.get(ref.stableId()) : type;
        }

        boolean hasDuplicateTags() {
            return all.values().stream().anyMatch(t -> t instanceof PirType.SumType s
                    && s.constructors().stream().map(PirType.Constructor::tag).distinct().count() < s.constructors().size());
        }

        boolean hasSparseTags() {
            return all.values().stream().anyMatch(t -> t instanceof PirType.SumType s && !BoundaryReference.isDense(s)
                    && s.constructors().size() > 1);
        }
    }

    // ---- types ----

    private final Random random;
    private final Profile profile;
    private final Map<String, PirType> named = new LinkedHashMap<>();
    private final Map<String, PirType> all = new LinkedHashMap<>();
    private final Map<String, PirType.NamedKind> kinds = new LinkedHashMap<>();
    private boolean recursive;
    private int next;

    private BoundarySchemas(Random random, Profile profile) {
        this.random = random;
        this.profile = profile;
    }

    /** A schema whose every type has a finite value, or null if this draw has none (an unproductive cycle). */
    static Schema schema(Random random, Profile profile, RootKind datumKind, RootKind redeemerKind) {
        var generator = new BoundarySchemas(random, profile);
        PirType datum = generator.root(datumKind);
        PirType redeemer = generator.root(redeemerKind);
        var heights = heights(generator.all);
        var schema = new Schema(new LinkedHashMap<>(generator.named), new LinkedHashMap<>(generator.all), datum, redeemer,
                heights, generator.recursive);
        return heights.values().stream().anyMatch(height -> height >= INFINITE) ? null : schema;
    }

    enum RootKind { RECORD, SUM, PRIMITIVE, LIST, MAP, OPTIONAL, ANY }

    private PirType root(RootKind kind) {
        return switch (kind) {
            case RECORD -> record(3, true);
            case SUM -> sum(3);
            case PRIMITIVE -> leaf();
            case LIST -> new PirType.ListType(type(2));
            case MAP -> new PirType.MapType(key(), type(2));
            case OPTIONAL -> new PirType.OptionalType(type(2));
            case ANY -> type(3);
        };
    }

    private PirType leaf() {
        int choices = profile == Profile.GENERIC ? 6 : 5;
        return switch (random.nextInt(choices)) {
            case 0 -> INT;
            case 1 -> BYTES;
            case 2 -> STRING;
            case 3 -> BOOL;
            case 4 -> DATA;
            default -> UNIT;
        };
    }

    private PirType key() {
        return switch (random.nextInt(3)) {
            case 0 -> INT;
            case 1 -> BYTES;
            default -> type(1);
        };
    }

    private PirType type(int depth) {
        if (depth <= 0) return !kinds.isEmpty() && random.nextInt(4) == 0 ? reference() : leaf();
        return switch (random.nextInt(12)) {
            case 0, 1, 2 -> leaf();
            case 3, 4 -> new PirType.ListType(type(depth - 1));
            case 5 -> new PirType.MapType(key(), type(depth - 1));
            case 6 -> new PirType.OptionalType(type(depth - 1));
            case 7, 8 -> record(depth - 1, false);
            case 9, 10 -> sum(depth - 1);
            default -> kinds.isEmpty() ? leaf() : reference();
        };
    }

    /** A reference to a type declared before, finished or not: sharing, recursion and mutual recursion. */
    private PirType reference() {
        var ids = new ArrayList<>(kinds.keySet());
        String id = ids.get(random.nextInt(ids.size()));
        PirType reference = new PirType.NamedTypeRef(id, id, kinds.get(id));
        if (named.containsKey(id)) return reference;
        // A type still being declared: recursion. Mostly through a container, so that most draws have a finite value.
        recursive = true;
        return switch (random.nextInt(6)) {
            case 0, 1 -> new PirType.ListType(reference);
            case 2 -> new PirType.OptionalType(reference);
            case 3 -> new PirType.MapType(INT, reference);
            default -> reference;
        };
    }

    private PirType record(int depth, boolean root) {
        String id = "R" + next++;
        kinds.put(id, PirType.NamedKind.RECORD);
        int count = random.nextInt(8) == 0 ? 8 + random.nextInt(8) : random.nextInt(5);
        if (root && count == 0) count = 1 + random.nextInt(3);
        var definition = new PirType.RecordType(id, fields(count, depth));
        named.put(id, definition);
        all.put(id, definition);
        return random.nextBoolean() ? definition : new PirType.NamedTypeRef(id, id, PirType.NamedKind.RECORD);
    }

    private PirType sum(int depth) {
        String id = "S" + next++;
        int count = random.nextInt(6) == 0 ? 5 + random.nextInt(8) : 1 + random.nextInt(4);
        // 0 dense, 1 sparse, 2 duplicate tags. Java variants are always dense. Only a dense sum has a name to refer to.
        int shape = profile == Profile.JAVA ? 0 : List.of(0, 0, 1, 1, 2).get(random.nextInt(5));
        if (shape == 0) kinds.put(id, PirType.NamedKind.SUM);
        var constructors = new ArrayList<PirType.Constructor>();
        int tag = shape == 1 && random.nextBoolean() ? 1 + random.nextInt(3) : 0;
        for (int i = 0; i < count; i++) {
            constructors.add(new PirType.Constructor(id + "_" + i, tag, fields(random.nextInt(4), depth)));
            tag += switch (shape) {
                case 1 -> random.nextInt(3) == 0 ? 2 + random.nextInt(3) : 1;
                case 2 -> random.nextInt(3) == 0 ? 0 : 1;
                default -> 1;
            };
        }
        // A duplicate of the first tag at the end as well: the two alternatives are then not adjacent.
        if (shape == 2 && random.nextInt(3) == 0)
            constructors.add(new PirType.Constructor(id + "_" + count, constructors.getFirst().tag(),
                    fields(random.nextInt(4), depth)));
        var definition = new PirType.SumType(id, constructors);
        all.put(id, definition);
        if (shape != 0) return definition;
        named.put(id, definition);
        return random.nextBoolean() ? definition : new PirType.NamedTypeRef(id, id, PirType.NamedKind.SUM);
    }

    private List<PirType.Field> fields(int count, int depth) {
        var fields = new ArrayList<PirType.Field>();
        for (int i = 0; i < count; i++) fields.add(new PirType.Field("f" + i, type(depth)));
        return fields;
    }

    // ---- heights: the least depth of a value, so that generation ends ----

    static Map<String, Integer> heights(Map<String, PirType> named) {
        var heights = new LinkedHashMap<String, Integer>();
        for (var id : named.keySet()) heights.put(id, INFINITE);
        for (boolean changed = true; changed; ) {
            changed = false;
            for (var entry : named.entrySet()) {
                int height = definitionHeight(entry.getValue(), heights);
                if (height < heights.get(entry.getKey())) {
                    heights.put(entry.getKey(), height);
                    changed = true;
                }
            }
        }
        return heights;
    }

    private static int definitionHeight(PirType type, Map<String, Integer> heights) {
        return switch (type) {
            case PirType.RecordType record -> fieldsHeight(record.fields(), heights);
            case PirType.SumType sum -> sum.constructors().stream()
                    .mapToInt(c -> fieldsHeight(c.fields(), heights)).min().orElse(INFINITE);
            default -> throw new IllegalStateException();
        };
    }

    private static int fieldsHeight(List<PirType.Field> fields, Map<String, Integer> heights) {
        int most = 0;
        for (var field : fields) most = Math.max(most, typeHeight(field.type(), heights));
        return Math.min(INFINITE, 1 + most);
    }

    private static int typeHeight(PirType type, Map<String, Integer> heights) {
        return switch (type) {
            case PirType.NamedTypeRef ref -> heights.get(ref.stableId());
            case PirType.RecordType record -> heights.get(record.name());
            case PirType.SumType sum -> heights.get(sum.name());
            case PirType.ListType _, PirType.MapType _, PirType.OptionalType _ -> 1;
            default -> 0;
        };
    }

    static int height(PirType type, Schema schema) {
        return typeHeight(type, schema.heights());
    }

    // ---- well-formed Data ----

    static PlutusData value(PirType declared, Schema schema, int budget, Random random) {
        PirType type = schema.resolve(declared);
        return switch (type) {
            case PirType.IntegerType _ -> new PlutusData.IntData(switch (random.nextInt(40)) {
                case 0 -> INTEGER_LIMIT;
                case 1 -> INTEGER_LIMIT.subtract(BigInteger.ONE);
                case 2 -> INTEGER_LIMIT.negate();
                case 3 -> INTEGER_LIMIT.negate().subtract(BigInteger.ONE);
                default -> BigInteger.valueOf(random.nextInt(9) - 4);
            });
            case PirType.ByteStringType _ -> new PlutusData.BytesData(
                    new byte[random.nextInt(60) == 0 ? BoundaryReference.BYTE_STRING_LIMIT : random.nextInt(4)]);
            case PirType.StringType _ -> new PlutusData.BytesData(random.nextInt(60) == 0
                    ? "a".repeat(BoundaryReference.BYTE_STRING_LIMIT).getBytes()
                    : List.of("", "ab", "hé", "€😀").get(random.nextInt(4))
                            .getBytes(StandardCharsets.UTF_8));
            case PirType.BoolType _ -> constr(random.nextInt(2), List.of());
            case PirType.UnitType _ -> constr(0, List.of());
            case PirType.DataType _ -> arbitrary(random, 2);
            case PirType.ListType list -> {
                var items = new ArrayList<PlutusData>();
                for (int n = budget <= 0 ? 0 : random.nextInt(3); n > 0; n--)
                    items.add(value(list.elemType(), schema, budget - 1, random));
                yield new PlutusData.ListData(items);
            }
            case PirType.MapType map -> {
                var entries = new ArrayList<PlutusData.Pair>();
                for (int n = budget <= 0 ? 0 : random.nextInt(3); n > 0; n--)
                    entries.add(new PlutusData.Pair(value(map.keyType(), schema, budget - 1, random),
                            value(map.valueType(), schema, budget - 1, random)));
                yield new PlutusData.MapData(entries);
            }
            case PirType.OptionalType optional -> budget > 0 && random.nextBoolean()
                    ? constr(0, List.of(value(optional.elemType(), schema, budget - 1, random))) : constr(1, List.of());
            case PirType.RecordType record -> constr(0, values(record.fields(), schema, budget, random));
            case PirType.SumType sum -> {
                var constructors = sum.constructors();
                PirType.Constructor chosen = constructors.get(random.nextInt(constructors.size()));
                if (budget <= 0 || fieldsHeight(chosen.fields(), schema.heights()) >= INFINITE)
                    for (var constructor : constructors)
                        if (fieldsHeight(constructor.fields(), schema.heights())
                                < fieldsHeight(chosen.fields(), schema.heights())) chosen = constructor;
                yield constr(chosen.tag(), values(chosen.fields(), schema, budget, random));
            }
            default -> throw new IllegalStateException(type.toString());
        };
    }

    private static List<PlutusData> values(List<PirType.Field> fields, Schema schema, int budget, Random random) {
        return fields.stream().map(f -> value(f.type(), schema, budget - 1, random)).toList();
    }

    static PlutusData constr(long tag, List<PlutusData> fields) {
        return new PlutusData.ConstrData(BigInteger.valueOf(tag), fields);
    }

    static PlutusData arbitrary(Random random, int depth) {
        return switch (random.nextInt(depth <= 0 ? 2 : 5)) {
            case 0 -> new PlutusData.IntData(BigInteger.valueOf(random.nextInt(7)));
            case 1 -> new PlutusData.BytesData(new byte[random.nextInt(3)]);
            case 2 -> new PlutusData.ListData(List.of(arbitrary(random, depth - 1)));
            case 3 -> new PlutusData.MapData(List.of(new PlutusData.Pair(arbitrary(random, depth - 1),
                    arbitrary(random, depth - 1))));
            default -> constr(random.nextInt(4), random.nextBoolean() ? List.of() : List.of(arbitrary(random, depth - 1)));
        };
    }

    // ---- one mutation ----

    enum Mutation {
        WRONG_KIND, WRONG_TAG, ODD_TAG, WRONG_CONSTRUCTOR, SHORT_FIELDS, LONG_FIELDS, OVERSIZE_BYTES, INVALID_UTF8,
        DUPLICATE_ENTRY, EXTRA_ITEM
    }

    /** {@code data} changed at exactly one node, and how. */
    record Mutated(PlutusData data, Mutation mutation) { }

    /** A value of {@code type} mutated at one node chosen evenly among the nodes its type describes. */
    static Mutated mutate(PirType type, Schema schema, PlutusData data, Random random) {
        int nodes = new Walk(schema, random, -1).walk(type, data).count;
        var walk = new Walk(schema, random, random.nextInt(nodes));
        PlutusData mutated = walk.walk(type, data).result;
        return new Mutated(mutated, walk.applied);
    }

    private static final class Walk {
        private final Schema schema;
        private final Random random;
        private final int target;
        private int count;
        private PlutusData result;
        private Mutation applied;

        Walk(Schema schema, Random random, int target) {
            this.schema = schema;
            this.random = random;
            this.target = target;
        }

        Walk walk(PirType type, PlutusData data) {
            result = visit(type, data);
            return this;
        }

        private PlutusData visit(PirType declared, PlutusData data) {
            PirType type = schema.resolve(declared);
            if (count++ == target) return change(type, data);
            return switch (type) {
                case PirType.ListType list when data instanceof PlutusData.ListData l ->
                        new PlutusData.ListData(l.items().stream().map(item -> visit(list.elemType(), item)).toList());
                case PirType.MapType map when data instanceof PlutusData.MapData m ->
                        new PlutusData.MapData(m.entries().stream().map(e -> new PlutusData.Pair(
                                visit(map.keyType(), e.key()), visit(map.valueType(), e.value()))).toList());
                case PirType.OptionalType optional when data instanceof PlutusData.ConstrData c
                        && c.fields().size() == 1 -> new PlutusData.ConstrData(c.constructorTag(),
                        List.of(visit(optional.elemType(), c.fields().getFirst())));
                case PirType.RecordType record when data instanceof PlutusData.ConstrData c
                        && c.fields().size() == record.fields().size() -> visitFields(record.fields(), c);
                case PirType.SumType sum when data instanceof PlutusData.ConstrData c -> {
                    for (var constructor : sum.constructors())
                        if (c.constructorTag().equals(BigInteger.valueOf(constructor.tag()))
                                && constructor.fields().size() == c.fields().size()
                                && BoundaryReference.verdict(new PirType.RecordType("#fields", constructor.fields()),
                                        schema.named(), constr(0, c.fields())) == BoundaryReference.Verdict.ACCEPT)
                            yield visitFields(constructor.fields(), c);
                    yield data;
                }
                default -> data;
            };
        }

        private PlutusData visitFields(List<PirType.Field> fields, PlutusData.ConstrData data) {
            var values = new ArrayList<PlutusData>();
            for (int i = 0; i < fields.size(); i++) values.add(visit(fields.get(i).type(), data.fields().get(i)));
            return new PlutusData.ConstrData(data.constructorTag(), values);
        }

        private PlutusData change(PirType type, PlutusData data) {
            var choices = new ArrayList<Mutation>(List.of(Mutation.WRONG_KIND));
            if (data instanceof PlutusData.ConstrData c) {
                choices.addAll(List.of(Mutation.WRONG_TAG, Mutation.ODD_TAG, Mutation.LONG_FIELDS, Mutation.LONG_FIELDS));
                if (!c.fields().isEmpty()) choices.addAll(List.of(Mutation.SHORT_FIELDS, Mutation.SHORT_FIELDS));
                if (type instanceof PirType.SumType || type instanceof PirType.OptionalType)
                    choices.addAll(List.of(Mutation.WRONG_CONSTRUCTOR, Mutation.WRONG_CONSTRUCTOR));
            }
            if (type instanceof PirType.ByteStringType || type instanceof PirType.StringType)
                choices.addAll(List.of(Mutation.OVERSIZE_BYTES, Mutation.OVERSIZE_BYTES));
            if (type instanceof PirType.StringType) choices.add(Mutation.INVALID_UTF8);
            if (data instanceof PlutusData.MapData m && !m.entries().isEmpty()) choices.add(Mutation.DUPLICATE_ENTRY);
            if (data instanceof PlutusData.ListData || data instanceof PlutusData.MapData) choices.add(Mutation.EXTRA_ITEM);
            applied = choices.get(random.nextInt(choices.size()));
            return switch (applied) {
                case WRONG_KIND -> otherKind(data);
                case WRONG_TAG -> {
                    var c = (PlutusData.ConstrData) data;
                    int declared = type instanceof PirType.SumType s
                            ? s.constructors().stream().mapToInt(PirType.Constructor::tag).max().orElse(0) : 1;
                    BigInteger tag = BigInteger.valueOf(random.nextInt(declared + 3));
                    yield new PlutusData.ConstrData(tag.equals(c.constructorTag()) ? tag.add(BigInteger.ONE) : tag, c.fields());
                }
                case ODD_TAG -> new PlutusData.ConstrData(ODD_TAGS.get(random.nextInt(ODD_TAGS.size())),
                        ((PlutusData.ConstrData) data).fields());
                case WRONG_CONSTRUCTOR -> {
                    var c = (PlutusData.ConstrData) data;
                    if (type instanceof PirType.SumType sum) {
                        var other = sum.constructors().get(random.nextInt(sum.constructors().size()));
                        yield constr(other.tag(), c.fields());
                    }
                    yield new PlutusData.ConstrData(BigInteger.ONE.subtract(c.constructorTag()), c.fields());
                }
                case SHORT_FIELDS -> {
                    var c = (PlutusData.ConstrData) data;
                    yield new PlutusData.ConstrData(c.constructorTag(), c.fields().subList(0, c.fields().size() - 1));
                }
                case LONG_FIELDS -> {
                    var c = (PlutusData.ConstrData) data;
                    var fields = new ArrayList<>(c.fields());
                    fields.add(fields.isEmpty() || random.nextBoolean() ? PlutusData.integer(0) : fields.getLast());
                    yield new PlutusData.ConstrData(c.constructorTag(), fields);
                }
                case OVERSIZE_BYTES -> new PlutusData.BytesData("a".repeat(BoundaryReference.BYTE_STRING_LIMIT + 1).getBytes());
                case INVALID_UTF8 -> new PlutusData.BytesData(List.of(new byte[]{(byte) 0xff},
                        new byte[]{(byte) 0xc0, (byte) 0x80}, new byte[]{(byte) 0xed, (byte) 0xa0, (byte) 0x80},
                        new byte[]{'a', (byte) 0xe2, (byte) 0x82}).get(random.nextInt(4)));
                case DUPLICATE_ENTRY -> {
                    var entries = new ArrayList<>(((PlutusData.MapData) data).entries());
                    entries.add(entries.get(random.nextInt(entries.size())));
                    yield new PlutusData.MapData(entries);
                }
                case EXTRA_ITEM -> {
                    PlutusData extra = arbitrary(random, 1);
                    if (data instanceof PlutusData.ListData l) {
                        var items = new ArrayList<>(l.items());
                        items.add(random.nextInt(items.size() + 1), extra);
                        yield new PlutusData.ListData(items);
                    }
                    var entries = new ArrayList<>(((PlutusData.MapData) data).entries());
                    entries.add(new PlutusData.Pair(extra, arbitrary(random, 1)));
                    yield new PlutusData.MapData(entries);
                }
            };
        }

        private PlutusData otherKind(PlutusData data) {
            var kinds = new ArrayList<PlutusData>();
            if (!(data instanceof PlutusData.IntData)) kinds.add(PlutusData.integer(7));
            if (!(data instanceof PlutusData.BytesData)) kinds.add(PlutusData.bytes(new byte[]{1}));
            if (!(data instanceof PlutusData.ListData)) kinds.add(new PlutusData.ListData(List.of()));
            if (!(data instanceof PlutusData.ListData)) kinds.add(new PlutusData.ListData(List.of(PlutusData.integer(1))));
            if (!(data instanceof PlutusData.MapData)) kinds.add(new PlutusData.MapData(List.of()));
            if (!(data instanceof PlutusData.ConstrData)) kinds.add(constr(0, List.of()));
            if (!(data instanceof PlutusData.ConstrData)) kinds.add(constr(1, List.of(data)));
            return kinds.get(random.nextInt(kinds.size()));
        }
    }

    // ---- Java source ----

    /** A spending validator that declares the schema's types and returns true. */
    static String javaSource(Schema schema, String className) {
        return javaSource(schema, className, "", "return true;");
    }

    /** The same validator with further members (static fields, helpers) and the given body of the entry point. */
    static String javaSource(Schema schema, String className, String members, String body) {
        var source = new StringBuilder("""
                import org.julclang.stdlib.annotation.*;
                import org.julclang.stdlib.Builtins;
                import org.julclang.ledger.ScriptContext;
                import org.julclang.core.PlutusData;
                import java.math.BigInteger;
                import java.util.List;
                import java.util.Map;
                import java.util.Optional;
                @SpendingValidator class %s {
                """.formatted(className));
        for (var definition : schema.named().values()) {
            switch (definition) {
                case PirType.RecordType record -> source.append("    record ").append(record.name())
                        .append(components(record.fields())).append(" {}\n");
                case PirType.SumType sum -> {
                    source.append("    sealed interface ").append(sum.name()).append(" permits ")
                            .append(String.join(", ", sum.constructors().stream().map(PirType.Constructor::name).toList()))
                            .append(" {}\n");
                    for (var constructor : sum.constructors())
                        source.append("    record ").append(constructor.name()).append(components(constructor.fields()))
                                .append(" implements ").append(sum.name()).append(" {}\n");
                }
                default -> throw new IllegalStateException();
            }
        }
        return source.append(members).append("    @Entrypoint static boolean validate(").append(javaType(schema.datum(), false))
                .append(" datum, ").append(javaType(schema.redeemer(), false))
                .append(" redeemer, ScriptContext ctx) {\n        ").append(body).append("\n    }\n}\n").toString();
    }

    private static String components(List<PirType.Field> fields) {
        return "(" + String.join(", ", fields.stream().map(f -> javaType(f.type(), false) + " " + f.name()).toList()) + ")";
    }

    private static String javaType(PirType type, boolean boxed) {
        return switch (type) {
            case PirType.IntegerType _ -> "BigInteger";
            case PirType.ByteStringType _ -> "byte[]";
            case PirType.StringType _ -> "String";
            case PirType.BoolType _ -> boxed ? "Boolean" : "boolean";
            case PirType.DataType _ -> "PlutusData";
            case PirType.ListType list -> "List<" + javaType(list.elemType(), true) + ">";
            case PirType.MapType map -> "Map<" + javaType(map.keyType(), true) + ", " + javaType(map.valueType(), true) + ">";
            case PirType.OptionalType optional -> "Optional<" + javaType(optional.elemType(), true) + ">";
            case PirType.RecordType record -> record.name();
            case PirType.SumType sum -> sum.name();
            case PirType.NamedTypeRef ref -> ref.name();
            default -> throw new IllegalArgumentException("No Java type for " + type);
        };
    }
}

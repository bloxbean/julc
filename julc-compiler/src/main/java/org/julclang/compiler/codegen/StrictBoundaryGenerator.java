package org.julclang.compiler.codegen;

import org.julclang.compiler.pir.PirTerm;
import org.julclang.compiler.pir.PirType;
import org.julclang.core.Constant;
import org.julclang.core.DefaultFun;

import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Generates eager, strict checks for typed datum/redeemer roots.
 *
 * <p>The checker is deliberately derived from {@link PirType}. It does not read
 * Java source or CIP-57. A single type-id dispatcher handles nominal recursion,
 * including mutual recursion, while local list/map walkers recurse over the
 * raw container representation.</p>
 */
public final class StrictBoundaryGenerator {
    private static final String CHECK = "#__julc-boundary-check";
    private static final PirType BOOL = new PirType.BoolType();
    private static final PirType DATA = new PirType.DataType();
    private static final PirType INTEGER = new PirType.IntegerType();
    private static final PirType CONSTRUCTOR_PAIR = new PirType.PairType(INTEGER, new PirType.ListType(DATA));

    private final Map<String, PirType> namedDefinitions;
    /** The types registered, each at its id: a type is one by value, as {@link TypeValues} numbers values. */
    private final List<PirType> typeIds = new ArrayList<>();
    private final Map<Integer, Integer> idsByValue = new HashMap<>();
    /** As long as the ids are: until the next reset, or for the generator's life where its checker is shared. */
    private TypeValues values = new TypeValues();

    /**
     * A number for each type by value: two types have one number exactly if they are equal, as records are. Neither
     * {@code equals} nor {@code hashCode} of a type is called, which walk a type once for each path to each of its parts,
     * so a type whose parts are one object many times costs its objects and not its paths (I11, Codex CX-R48). A type is
     * numbered from its own components and its parts' numbers, by a path in a table of steps; an object is numbered once.
     */
    private static final class TypeValues {
        private static final List<Class<?>> KINDS = List.of(PirType.IntegerType.class, PirType.ByteStringType.class,
                PirType.StringType.class, PirType.BoolType.class, PirType.UnitType.class, PirType.DataType.class,
                PirType.NativeValueType.class, PirType.NativeG1Type.class, PirType.NativeG2Type.class, PirType.NativeMlResultType.class,
                PirType.NativeListType.class, PirType.ListType.class, PirType.PairType.class, PirType.MapType.class,
                PirType.OptionalType.class, PirType.ArrayType.class, PirType.FunType.class, PirType.RecordType.class,
                PirType.SumType.class, PirType.NamedTypeRef.class);
        private final IdentityHashMap<PirType, Integer> byObject = new IdentityHashMap<>();
        private final Map<String, Integer> strings = new HashMap<>();
        private final BoundaryFunctions.Steps steps = new BoundaryFunctions.Steps();

        /** The number of {@code root}: its parts first, on the heap, each object once. */
        int of(PirType root) {
            Integer known = byObject.get(root);
            if (known != null) return known;
            var pending = new ArrayDeque<PirType>();
            pending.push(root);
            while (!pending.isEmpty()) {
                PirType type = pending.peek();
                if (byObject.containsKey(type)) {
                    pending.pop();
                    continue;
                }
                boolean ready = true;
                for (var part : parts(type)) {
                    if (!byObject.containsKey(part)) {
                        pending.push(part);
                        ready = false;
                    }
                }
                if (ready) {
                    pending.pop();
                    byObject.put(type, number(type));
                }
            }
            return byObject.get(root);
        }

        private static List<PirType> parts(PirType type) {
            return switch (type) {
                case PirType.NativeListType t -> List.of(t.elemType());
                case PirType.ListType t -> List.of(t.elemType());
                case PirType.OptionalType t -> List.of(t.elemType());
                case PirType.ArrayType t -> List.of(t.elemType());
                case PirType.PairType t -> List.of(t.first(), t.second());
                case PirType.MapType t -> List.of(t.keyType(), t.valueType());
                case PirType.FunType t -> List.of(t.paramType(), t.returnType());
                case PirType.RecordType t -> t.fields().stream().map(PirType.Field::type).toList();
                case PirType.SumType t -> t.constructors().stream().flatMap(c -> c.fields().stream()).map(PirType.Field::type).toList();
                default -> List.of();
            };
        }

        /** The number of a type whose parts have theirs. */
        private int number(PirType type) {
            int kind = KINDS.indexOf(type.getClass());
            if (kind < 0) throw new IllegalStateException("A type of no known kind: " + type.getClass().getSimpleName());
            int path = steps.step(0, kind);
            switch (type) {
                case PirType.NativeListType t -> path = steps.step(path, byObject.get(t.elemType()));
                case PirType.ListType t -> path = steps.step(path, byObject.get(t.elemType()));
                case PirType.OptionalType t -> path = steps.step(path, byObject.get(t.elemType()));
                case PirType.ArrayType t -> path = steps.step(path, byObject.get(t.elemType()));
                case PirType.PairType t -> path = steps.step(steps.step(path, byObject.get(t.first())), byObject.get(t.second()));
                case PirType.MapType t -> path = steps.step(steps.step(path, byObject.get(t.keyType())), byObject.get(t.valueType()));
                case PirType.FunType t -> path = steps.step(steps.step(path, byObject.get(t.paramType())), byObject.get(t.returnType()));
                case PirType.NamedTypeRef t -> path = steps.step(steps.step(steps.step(path, string(t.stableId())), string(t.name())),
                        t.kind() == null ? -1 : t.kind().ordinal());
                case PirType.RecordType t -> path = fields(steps.step(path, string(t.name())), t.fields());
                case PirType.SumType t -> {
                    path = steps.step(steps.step(path, string(t.name())), t.constructors().size());
                    for (var constructor : t.constructors())
                        path = fields(steps.step(steps.step(path, string(constructor.name())), constructor.tag()), constructor.fields());
                }
                default -> { }
            }
            return path;
        }

        /** The count, so that where one list ends and the next begins is told, then each field's name and type. */
        private int fields(int path, List<PirType.Field> fields) {
            path = steps.step(path, fields.size());
            for (var field : fields) path = steps.step(steps.step(path, string(field.name())), byObject.get(field.type()));
            return path;
        }

        private int string(String text) {
            if (text == null) return -1;
            Integer known = strings.get(text);
            if (known == null) {
                known = strings.size();
                strings.put(text, known);
            }
            return known;
        }
    }
    private final String checkName;
    /** Where the datum and redeemer checks are recorded with D3's form of each, or null. */
    private final BoundaryForms forms;

    public StrictBoundaryGenerator(Map<String, PirType> namedDefinitions) {
        this(namedDefinitions, CHECK, null);
    }

    /** A generator that records each check of a datum or redeemer root in {@code forms} (ADR-079 I6). */
    public StrictBoundaryGenerator(Map<String, PirType> namedDefinitions, BoundaryForms forms) {
        this(namedDefinitions, CHECK, forms);
    }

    private StrictBoundaryGenerator(Map<String, PirType> namedDefinitions, String checkName, BoundaryForms forms) {
        // A hash table, whose bins of one hash are ordered trees for strings: Map.copyOf's probes names of one hash one by
        // one (I11, Codex CX-R31). Read only.
        this.namedDefinitions = Collections.unmodifiableMap(new HashMap<>(namedDefinitions));
        this.checkName = checkName;
        this.forms = forms;
    }

    /**
     * A checker whose dispatcher is bound once around a whole program, under {@code checkName}: each {@link #checkShared}
     * registers its type in it, and {@link #bindShared} binds it, with every type registered by then.
     */
    public static StrictBoundaryGenerator shared(Map<String, PirType> namedDefinitions, String checkName) {
        return new StrictBoundaryGenerator(namedDefinitions, checkName, null);
    }

    /** A Bool term that validates {@code data} as {@code type} through the shared dispatcher. */
    public PirTerm checkShared(PirTerm data, PirType type) {
        return applyCheck(register(type), data);
    }

    /** {@code body} under the shared dispatcher, or {@code body} itself if nothing was checked. */
    public PirTerm bindShared(PirTerm body) {
        return typeIds.isEmpty() ? body : withDispatcher(body);
    }

    /** Opaque Data has no declared shape and therefore needs no generated guard. */
    public boolean requiresGuard(PirType type) {
        return !(resolveNamed(type) instanceof PirType.DataType);
    }

    /** Validate that the complete reachable type graph can be checked strictly. */
    public void ensureSupported(PirType type) {
        reset();
        register(type);
    }

    /** Build a Bool term which eagerly validates {@code data} as {@code rootType}. */
    public PirTerm check(PirTerm data, PirType rootType) {
        reset();
        int rootId = register(rootType);
        return withDispatcher(applyCheck(rootId, data));
    }

    /**
     * Check a boundary while reusing the outer decode passed to the entrypoint.
     * Primitive, list, and map roots are forced/traversed from {@code decoded};
     * constructor-encoded roots retain their raw Data representation.
     */
    public PirTerm checkPrepared(PirTerm data, PirTerm decoded, PirType rootType) {
        reset();
        PirType type = resolveNamed(rootType);
        int rootId = register(type);
        PirTerm rootCheck = switch (type) {
            case PirType.IntegerType _ ->
                    builtin2(DefaultFun.EqualsInteger, decoded, decoded);
            case PirType.ByteStringType _ ->
                    builtin2(DefaultFun.EqualsByteString, decoded, decoded);
            case PirType.StringType _ ->
                    builtin2(DefaultFun.EqualsString, decoded, decoded);
            case PirType.ListType list -> checkListItems(decoded, list.elemType(), rootId);
            case PirType.MapType map ->
                    checkMapEntries(decoded, map.keyType(), map.valueType(), rootId);
            default -> applyCheck(rootId, data);
        };
        return recorded(List.of(data, decoded), withDispatcher(rootCheck),
                (avoid, chosen) -> BoundaryFunctions.checkPrepared(namedDefinitions, data, decoded, rootType, avoid, chosen));
    }

    /**
     * Check a record root from its already bound constructor pair, raw fields,
     * and final list tail. The entrypoint decodes these same raw field bindings,
     * so strictness and ordinary top-level projections do not walk the root a
     * second time.
     */
    public PirTerm checkRecordComponents(
            PirTerm pair,
            List<PirTerm> rawFields,
            PirTerm remainingFields,
            PirType.RecordType recordType) {
        // Both forms read the same operands: a snapshot, whatever the caller does with its list afterwards.
        var fields = List.copyOf(rawFields);
        if (fields.size() != recordType.fields().size()) {
            throw new IllegalArgumentException("Record boundary field count does not match its type");
        }
        reset();
        register(recordType);
        var tag = builtin1(DefaultFun.FstPair, pair);
        PirTerm fieldsValid = builtin1(DefaultFun.NullList, remainingFields);
        for (int i = fields.size() - 1; i >= 0; i--) {
            int fieldId = register(recordType.fields().get(i).type());
            fieldsValid = and(applyCheck(fieldId, fields.get(i)), fieldsValid);
        }
        var operands = new ArrayList<PirTerm>(fields);
        operands.add(pair);
        operands.add(remainingFields);
        return recorded(operands, withDispatcher(and(equalsInteger(tag, 0), fieldsValid)), (avoid, chosen) ->
                BoundaryFunctions.checkRecordComponents(namedDefinitions, pair, fields, remainingFields, recordType, avoid, chosen));
    }

    /**
     * {@code check}, recorded with D3's form of it where this generator records ({@link BoundaryFunctions}; none where
     * a root keeps its dispatcher whole, which is then {@code check} as it stands), and the caller's terms it reads.
     */
    private PirTerm recorded(List<PirTerm> operands, PirTerm check, BoundaryForms.Form functions) {
        if (forms != null) forms.record(check, functions, operands);
        return check;
    }

    private PirTerm withDispatcher(PirTerm rootCheck) {

        var idVar = new PirTerm.Var("#__boundary-type", INTEGER);
        var dataVar = new PirTerm.Var("#__boundary-data", DATA);
        PirTerm dispatch = bool(false);
        var nodes = new ArrayList<>(typeIds);
        for (int i = nodes.size() - 1; i >= 0; i--) {
            dispatch = new PirTerm.IfThenElse(
                    equalsInteger(idVar, i),
                    checkNode(nodes.get(i), i, dataVar),
                    dispatch);
        }

        var checker = new PirTerm.Lam("#__boundary-type", INTEGER,
                new PirTerm.Lam("#__boundary-data", DATA, dispatch));
        return new PirTerm.LetRec(List.of(new PirTerm.Binding(checkName, checker)), rootCheck);
    }

    /**
     * The id of a type, registered with every type its check reads if it was not yet: each at its first meeting in a
     * walk that takes a type before its parts and the parts in order. On the heap: a type nests as deeply as it likes
     * (I11, Codex CX-R50).
     */
    private int register(PirType unresolved) {
        PirType root = resolveNamed(unresolved);
        Integer registered = idsByValue.get(values.of(root));
        if (registered != null) return registered;

        var pending = new ArrayDeque<PirType>();
        // As it was given: each type met is resolved once, there. A name that resolves to a name is not a type (CX-R53).
        pending.push(unresolved);
        while (!pending.isEmpty()) {
            // A name is resolved where it is met, so that of two names without a definition the first read is reported.
            PirType type = resolveNamed(pending.pop());
            int value = values.of(type);
            if (idsByValue.containsKey(value)) continue;
            idsByValue.put(value, typeIds.size()); // a type before its parts, which closes recursive cycles
            typeIds.add(type);
            List<PirType> parts = switch (type) {
                case PirType.RecordType record -> record.fields().stream().map(PirType.Field::type).toList();
                case PirType.SumType sum -> sum.constructors().stream().flatMap(c -> c.fields().stream()).map(PirType.Field::type).toList();
                case PirType.ListType list -> List.of(list.elemType());
                case PirType.MapType map -> List.of(map.keyType(), map.valueType());
                case PirType.OptionalType optional -> List.of(optional.elemType());
                case PirType.IntegerType _, PirType.ByteStringType _, PirType.StringType _,
                        PirType.BoolType _, PirType.UnitType _, PirType.DataType _ -> List.of();
                case PirType.PairType _, PirType.ArrayType _, PirType.FunType _,
                        PirType.NativeValueType _, PirType.NativeG1Type _, PirType.NativeG2Type _,
                        PirType.NativeMlResultType _, PirType.NativeListType _ ->
                        throw new IllegalArgumentException(
                                "Unsupported strict boundary type " + type.getClass().getSimpleName());
                case PirType.NamedTypeRef _ -> throw new IllegalStateException("Named type was not resolved");
            };
            // The first part is met next, and all below it before the second.
            for (int i = parts.size() - 1; i >= 0; i--) pending.push(parts.get(i));
        }
        return idsByValue.get(values.of(root));
    }

    /** No type is registered: the ids start again, and so does what was remembered to give them (Codex CX-R52). */
    private void reset() {
        typeIds.clear();
        idsByValue.clear();
        values = new TypeValues();
    }

    /** The type objects remembered for the ids now given: for a test of {@link #reset}. */
    int remembered() {
        return values.byObject.size();
    }

    private PirType resolveNamed(PirType type) {
        if (!(type instanceof PirType.NamedTypeRef ref)) return type;
        PirType resolved = namedDefinitions.get(ref.stableId());
        if (resolved == null) {
            throw new IllegalArgumentException(
                    "Unknown named strict boundary type '" + ref.stableId() + "'");
        }
        return resolved;
    }

    private PirTerm checkNode(PirType type, int nodeId, PirTerm data) {
        return switch (type) {
            case PirType.IntegerType _ -> forceInteger(data);
            case PirType.ByteStringType _ -> forceBytes(data);
            case PirType.StringType _ -> forceString(data);
            case PirType.BoolType _ -> checkBoolean(data);
            case PirType.UnitType _ -> checkConstructor(data, 0, List.of());
            case PirType.DataType _ -> bool(true);
            case PirType.RecordType record -> checkConstructor(
                    data, 0, record.fields().stream().map(PirType.Field::type).toList());
            case PirType.SumType sum -> checkSum(data, sum);
            case PirType.OptionalType optional -> checkOptional(data, optional.elemType());
            case PirType.ListType list -> checkList(data, list.elemType(), nodeId);
            case PirType.MapType map -> checkMap(data, map.keyType(), map.valueType(), nodeId);
            case PirType.PairType _, PirType.ArrayType _, PirType.FunType _,
                    PirType.NativeValueType _, PirType.NativeG1Type _, PirType.NativeG2Type _,
                    PirType.NativeMlResultType _, PirType.NativeListType _ ->
                    throw new IllegalArgumentException(
                            "Unsupported strict boundary type " + type.getClass().getSimpleName());
            case PirType.NamedTypeRef _ -> throw new IllegalStateException("Named type was not resolved");
        };
    }

    private PirTerm checkBoolean(PirTerm data) {
        var pairName = "#__bool-pair";
        var pair = new PirTerm.Var(pairName, CONSTRUCTOR_PAIR);
        var tag = builtin1(DefaultFun.FstPair, pair);
        var fields = builtin1(DefaultFun.SndPair, pair);
        var empty = builtin1(DefaultFun.NullList, fields);
        var validTag = or(equalsInteger(tag, 0), equalsInteger(tag, 1));
        return new PirTerm.Let(pairName, builtin1(DefaultFun.UnConstrData, data),
                and(validTag, empty));
    }

    private PirTerm checkOptional(PirTerm data, PirType elementType) {
        var pairName = "#__optional-pair";
        var pair = new PirTerm.Var(pairName, CONSTRUCTOR_PAIR);
        var tag = builtin1(DefaultFun.FstPair, pair);
        var fields = builtin1(DefaultFun.SndPair, pair);
        var some = and(equalsInteger(tag, 0), checkFields(fields, List.of(elementType), 0));
        var none = and(equalsInteger(tag, 1), checkFields(fields, List.of(), 0));
        return new PirTerm.Let(pairName, builtin1(DefaultFun.UnConstrData, data),
                or(some, none));
    }

    private PirTerm checkSum(PirTerm data, PirType.SumType sum) {
        var pairName = "#__sum-pair";
        var pair = new PirTerm.Var(pairName, CONSTRUCTOR_PAIR);
        var tag = builtin1(DefaultFun.FstPair, pair);
        var fields = builtin1(DefaultFun.SndPair, pair);
        PirTerm alternatives = bool(false);
        var constructors = sum.constructors();
        for (int i = constructors.size() - 1; i >= 0; i--) {
            var constructor = constructors.get(i);
            var branch = and(equalsInteger(tag, constructor.tag()),
                    checkFields(fields,
                            constructor.fields().stream().map(PirType.Field::type).toList(), 0));
            alternatives = or(branch, alternatives);
        }
        return new PirTerm.Let(pairName, builtin1(DefaultFun.UnConstrData, data), alternatives);
    }

    private PirTerm checkConstructor(PirTerm data, int expectedTag, List<PirType> fields) {
        var pairName = "#__record-pair";
        var pair = new PirTerm.Var(pairName, CONSTRUCTOR_PAIR);
        var tag = builtin1(DefaultFun.FstPair, pair);
        var fieldList = builtin1(DefaultFun.SndPair, pair);
        return new PirTerm.Let(pairName, builtin1(DefaultFun.UnConstrData, data),
                and(equalsInteger(tag, expectedTag), checkFields(fieldList, fields, 0)));
    }

    private PirTerm checkFields(PirTerm fields, List<PirType> expected, int index) {
        if (index == expected.size()) {
            return builtin1(DefaultFun.NullList, fields);
        }
        String headName = "#__field-" + index;
        String tailName = "#__fields-" + (index + 1);
        var head = new PirTerm.Var(headName, DATA);
        var tail = new PirTerm.Var(tailName, new PirType.ListType(DATA));
        return new PirTerm.Let(headName, builtin1(DefaultFun.HeadList, fields),
                new PirTerm.Let(tailName, builtin1(DefaultFun.TailList, fields),
                        and(applyCheck(register(expected.get(index)), head),
                                checkFields(tail, expected, index + 1))));
    }

    private PirTerm checkList(PirTerm data, PirType elementType, int nodeId) {
        return checkListItems(builtin1(DefaultFun.UnListData, data), elementType, nodeId);
    }

    private PirTerm checkListItems(PirTerm decodedItems, PirType elementType, int nodeId) {
        int elementId = register(elementType);
        String goName = "#__boundary-list-" + nodeId;
        String itemsName = "#__items-" + nodeId;
        var listType = new PirType.ListType(DATA);
        var items = new PirTerm.Var(itemsName, listType);
        var go = new PirTerm.Var(goName, new PirType.FunType(listType, BOOL));
        var head = builtin1(DefaultFun.HeadList, items);
        var tail = builtin1(DefaultFun.TailList, items);
        var body = new PirTerm.IfThenElse(
                builtin1(DefaultFun.NullList, items),
                bool(true),
                and(applyCheck(elementId, head), new PirTerm.App(go, tail)));
        var binding = new PirTerm.Binding(goName, new PirTerm.Lam(itemsName, listType, body));
        return new PirTerm.LetRec(List.of(binding),
                new PirTerm.App(go, decodedItems));
    }

    private PirTerm checkMap(PirTerm data, PirType keyType, PirType valueType, int nodeId) {
        return checkMapEntries(builtin1(DefaultFun.UnMapData, data), keyType, valueType, nodeId);
    }

    private PirTerm checkMapEntries(
            PirTerm decodedEntries, PirType keyType, PirType valueType, int nodeId) {
        int keyId = register(keyType);
        int valueId = register(valueType);
        String goName = "#__boundary-map-" + nodeId;
        String entriesName = "#__entries-" + nodeId;
        var pairType = new PirType.PairType(DATA, DATA);
        var listType = new PirType.ListType(pairType);
        var entries = new PirTerm.Var(entriesName, listType);
        var go = new PirTerm.Var(goName, new PirType.FunType(listType, BOOL));
        var head = builtin1(DefaultFun.HeadList, entries);
        var tail = builtin1(DefaultFun.TailList, entries);
        var key = builtin1(DefaultFun.FstPair, head);
        var value = builtin1(DefaultFun.SndPair, head);
        var body = new PirTerm.IfThenElse(
                builtin1(DefaultFun.NullList, entries),
                bool(true),
                and(applyCheck(keyId, key),
                        and(applyCheck(valueId, value), new PirTerm.App(go, tail))));
        var binding = new PirTerm.Binding(goName, new PirTerm.Lam(entriesName, listType, body));
        return new PirTerm.LetRec(List.of(binding),
                new PirTerm.App(go, decodedEntries));
    }

    private PirTerm forceInteger(PirTerm data) {
        String name = "#__integer";
        var value = new PirTerm.Var(name, INTEGER);
        return new PirTerm.Let(name, builtin1(DefaultFun.UnIData, data),
                builtin2(DefaultFun.EqualsInteger, value, value));
    }

    private PirTerm forceBytes(PirTerm data) {
        String name = "#__bytes";
        var value = new PirTerm.Var(name, new PirType.ByteStringType());
        return new PirTerm.Let(name, builtin1(DefaultFun.UnBData, data),
                builtin2(DefaultFun.EqualsByteString, value, value));
    }

    private PirTerm forceString(PirTerm data) {
        String name = "#__string";
        var value = new PirTerm.Var(name, new PirType.StringType());
        var decoded = builtin1(DefaultFun.DecodeUtf8, builtin1(DefaultFun.UnBData, data));
        return new PirTerm.Let(name, decoded,
                builtin2(DefaultFun.EqualsString, value, value));
    }

    private PirTerm applyCheck(int typeId, PirTerm data) {
        var checkerType = new PirType.FunType(INTEGER,
                new PirType.FunType(DATA, BOOL));
        return new PirTerm.App(
                new PirTerm.App(new PirTerm.Var(checkName, checkerType), integer(typeId)),
                data);
    }

    private static PirTerm and(PirTerm left, PirTerm right) {
        return new PirTerm.IfThenElse(left, right, bool(false));
    }

    private static PirTerm or(PirTerm left, PirTerm right) {
        return new PirTerm.IfThenElse(left, bool(true), right);
    }

    private static PirTerm equalsInteger(PirTerm value, int expected) {
        return builtin2(DefaultFun.EqualsInteger, value, integer(expected));
    }

    private static PirTerm integer(int value) {
        return new PirTerm.Const(new Constant.IntegerConst(BigInteger.valueOf(value)));
    }

    private static PirTerm bool(boolean value) {
        return new PirTerm.Const(new Constant.BoolConst(value));
    }

    private static PirTerm builtin1(DefaultFun fun, PirTerm argument) {
        return new PirTerm.App(new PirTerm.Builtin(fun), argument);
    }

    private static PirTerm builtin2(DefaultFun fun, PirTerm left, PirTerm right) {
        return new PirTerm.App(new PirTerm.App(new PirTerm.Builtin(fun), left), right);
    }
}

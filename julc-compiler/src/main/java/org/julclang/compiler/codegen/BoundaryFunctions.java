package org.julclang.compiler.codegen;

import org.julclang.compiler.pir.PirHelpers;
import org.julclang.compiler.pir.PirTerm;
import org.julclang.compiler.pir.PirType;
import org.julclang.core.Constant;
import org.julclang.core.DefaultFun;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * ADR-079 D3, {@code pv11.o18.boundary-functions}: the check of a datum or redeemer root as functions, one for each type
 * reachable from it, from {@code Data} to {@code Bool}, bound children first around the root's check, with no ids and no
 * dispatcher. It is D3's form of {@link StrictBoundaryGenerator#checkPrepared} and
 * {@link StrictBoundaryGenerator#checkRecordComponents}, which I6's fork lowers beside today's.
 * <p>
 * A root keeps today's dispatcher whole ({@code null} here) if any two of its types reach each other (a list, optional
 * or map of a type that reaches it back counts) or if any sum in it has two constructors of one tag.
 * <p>
 * Each function follows the dispatcher's checks, including equality on constructor tags. A range
 * guard can fail on very large host tags where equality returns false (CX-R45). A raw integer case
 * can fail before a caller observes false. Neither is equivalent in all guard contexts.
 * Constructor fields use list case with the original failing headList read in the nil branch.
 * Primitive checks keep the same decoders and equalities, including their operand limits.
 */
final class BoundaryFunctions {

    private static final PirType BOOL = new PirType.BoolType();
    private static final PirType DATA = new PirType.DataType();
    private static final PirType INTEGER = new PirType.IntegerType();
    private static final PirType LIST_DATA = new PirType.ListType(DATA);
    private static final PirType CONSTRUCTOR_PAIR = new PirType.PairType(INTEGER, LIST_DATA);
    private static final PirType CHECKER = new PirType.FunType(DATA, BOOL);

    private final Map<String, PirType> namedDefinitions;
    /**
     * The number of the function of each type reachable from the root: of a named type by its stable id, of a type
     * written in place by the object. Which objects hold the definitions decides nothing (I9): a cycle is one of names,
     * and two types have one function if the shapes of their checks, their children's functions included, are the same.
     * No type is compared by {@code equals} or hashed, which walk a type to its depth and a wide sum once for each read
     * of it (I11).
     */
    private final Map<String, Integer> namedNumbers = new HashMap<>();
    private final IdentityHashMap<PirType, Integer> inlineNumbers = new IdentityHashMap<>();
    /** One type for each function, children before parents, and the function's name. */
    private final List<PirType> types = new ArrayList<>();
    private final List<String> names = new ArrayList<>();
    /** The functions that read themselves. */
    private final Set<Integer> recursive = new HashSet<>();
    /**
     * The free names of the terms the caller supplies, which stand inside the functions' bindings: no binder there may take
     * one of them (ADR-060), whatever names the caller's terms read.
     */
    private final Set<String> avoid;
    /**
     * The name chosen for each base, for the names to avoid: shared by the forms of one program, which have the same
     * names to avoid, so that the search for a free suffix is made once for the program (I11, Codex CX-R51).
     */
    private final Map<String, String> chosen;

    private BoundaryFunctions(Map<String, PirType> namedDefinitions, Set<String> avoid, Map<String, String> chosen) {
        this.namedDefinitions = namedDefinitions;
        this.avoid = avoid;
        this.chosen = chosen;
    }

    /**
     * {@link #checkPrepared(Map, PirTerm, PirTerm, PirType, Set, Map)} of operands that stand alone: the names to avoid are the
     * free names of the operand the form reads.
     */
    static PirTerm checkPrepared(Map<String, PirType> namedDefinitions, PirTerm data, PirTerm decoded, PirType rootType) {
        PirType resolved = rootType instanceof PirType.NamedTypeRef ref ? namedDefinitions.get(ref.stableId()) : rootType;
        return checkPrepared(namedDefinitions, data, decoded, rootType, PirHelpers.freeVariables(readsDecoded(resolved) ? decoded : data), new HashMap<>());
    }

    /** Whether the check of a root of this type reads the decoded root and not its data: a primitive, a list or a map. */
    private static boolean readsDecoded(PirType type) {
        return type instanceof PirType.IntegerType || type instanceof PirType.ByteStringType || type instanceof PirType.StringType
                || type instanceof PirType.ListType || type instanceof PirType.MapType;
    }

    /**
     * D3's form of {@link StrictBoundaryGenerator#checkPrepared}, or null where the root keeps today's dispatcher.
     *
     * @param avoid every name no binder here may take: the names of the program the form goes into, and the names the
     *              backend is given, which it knows a method or a field by (ADR-060). An operand the form does not read
     *              is not read to build it either.
     * @param chosen the names chosen so far against {@code avoid}, by base: one map for the forms of one program
     */
    static PirTerm checkPrepared(Map<String, PirType> namedDefinitions, PirTerm data, PirTerm decoded, PirType rootType, Set<String> avoid,
                                 Map<String, String> chosen) {
        var form = new BoundaryFunctions(namedDefinitions, avoid, chosen);
        PirType type = form.resolve(rootType);
        if (!form.collect(rootType)) return null;
        PirTerm rootCheck = switch (type) {
            case PirType.IntegerType _ -> builtin2(DefaultFun.EqualsInteger, decoded, decoded);
            case PirType.ByteStringType _ -> builtin2(DefaultFun.EqualsByteString, decoded, decoded);
            case PirType.StringType _ -> builtin2(DefaultFun.EqualsString, decoded, decoded);
            case PirType.ListType list -> form.listItems(decoded, list.elemType(), "#__d3-root-items");
            case PirType.MapType map -> form.mapEntries(decoded, map.keyType(), map.valueType(), "#__d3-root-entries");
            default -> form.call(rootType, data);
        };
        return form.bound(rootCheck);
    }

    /**
     * D3's form of {@link StrictBoundaryGenerator#checkRecordComponents}, or null where the root keeps today's dispatcher.
     * {@code avoid} and {@code chosen} as in {@link #checkPrepared(Map, PirTerm, PirTerm, PirType, Set, Map)}.
     */
    static PirTerm checkRecordComponents(Map<String, PirType> namedDefinitions, PirTerm pair, List<PirTerm> rawFields,
                                         PirTerm remainingFields, PirType.RecordType recordType, Set<String> avoid,
                                         Map<String, String> chosen) {
        var form = new BoundaryFunctions(namedDefinitions, avoid, chosen);
        if (!form.collect(recordType)) return null;
        PirTerm fieldsValid = builtin1(DefaultFun.NullList, remainingFields);
        for (int i = rawFields.size() - 1; i >= 0; i--) {
            fieldsValid = and(form.call(recordType.fields().get(i).type(), rawFields.get(i)), fieldsValid);
        }
        return form.bound(and(equalsInteger(builtin1(DefaultFun.FstPair, pair), 0), fieldsValid));
    }

    // --- The type graph ---

    /** A type on the walk: its definition, its stable id if it was reached by name, and the children still to read. */
    private static final class Frame {
        final PirType type;
        final String name;
        final List<PirType> children;
        int next;

        Frame(PirType type, String name, List<PirType> children) {
            this.type = type;
            this.name = name;
            this.children = children;
        }
    }

    private static String nameOf(PirType declared) {
        return declared instanceof PirType.NamedTypeRef ref ? ref.stableId() : null;
    }

    /**
     * Collects the types reachable from {@code root}, children first; false if two of them reach each other, or a sum has
     * two constructors of one tag, or a type has no check. One walk, on the heap, that hashes no type (I11). A cycle is
     * one of names: a named type that reads its own name is a fixpoint, and any other read of a name on the path is two
     * types that reach each other, whatever objects their definitions are (I9).
     * <p>
     * So a root given by its name and the same definition given in place are different programs with different forms: a
     * definition in place has no name to read itself by, and one that reads its own stable id below itself keeps
     * today's dispatcher or takes a second function. That changes the candidate, and with it which candidate the fork
     * emits and what a run costs, not only its size.
     */
    private boolean collect(PirType root) {
        var named = new HashMap<String, Integer>(); // 1 on the path, 2 done
        var inline = new IdentityHashMap<PirType, Integer>();
        var shapes = new HashMap<Integer, Integer>();
        var steps = new Steps();
        var definitions = new IdentityHashMap<PirType, Integer>();
        var stack = new ArrayList<Frame>();
        var rootType = resolve(root);
        if (children(rootType) == null) return false;
        stack.add(new Frame(rootType, nameOf(root), children(rootType)));
        if (nameOf(root) != null) named.put(nameOf(root), 1);
        else inline.put(rootType, 1);
        while (!stack.isEmpty()) {
            var frame = stack.getLast();
            if (frame.next < frame.children.size()) {
                PirType declared = frame.children.get(frame.next++);
                String name = nameOf(declared);
                Integer seen = name != null ? named.get(name) : inline.get(declared);
                if (seen == null) {
                    PirType child = resolve(declared);
                    // Another name of a definition already read, which reads no name of its own: its check is that
                    // one's, as reading it again would find, at the cost of the definition (I11). Identity is the memo's
                    // key only; a definition that is an equal object is read, and comes to the same function.
                    Integer known = name != null ? definitions.get(child) : null;
                    if (known != null) {
                        named.put(name, 2);
                        namedNumbers.put(name, known);
                        continue;
                    }
                    var grandchildren = children(child);
                    if (grandchildren == null) return false;
                    if (name != null) named.put(name, 1);
                    else inline.put(declared, 1);
                    stack.add(new Frame(child, name, grandchildren));
                } else if (seen == 1) {
                    // A name on the path: its own is a fixpoint; any other is mutual recursion.
                    if (name == null || !name.equals(frame.name)) return false;
                }
                continue;
            }
            stack.removeLast();
            PirType type = frame.type;
            if (type instanceof PirType.SumType sum && !distinctTags(sum)) return false;
            // The shape: what the check of this type does, given its children's functions, as a path of numbers in a
            // table of steps: the kind, then for a sum each constructor's field count and tag, then each child's function
            // (a read of itself is -1). Each step is one lookup of two numbers, so a shape costs its type's own width,
            // and all shapes together the types' total width, times the logarithm a table of ordered keys of one hash
            // may take (I11, Codex CX-R35).
            int shape = steps.step(0, KINDS.indexOf(type.getClass()));
            boolean readsItself = false;
            if (type instanceof PirType.SumType sum) {
                for (var constructor : sum.constructors()) {
                    shape = steps.step(steps.step(shape, constructor.fields().size()), constructor.tag());
                    for (var field : constructor.fields()) {
                        int child = childNumber(frame.name, field.type());
                        readsItself |= child < 0;
                        shape = steps.step(shape, child);
                    }
                }
            } else {
                for (var declaredChild : frame.children) {
                    int child = childNumber(frame.name, declaredChild);
                    readsItself |= child < 0;
                    shape = steps.step(shape, child);
                }
            }
            Integer number = shapes.get(shape);
            if (number == null) {
                number = types.size();
                shapes.put(shape, number);
                types.add(type);
                names.add(name("#__d3-check-" + number));
                if (readsItself) recursive.add(number);
            }
            if (frame.name != null) {
                named.put(frame.name, 2);
                namedNumbers.put(frame.name, number);
                if (!readsItself) definitions.put(type, number);
            } else {
                inline.put(type, 2);
                inlineNumbers.put(type, number);
            }
        }
        return true;
    }

    /** The kinds of type that have a check, by which a shape begins. */
    private static final List<Class<?>> KINDS = List.of(PirType.IntegerType.class, PirType.ByteStringType.class, PirType.StringType.class,
            PirType.BoolType.class, PirType.UnitType.class, PirType.DataType.class, PirType.RecordType.class, PirType.SumType.class,
            PirType.ListType.class, PirType.MapType.class, PirType.OptionalType.class);

    /** The paths of numbers seen so far: a step from a path by a number is a path, the same one each time. */
    static final class Steps {
        private final Map<Long, Integer> next = new HashMap<>();

        int step(int path, int value) {
            long key = (long) path << 32 | value & 0xffffffffL;
            Integer known = next.get(key);
            if (known == null) {
                known = next.size() + 1;
                next.put(key, known);
            }
            return known;
        }
    }

    /** The function of {@code child}, read by the type named {@code name}, or -1 if it is that name: a read of itself. */
    private int childNumber(String name, PirType child) {
        String childName = nameOf(child);
        return childName != null && childName.equals(name) ? -1 : number(child);
    }

    private Integer number(PirType declared) {
        String name = nameOf(declared);
        return name != null ? namedNumbers.get(name) : inlineNumbers.get(declared);
    }

    /** The types a type's check reads, or null for one that has no check. */
    private static List<PirType> children(PirType type) {
        return switch (type) {
            case PirType.RecordType record -> record.fields().stream().map(PirType.Field::type).toList();
            case PirType.SumType sum -> sum.constructors().stream().flatMap(c -> c.fields().stream()).map(PirType.Field::type).toList();
            case PirType.ListType list -> List.of(list.elemType());
            case PirType.MapType map -> List.of(map.keyType(), map.valueType());
            case PirType.OptionalType optional -> List.of(optional.elemType());
            case PirType.IntegerType _, PirType.ByteStringType _, PirType.StringType _, PirType.BoolType _,
                 PirType.UnitType _, PirType.DataType _ -> List.of();
            default -> null;
        };
    }

    private static boolean distinctTags(PirType.SumType sum) {
        var tags = new HashSet<Integer>();
        for (var constructor : sum.constructors()) if (!tags.add(constructor.tag())) return false;
        return true;
    }

    private PirType resolve(PirType type) {
        if (!(type instanceof PirType.NamedTypeRef ref)) return type;
        PirType resolved = namedDefinitions.get(ref.stableId());
        if (resolved == null) throw new IllegalArgumentException("Unknown named strict boundary type '" + ref.stableId() + "'");
        return resolved;
    }

    // --- The functions ---

    /** {@code body} under the functions, children first: each is bound where every function it calls is in scope. */
    private PirTerm bound(PirTerm body) {
        for (int i = types.size() - 1; i >= 0; i--) {
            String data = name("#__d3-data");
            var function = new PirTerm.Lam(data, DATA, check(types.get(i), new PirTerm.Var(data, DATA)));
            body = recursive.contains(i)
                    ? new PirTerm.LetRec(List.of(new PirTerm.Binding(names.get(i), function)), body)
                    : new PirTerm.Let(names.get(i), function, body);
        }
        return body;
    }

    private PirTerm call(PirType type, PirTerm data) {
        return new PirTerm.App(new PirTerm.Var(names.get(number(type)), CHECKER), data);
    }

    /** What the dispatcher checks of {@code type}, with the differences the class names. */
    private PirTerm check(PirType type, PirTerm data) {
        return switch (type) {
            case PirType.IntegerType _ -> today(name -> builtin1(DefaultFun.UnIData, data), "#__integer", INTEGER, DefaultFun.EqualsInteger);
            case PirType.ByteStringType _ -> today(name -> builtin1(DefaultFun.UnBData, data), "#__bytes", new PirType.ByteStringType(), DefaultFun.EqualsByteString);
            case PirType.StringType _ -> today(name -> builtin1(DefaultFun.DecodeUtf8, builtin1(DefaultFun.UnBData, data)), "#__string", new PirType.StringType(), DefaultFun.EqualsString);
            case PirType.DataType _ -> bool(true);
            case PirType.UnitType _ -> constructor(data, pair -> and(equalsInteger(tag(pair), 0), fields(fields(pair), List.of(), "unit")));
            case PirType.BoolType _ -> constructor(data, pair ->
                    and(or(equalsInteger(tag(pair), 0), equalsInteger(tag(pair), 1)), builtin1(DefaultFun.NullList, fields(pair))));
            case PirType.OptionalType optional -> constructor(data, pair -> or(
                    and(equalsInteger(tag(pair), 0), fields(fields(pair), List.of(optional.elemType()), "some")),
                    and(equalsInteger(tag(pair), 1), fields(fields(pair), List.of(), "none"))));
            case PirType.RecordType record -> constructor(data, pair -> and(equalsInteger(tag(pair), 0),
                    fields(fields(pair), record.fields().stream().map(PirType.Field::type).toList(), "record")));
            case PirType.SumType sum -> constructor(data, pair -> sum(pair, sum));
            case PirType.ListType list -> listItems(builtin1(DefaultFun.UnListData, data), list.elemType(), "#__d3-items");
            case PirType.MapType map -> mapEntries(builtin1(DefaultFun.UnMapData, data), map.keyType(), map.valueType(), "#__d3-entries");
            default -> throw new IllegalArgumentException("Unsupported strict boundary type " + type.getClass().getSimpleName());
        };
    }

    /** Today's check of a primitive: the decoder, and the equality of the decoded value with itself. */
    private PirTerm today(java.util.function.Function<String, PirTerm> decode, String base, PirType type, DefaultFun equals) {
        String name = name(base);
        var value = new PirTerm.Var(name, type);
        return new PirTerm.Let(name, decode.apply(name), builtin2(equals, value, value));
    }

    /**
     * A binder's name: {@code base}, unless the program or the backend's names hold it. The backend knows a method by its
     * binder's spelling, so a binder here that took a method's name would be treated as that method (Codex CX-R44).
     */
    private String name(String base) {
        // Once for each base, in every form of the program: the search for a free suffix starts at 1 each time it is made.
        String name = chosen.get(base);
        if (name == null) {
            name = PirHelpers.hygienicName(base, avoid);
            chosen.put(base, name);
        }
        return name;
    }

    private PirTerm constructor(PirTerm data, java.util.function.Function<PirTerm, PirTerm> body) {
        String name = name("#__d3-pair");
        return new PirTerm.Let(name, builtin1(DefaultFun.UnConstrData, data), body.apply(new PirTerm.Var(name, CONSTRUCTOR_PAIR)));
    }

    private static PirTerm tag(PirTerm pair) {
        return builtin1(DefaultFun.FstPair, pair);
    }

    private static PirTerm fields(PirTerm pair) {
        return builtin1(DefaultFun.SndPair, pair);
    }

    private PirTerm sum(PirTerm pair, PirType.SumType sum) {
        var constructors = sum.constructors();
        PirTerm alternatives = bool(false);
        for (int i = constructors.size() - 1; i >= 0; i--) {
            var constructor = constructors.get(i);
            // Tags are distinct (checked before construction). A failed field check cannot
            // match any later constructor. Keep the exact tag equality and field order.
            alternatives = new PirTerm.IfThenElse(equalsInteger(tag(pair), constructor.tag()),
                    fields(fields(pair), constructor.fields().stream().map(PirType.Field::type).toList(), "variant" + constructor.tag()),
                    alternatives);
        }
        return alternatives;
    }

    /**
     * The fields of a constructor, in order, each by one list {@code case}: its nil branch is today's failing read,
     * {@code headList} of that list, and after the last field the list must be empty, as today.
     */
    private PirTerm fields(PirTerm list, List<PirType> expected, String where) {
        if (expected.isEmpty()) return builtin1(DefaultFun.NullList, list);
        // The list once, read by each field's case and, where it is short, by the failing headList. Built from the last
        // field, so that a record of many fields takes no stack (I11).
        String name = name("#__d3-" + where + "-fields");
        PirTerm rest = builtin1(DefaultFun.NullList, new PirTerm.Var(tailName(where, expected.size()), LIST_DATA));
        for (int index = expected.size() - 1; index >= 0; index--) {
            var list_ = new PirTerm.Var(index == 0 ? name : tailName(where, index), LIST_DATA);
            String head = name("#__d3-" + where + "-field-" + index);
            var type = expected.get(index);
            // The nil branch reads the head of the empty list, as today's check does, and fails there.
            PirTerm nil = call(type, builtin1(DefaultFun.HeadList, list_));
            PirTerm cons = and(call(type, new PirTerm.Var(head, DATA)), rest);
            rest = new PirTerm.ListMatch(list_, head, tailName(where, index + 1), nil, cons);
        }
        return new PirTerm.Let(name, list, rest);
    }

    private String tailName(String where, int index) {
        return name("#__d3-" + where + "-fields-" + index);
    }

    /** Today's walk of a list's items, each checked by its type's function. */
    private PirTerm listItems(PirTerm items, PirType elementType, String base) {
        // At the root its binders are around the caller's decoded items: their names keep clear of what those read.
        String name = name(base);
        String go = name(base + "-go");
        var list = new PirTerm.Var(name, LIST_DATA);
        var self = new PirTerm.Var(go, new PirType.FunType(LIST_DATA, BOOL));
        var body = new PirTerm.IfThenElse(builtin1(DefaultFun.NullList, list), bool(true),
                and(call(elementType, builtin1(DefaultFun.HeadList, list)), new PirTerm.App(self, builtin1(DefaultFun.TailList, list))));
        return new PirTerm.LetRec(List.of(new PirTerm.Binding(go, new PirTerm.Lam(name, LIST_DATA, body))), new PirTerm.App(self, items));
    }

    /** Today's walk of a map's entries, each key and value checked by its type's function. */
    private PirTerm mapEntries(PirTerm entries, PirType keyType, PirType valueType, String base) {
        String name = name(base);
        String go = name(base + "-go");
        var pairType = new PirType.PairType(DATA, DATA);
        var listType = new PirType.ListType(pairType);
        var list = new PirTerm.Var(name, listType);
        var self = new PirTerm.Var(go, new PirType.FunType(listType, BOOL));
        var head = builtin1(DefaultFun.HeadList, list);
        var body = new PirTerm.IfThenElse(builtin1(DefaultFun.NullList, list), bool(true),
                and(call(keyType, builtin1(DefaultFun.FstPair, head)),
                        and(call(valueType, builtin1(DefaultFun.SndPair, head)), new PirTerm.App(self, builtin1(DefaultFun.TailList, list)))));
        return new PirTerm.LetRec(List.of(new PirTerm.Binding(go, new PirTerm.Lam(name, listType, body))), new PirTerm.App(self, entries));
    }

    private static PirTerm and(PirTerm left, PirTerm right) {
        return new PirTerm.IfThenElse(left, right, bool(false));
    }

    private static PirTerm or(PirTerm left, PirTerm right) {
        return new PirTerm.IfThenElse(left, bool(true), right);
    }

    private static PirTerm equalsInteger(PirTerm value, int expected) {
        return builtin2(DefaultFun.EqualsInteger, value, new PirTerm.Const(new Constant.IntegerConst(BigInteger.valueOf(expected))));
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

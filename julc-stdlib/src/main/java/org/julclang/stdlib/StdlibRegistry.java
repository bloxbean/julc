package org.julclang.stdlib;

import org.julclang.compiler.LoweringRequirements;
import org.julclang.compiler.CompilerTypeDiagnostics;
import org.julclang.compiler.pir.PirHelpers;
import org.julclang.compiler.pir.PirTerm;
import org.julclang.compiler.pir.PirType;
import org.julclang.compiler.pir.StdlibLookup;
import org.julclang.core.Constant;
import org.julclang.core.DefaultFun;
import org.julclang.core.DefaultUni;
import org.julclang.vm.ProtocolCapability;

import java.math.BigInteger;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.Collections;
import java.util.TreeSet;

/**
 * Central registry mapping method names to PIR term builders.
 * <p>
 * The registry maps (className, methodName) pairs to {@link PirTermBuilder} instances
 * that produce PIR terms for standard library functions. This allows the compiler
 * to replace calls to stdlib methods with their PIR implementations.
 * <p>
 * Usage:
 * <pre>{@code
 * StdlibRegistry registry = StdlibRegistry.defaultRegistry();
 * Optional<PirTerm> term = registry.lookup("ListsLib", "isEmpty", List.of(listTerm));
 * }</pre>
 */
public final class StdlibRegistry implements StdlibLookup {

    /** Package prefix for stdlib root classes (e.g., Builtins). */
    private static final String PKG = "org.julclang.stdlib.";
    /** Package prefix for stdlib lib sub-package classes (e.g., ListsLib). */
    private static final String LIB = PKG + "lib.";

    /**
     * Functional interface for building PIR terms from argument terms.
     */
    @FunctionalInterface
    public interface PirTermBuilder {
        /**
         * Build a PIR term from the given arguments.
         *
         * @param args the argument PIR terms
         * @return the resulting PIR term
         */
        PirTerm build(List<PirTerm> args);
    }

    private record Registration(
            PirTermBuilder builder,
            LoweringRequirements requirements) {}

    private final Map<String, Registration> registry = new HashMap<>();

    /**
     * The token of a registry exactly as {@link #defaultRegistry()} built it: set there, after the last default
     * registration, and cleared by every later {@link #register} call (even one that re-registers a key). A registry
     * holding it has the default registrations, builders included; nothing else can set it. ADR-068 M0's corpus
     * recorder reads it reflectively to tell the default registry from a custom one (F310): comparing registrations
     * cannot, because table-built builders share a class but capture different builtins.
     */
    private volatile Object pristineDefault;

    private static final Object PRISTINE_DEFAULT = new Object();

    /**
     * Creates a new empty registry.
     */
    public StdlibRegistry() {}

    /**
     * Register a term builder for a given class and method name.
     *
     * @param className  the simple class name (e.g., "ListsLib")
     * @param methodName the method name (e.g., "isEmpty")
     * @param builder    the PIR term builder
     */
    public void register(String className, String methodName, PirTermBuilder builder) {
        register(className, methodName, builder, LoweringRequirements.NONE);
    }

    /** Register a lowering with explicit target requirements. */
    public void register(
            String className,
            String methodName,
            PirTermBuilder builder,
            LoweringRequirements requirements) {
        String key = className + "." + methodName;
        pristineDefault = null;
        registry.put(key, new Registration(
                java.util.Objects.requireNonNull(builder, "builder"),
                java.util.Objects.requireNonNull(requirements, "requirements")));
    }

    /**
     * Look up a PIR term builder and invoke it with the given arguments.
     *
     * @param className  the simple class name
     * @param methodName the method name
     * @param args       the argument PIR terms
     * @return the built PIR term, or empty if no builder is registered
     */
    @Override
    public Optional<PirTerm> lookup(String className, String methodName, List<PirTerm> args) {
        String key = className + "." + methodName;
        Registration registration = registry.get(key);
        if (registration == null) {
            return Optional.empty();
        }
        return Optional.of(registration.builder().build(args));
    }

    @Override
    public Optional<PirTerm> lookup(String className, String methodName,
                                      List<PirTerm> args, List<PirType> argTypes) {
        validateNativeValueArguments(className, methodName, argTypes);
        // Optional.of(x) needs arg type info to properly encode the value
        if (isOptionalClass(className) && methodName.equals("of") && args.size() == 1) {
            var elemType = (argTypes != null && !argTypes.isEmpty()) ? argTypes.get(0) : new PirType.DataType();
            rejectNativeDataArgument("Optional.of argument 1", elemType);
            PirHelpers.requireDataEncodable(elemType);
            var recordType = new PirType.RecordType("Optional",
                    List.of(new PirType.Field("value", elemType)));
            return Optional.of(new PirTerm.DataConstr(0, recordType, List.of(args.get(0))));
        }
        // JulcList.of(a, b, ...) — wrap each element to Data before MkCons
        if (isJulcListClass(className) && methodName.equals("of")) {
            PirTerm result = builtinApp1(DefaultFun.MkNilData, new PirTerm.Const(Constant.unit()));
            for (int i = args.size() - 1; i >= 0; i--) {
                var wrapped = PirHelpers.wrapEncode(args.get(i), safeArgType(argTypes, i));
                result = builtinApp2(DefaultFun.MkCons, wrapped, result);
            }
            return Optional.of(result);
        }

        // JulcArray.of(a, b, ...) — the list literal converted with ListToArray (ADR-046)
        if (isJulcArrayClass(className) && methodName.equals("of")) {
            PirTerm result = builtinApp1(DefaultFun.MkNilData, new PirTerm.Const(Constant.unit()));
            for (int i = args.size() - 1; i >= 0; i--) {
                var wrapped = PirHelpers.wrapEncode(args.get(i), safeArgType(argTypes, i));
                result = builtinApp2(DefaultFun.MkCons, wrapped, result);
            }
            return Optional.of(builtinApp1(DefaultFun.ListToArray, result));
        }

        // ADR-047: native lists for multi-scalar multiplication
        if (isBuiltinsClass(className)) {
            switch (methodName) {
                case "scalars" -> { return Optional.of(nativeListLiteral("scalars", args, DefaultUni.INTEGER, SCALARS)); }
                case "g1Points" -> { return Optional.of(nativeListLiteral("g1Points", args, DefaultUni.BLS12_381_G1, G1_POINTS)); }
                case "g2Points" -> { return Optional.of(nativeListLiteral("g2Points", args, DefaultUni.BLS12_381_G2, G2_POINTS)); }
                // ADR-047 amendment (#240): incremental native lists, typed by the signature table above
                case "scalarsEmpty" -> { return Optional.of(nativeListEmpty("scalarsEmpty", args, DefaultUni.INTEGER)); }
                case "g1PointsEmpty" -> { return Optional.of(nativeListEmpty("g1PointsEmpty", args, DefaultUni.BLS12_381_G1)); }
                case "g2PointsEmpty" -> { return Optional.of(nativeListEmpty("g2PointsEmpty", args, DefaultUni.BLS12_381_G2)); }
                case "scalarsCons" -> { return Optional.of(nativeListCons("scalarsCons", args, SCALARS)); }
                case "g1PointsCons" -> { return Optional.of(nativeListCons("g1PointsCons", args, G1_POINTS)); }
                case "g2PointsCons" -> { return Optional.of(nativeListCons("g2PointsCons", args, G2_POINTS)); }
                case "scalarsFromList" -> {
                    requireArgs("Builtins.scalarsFromList", args, 1);
                    requireDataListOf("Builtins.scalarsFromList", safeArgType(argTypes, 0), new PirType.IntegerType());
                    return Optional.of(nativeListFromData("scalars", asUplcList(args.get(0), safeArgType(argTypes, 0)),
                            DefaultUni.INTEGER, SCALARS, e -> builtinApp1(DefaultFun.UnIData, e)));
                }
                case "g1PointsFromCompressed" -> {
                    requireArgs("Builtins.g1PointsFromCompressed", args, 1);
                    requireDataListOf("Builtins.g1PointsFromCompressed", safeArgType(argTypes, 0), new PirType.ByteStringType());
                    return Optional.of(nativeListFromData("g1Points", asUplcList(args.get(0), safeArgType(argTypes, 0)),
                            DefaultUni.BLS12_381_G1, G1_POINTS,
                            e -> builtinApp1(DefaultFun.Bls12_381_G1_uncompress, builtinApp1(DefaultFun.UnBData, e))));
                }
                case "g2PointsFromCompressed" -> {
                    requireArgs("Builtins.g2PointsFromCompressed", args, 1);
                    requireDataListOf("Builtins.g2PointsFromCompressed", safeArgType(argTypes, 0), new PirType.ByteStringType());
                    return Optional.of(nativeListFromData("g2Points", asUplcList(args.get(0), safeArgType(argTypes, 0)),
                            DefaultUni.BLS12_381_G2, G2_POINTS,
                            e -> builtinApp1(DefaultFun.Bls12_381_G2_uncompress, builtinApp1(DefaultFun.UnBData, e))));
                }
                default -> { }
            }
        }

        // ListsLib.prepend(list, elem) — wrap elem to Data before MkCons
        if (isListsLibClass(className) && methodName.equals("prepend") && args.size() == 2) {
            var wrappedElem = PirHelpers.wrapEncode(args.get(1), safeArgType(argTypes, 1));
            var list = asUplcList(args.get(0), safeArgType(argTypes, 0));
            return Optional.of(builtinApp2(DefaultFun.MkCons, wrappedElem, list));
        }

        // ListsLib.contains(list, target) — wrap target, search with EqualsData
        if (isListsLibClass(className) && methodName.equals("contains") && args.size() == 2) {
            var wrappedTarget = PirHelpers.wrapEncode(args.get(1), safeArgType(argTypes, 1));
            return Optional.of(PirHelpers.listSearch("con", asUplcList(args.get(0), safeArgType(argTypes, 0)), wrappedTarget,
                    new PirTerm.Const(Constant.bool(false)),
                    (elem, t, recurse) -> {
                        var eq = builtinApp2(DefaultFun.EqualsData, elem, t);
                        return new PirTerm.IfThenElse(eq,
                                new PirTerm.Const(Constant.bool(true)), recurse);
                    }));
        }

        // MapLib.insert(map, key, value) — wrap key/value, MkPairData + MkCons
        if (isMapLibClass(className) && methodName.equals("insert") && args.size() == 3) {
            var key = PirHelpers.wrapEncode(args.get(1), safeArgType(argTypes, 1));
            var value = PirHelpers.wrapEncode(args.get(2), safeArgType(argTypes, 2));
            var pair = builtinApp2(DefaultFun.MkPairData, key, value);
            return Optional.of(builtinApp2(DefaultFun.MkCons, pair,
                    asPairList(args.get(0), safeArgType(argTypes, 0))));
        }

        // MapLib.member(map, key) — wrap key, pairListSearch returning bool
        if (isMapLibClass(className) && methodName.equals("member") && args.size() == 2) {
            var key = PirHelpers.wrapEncode(args.get(1), safeArgType(argTypes, 1));
            return Optional.of(PirHelpers.pairListSearch("mb", asPairList(args.get(0), safeArgType(argTypes, 0)), key,
                    new PirTerm.Const(Constant.bool(false)),
                    (h, k, goTail) -> {
                        var fstH = builtinApp1(DefaultFun.FstPair, h);
                        var eq = builtinApp2(DefaultFun.EqualsData, fstH, k);
                        return new PirTerm.IfThenElse(eq,
                                new PirTerm.Const(Constant.bool(true)), goTail);
                    }));
        }

        // MapLib.lookup(map, key) — wrap key, pairListSearch returning Optional
        if (isMapLibClass(className) && methodName.equals("lookup") && args.size() == 2) {
            var key = PirHelpers.wrapEncode(args.get(1), safeArgType(argTypes, 1));
            return Optional.of(PirHelpers.pairListSearch("lk", asPairList(args.get(0), safeArgType(argTypes, 0)), key,
                    PirHelpers.mkNone(),
                    (h, k, goTail) -> {
                        var fstH = builtinApp1(DefaultFun.FstPair, h);
                        var sndH = builtinApp1(DefaultFun.SndPair, h);
                        var eq = builtinApp2(DefaultFun.EqualsData, fstH, k);
                        return new PirTerm.IfThenElse(eq,
                                PirHelpers.mkSome(sndH), goTail);
                    }));
        }

        // MapLib.delete(map, key) — wrap key, pairListSearch filtering out matching pair
        if (isMapLibClass(className) && methodName.equals("delete") && args.size() == 2) {
            var key = PirHelpers.wrapEncode(args.get(1), safeArgType(argTypes, 1));
            return Optional.of(PirHelpers.pairListSearch("del", asPairList(args.get(0), safeArgType(argTypes, 0)), key,
                    PirHelpers.mkNilPairData(),
                    (h, k, goTail) -> {
                        var fstH = builtinApp1(DefaultFun.FstPair, h);
                        var eq = builtinApp2(DefaultFun.EqualsData, fstH, k);
                        return new PirTerm.IfThenElse(eq, goTail,
                                builtinApp2(DefaultFun.MkCons, h, goTail));
                    }));
        }

        return lookup(className, methodName, args);
    }

    private static final PirType NATIVE_VALUE = new PirType.NativeValueType();
    private static final PirType G1 = new PirType.NativeG1Type();
    private static final PirType G2 = new PirType.NativeG2Type();
    private static final PirType ML = new PirType.NativeMlResultType();
    private static final PirType SCALARS = new PirType.NativeListType(new PirType.IntegerType());
    private static final PirType G1_POINTS = new PirType.NativeListType(G1);
    private static final PirType G2_POINTS = new PirType.NativeListType(G2);

    /**
     * The native type each argument of a {@code Builtins} method must have, or null where the
     * argument must not be native (ADR-032 O7 for Values, ADR-047 for BLS points, Miller
     * results and native lists). A method absent from the table accepts no native argument.
     */
    private static java.util.List<PirType> nativeArgumentSignature(String methodName) {
        return switch (methodName) {
            case "insertCoin" -> java.util.Arrays.asList(null, null, null, NATIVE_VALUE);
            case "lookupCoin" -> java.util.Arrays.asList(null, null, NATIVE_VALUE);
            case "unionValue", "valueContains" -> java.util.Arrays.asList(NATIVE_VALUE, NATIVE_VALUE);
            case "valueData" -> java.util.Arrays.asList(NATIVE_VALUE);
            case "scaleValue" -> java.util.Arrays.asList(null, NATIVE_VALUE);
            case "bls12_381_G1_add", "bls12_381_G1_equal" -> java.util.Arrays.asList(G1, G1);
            case "bls12_381_G1_neg", "bls12_381_G1_compress" -> java.util.Arrays.asList(G1);
            case "bls12_381_G1_scalarMul" -> java.util.Arrays.asList(null, G1);
            case "bls12_381_G2_add", "bls12_381_G2_equal" -> java.util.Arrays.asList(G2, G2);
            case "bls12_381_G2_neg", "bls12_381_G2_compress" -> java.util.Arrays.asList(G2);
            case "bls12_381_G2_scalarMul" -> java.util.Arrays.asList(null, G2);
            case "bls12_381_millerLoop" -> java.util.Arrays.asList(G1, G2);
            case "bls12_381_mulMlResult", "bls12_381_finalVerify" -> java.util.Arrays.asList(ML, ML);
            case "bls12_381_G1_multiScalarMul" -> java.util.Arrays.asList(SCALARS, G1_POINTS);
            case "bls12_381_G2_multiScalarMul" -> java.util.Arrays.asList(SCALARS, G2_POINTS);
            case "scalarsCons" -> java.util.Arrays.asList(new PirType.IntegerType(), SCALARS);
            case "g1PointsCons" -> java.util.Arrays.asList(G1, G1_POINTS);
            case "g2PointsCons" -> java.util.Arrays.asList(G2, G2_POINTS);
            default -> null;
        };
    }

    private static void validateNativeValueArguments(
            String className, String methodName, List<PirType> argTypes) {
        if (!isBuiltinsClass(className)) {
            return;
        }
        var types = argTypes != null ? argTypes : List.<PirType>of();
        // The variadic native lists: every element must be an integer, or a point of the group.
        PirType every = switch (methodName) {
            case "scalars" -> new PirType.IntegerType();
            case "g1Points" -> G1;
            case "g2Points" -> G2;
            default -> null;
        };
        var signature = nativeArgumentSignature(methodName);
        for (int i = 0; i < types.size(); i++) {
            var actual = types.get(i);
            PirType expected = every != null ? every
                    : signature != null && i < signature.size() ? signature.get(i) : null;
            if (expected != null && !expected.equals(actual)) {
                throw CompilerTypeDiagnostics.nativeTypeMismatch(
                        "Builtins." + methodName + " argument " + (i + 1), actual, expected, null);
            }
            if (expected == null && PirType.containsNativeOpaque(actual)) {
                throw CompilerTypeDiagnostics.nativeTypeMismatch(
                        "Builtins." + methodName + " argument " + (i + 1),
                        actual,
                        new PirType.DataType(),
                        null);
            }
        }
    }

    /** The PIR type of a constant, for the diagnostic on an ill-typed native list element. */
    private static PirType constantType(Constant value) {
        return switch (value) {
            case Constant.IntegerConst _ -> new PirType.IntegerType();
            case Constant.ByteStringConst _ -> new PirType.ByteStringType();
            case Constant.StringConst _ -> new PirType.StringType();
            case Constant.BoolConst _ -> new PirType.BoolType();
            case Constant.UnitConst _ -> new PirType.UnitType();
            case Constant.Bls12_381_G1Element _ -> G1;
            case Constant.Bls12_381_G2Element _ -> G2;
            case Constant.Bls12_381_MlResult _ -> ML;
            case Constant.ValueConst _ -> NATIVE_VALUE;
            default -> new PirType.DataType();
        };
    }

    private static PirType elemTypeOf(PirType listType) {
        return ((PirType.NativeListType) listType).elemType();
    }

    /**
     * ADR-047: the Data list a converter decodes must carry the element the decode expects
     * (integers for scalars, byte strings for compressed points) or untyped Data; any other
     * statically known element type is rejected here instead of at the element's decode.
     */
    private static void requireDataListOf(String method, PirType actual, PirType elem) {
        boolean ok = actual == null || actual instanceof PirType.DataType
                || (actual instanceof PirType.ListType lt && (lt.elemType().equals(elem) || lt.elemType() instanceof PirType.DataType));
        if (!ok) {
            throw CompilerTypeDiagnostics.nativeTypeMismatch(method + " argument 1", actual, new PirType.ListType(elem), null);
        }
    }

    private static boolean isBuiltinsClass(String className) {
        return className.equals("Builtins") || className.equals(PKG + "Builtins");
    }

    /**
     * A native list of the elements: a constant when every element is a constant, else the
     * {@code MkCons} chain over the empty constant of the universe, bound once so that the
     * expression carries its native type ({@code Var} types are what inference reads).
     */
    private static PirTerm nativeListLiteral(String name, List<PirTerm> args, DefaultUni elemUni, PirType listType) {
        if (args.stream().allMatch(a -> a instanceof PirTerm.Const)) {
            // Defence in depth behind the argument check: a constant of another universe would
            // make an ill-formed list constant (the FLAT encoder writes elements by their own kind).
            for (int i = 0; i < args.size(); i++) {
                var value = ((PirTerm.Const) args.get(i)).value();
                if (!value.type().equals(elemUni)) {
                    throw CompilerTypeDiagnostics.nativeTypeMismatch("Builtins." + name + " argument " + (i + 1),
                            constantType(value), elemTypeOf(listType), null);
                }
            }
            return new PirTerm.Const(new Constant.ListConst(elemUni,
                    args.stream().map(a -> ((PirTerm.Const) a).value()).toList()));
        }
        PirTerm result = new PirTerm.Const(new Constant.ListConst(elemUni, List.of()));
        for (int i = args.size() - 1; i >= 0; i--) {
            result = builtinApp2(DefaultFun.MkCons, args.get(i), result);
        }
        String bound = "#__native_" + name;
        return new PirTerm.Let(bound, result, new PirTerm.Var(bound, listType));
    }

    /**
     * ADR-047 amendment (#240): the empty native list of the universe, the same constant the
     * {@code MkCons} chain of {@link #nativeListLiteral} ends in (and {@code g1Points()} is).
     */
    private static PirTerm nativeListEmpty(String name, List<PirTerm> args, DefaultUni elemUni) {
        requireArgs("Builtins." + name, args, 0);
        return new PirTerm.Const(new Constant.ListConst(elemUni, List.of()));
    }

    /**
     * ADR-047 amendment (#240): {@code MkCons element list}, the element first. Both arguments
     * are typed by {@link #nativeArgumentSignature} before this runs (the element of the list's
     * universe, the list the native list of that universe), so no Data encoder can be inserted
     * and no list of another universe reaches the {@code MkCons}. Bound once, as the literal
     * chain is, so that inference reads the native list type off the {@code Var}.
     */
    private static PirTerm nativeListCons(String name, List<PirTerm> args, PirType listType) {
        requireArgs("Builtins." + name, args, 2);
        String bound = "#__native_" + name;
        return new PirTerm.Let(bound, builtinApp2(DefaultFun.MkCons, args.get(0), args.get(1)),
                new PirTerm.Var(bound, listType));
    }

    /**
     * A native list built from a Data list by decoding each element in order:
     * {@code go xs = if null xs then [] else mkCons (decode (head xs)) (go (tail xs))}.
     * <p>
     * The caller's list expression is applied <em>outside</em> the {@code LetRec} that binds
     * {@code go}, so it never sees the loop's binders (PR #150 review); the binders are also in
     * the reserved {@code #} namespace (ADR-060), so no source name can equal them.
     */
    private static PirTerm nativeListFromData(String name, PirTerm dataList, DefaultUni elemUni, PirType listType,
                                              java.util.function.UnaryOperator<PirTerm> decode) {
        var dataListType = new PirType.ListType(new PirType.DataType());
        String go = "#go__" + name, lst = "#lst__" + name, bound = "#__native_" + name;
        var lstVar = new PirTerm.Var(lst, dataListType);
        var goVar = new PirTerm.Var(go, new PirType.FunType(dataListType, listType));
        var empty = new PirTerm.Const(new Constant.ListConst(elemUni, List.of()));
        var head = decode.apply(builtinApp1(DefaultFun.HeadList, lstVar));
        var rest = new PirTerm.App(goVar, builtinApp1(DefaultFun.TailList, lstVar));
        var body = new PirTerm.IfThenElse(builtinApp1(DefaultFun.NullList, lstVar), empty,
                builtinApp2(DefaultFun.MkCons, head, rest));
        var loop = new PirTerm.LetRec(List.of(new PirTerm.Binding(go, new PirTerm.Lam(lst, dataListType, body))), goVar);
        return new PirTerm.Let(bound, new PirTerm.App(loop, dataList), new PirTerm.Var(bound, listType));
    }

    private static void rejectNativeDataArgument(String operation, PirType actual) {
        if (PirType.containsNativeOpaque(actual)) {
            throw CompilerTypeDiagnostics.nativeTypeMismatch(
                    operation, actual, new PirType.DataType(), null);
        }
    }

    private static boolean isOptionalClass(String className) {
        return className.equals("Optional") || className.equals("java.util.Optional");
    }

    private static boolean isListsLibClass(String className) {
        return className.equals("ListsLib") || className.equals(LIB + "ListsLib");
    }

    private static boolean isMapLibClass(String className) {
        return className.equals("MapLib") || className.equals(LIB + "MapLib");
    }

    private static boolean isJulcListClass(String className) {
        return className.equals("JulcList")
                || className.equals("org.julclang.core.types.JulcList");
    }

    private static boolean isJulcArrayClass(String className) {
        return className.equals("JulcArray")
                || className.equals("org.julclang.core.types.JulcArray");
    }

    private static PirType safeArgType(List<PirType> argTypes, int index) {
        return (argTypes != null && argTypes.size() > index) ? argTypes.get(index) : new PirType.DataType();
    }

    /**
     * Coerce a list argument to a UPLC list. ListType variables already hold UPLC lists;
     * a DataType argument (e.g. raw redeemer Data) is ListData and needs UnListData first.
     */
    private static PirTerm asUplcList(PirTerm list, PirType type) {
        if (type instanceof PirType.DataType) {
            return builtinApp1(DefaultFun.UnListData, list);
        }
        return list;
    }

    /**
     * Coerce a map argument to a UPLC pair list. MapType variables already hold pair lists;
     * a DataType argument (e.g. raw redeemer Data) is MapData and needs UnMapData first.
     */
    private static PirTerm asPairList(PirTerm map, PirType type) {
        if (type instanceof PirType.DataType) {
            return builtinApp1(DefaultFun.UnMapData, map);
        }
        return map;
    }

    /**
     * Look up a PIR term builder by key.
     *
     * @param className  the simple class name
     * @param methodName the method name
     * @return the term builder, or empty if not registered
     */
    public Optional<PirTermBuilder> lookupBuilder(String className, String methodName) {
        String key = className + "." + methodName;
        return Optional.ofNullable(registry.get(key)).map(Registration::builder);
    }

    @Override
    public LoweringRequirements requirements(String className, String methodName) {
        var registration = registry.get(className + "." + methodName);
        if (registration == null && className.contains(".")) {
            // Core types (JulcList, JulcArray) are registered under their simple names; the
            // generator may ask with the fully qualified name.
            registration = registry.get(className.substring(className.lastIndexOf('.') + 1) + "." + methodName);
        }
        return registration != null
                ? registration.requirements()
                : LoweringRequirements.NONE;
    }

    /**
     * Check if a builder is registered for the given class and method.
     *
     * @param className  the simple class name
     * @param methodName the method name
     * @return true if a builder is registered
     */
    public boolean contains(String className, String methodName) {
        return registry.containsKey(className + "." + methodName);
    }

    @Override
    public boolean hasMethodsForClass(String className) {
        String prefix = className + ".";
        return registry.keySet().stream().anyMatch(k -> k.startsWith(prefix));
    }

    /**
     * Returns the number of registered builders.
     */
    public int size() {
        return registry.size();
    }

    /**
     * Returns the set of method names registered for a given class.
     * Matches by simple name (e.g., "ListsLib") or FQCN against registry keys.
     *
     * @param className the simple class name or FQCN
     * @return set of method names, or empty set if class has no registered methods
     */
    public java.util.Set<String> methodsForClass(String className) {
        var methods = new java.util.TreeSet<String>();
        // Direct prefix match (works for FQCN keys)
        String directPrefix = className + ".";
        // Simple name match: look for ".ClassName." within FQCN keys
        String simplePrefix = "." + className + ".";
        for (var key : registry.keySet()) {
            if (key.startsWith(directPrefix)) {
                methods.add(key.substring(directPrefix.length()));
            } else if (key.contains(simplePrefix)) {
                int idx = key.indexOf(simplePrefix) + simplePrefix.length();
                methods.add(key.substring(idx));
            }
        }
        return methods;
    }

    /**
     * Returns the set of all registered class FQCNs.
     * Used to populate ImportResolver's knownFqcns so that imports of stdlib classes
     * (e.g., {@code import org.julclang.stdlib.Builtins;}) resolve correctly.
     */
    public java.util.Set<String> allRegisteredClassNames() {
        var classNames = new java.util.LinkedHashSet<String>();
        for (var key : registry.keySet()) {
            int dot = key.lastIndexOf('.');
            if (dot > 0) {
                classNames.add(key.substring(0, dot));
            }
        }
        return classNames;
    }

    @Override
    public Set<String> registeredClassNames() {
        var names = new TreeSet<String>();
        for (var name : allRegisteredClassNames()) {
            if (name.contains(".")) names.add(name);
        }
        return Collections.unmodifiableSet(names);
    }

    /**
     * Returns all stdlib class FQCNs that should be recognized by ImportResolver.
     * These are the class names that can be imported in validator source code.
     */
    public static java.util.Set<String> stdlibClassFqcns() {
        var fqcns = new java.util.LinkedHashSet<String>();
        fqcns.add(PKG + "Builtins");
        for (String lib : List.of("ContextsLib", "ListsLib", "MapLib", "ValuesLib", "CompactLookupLib",
                "OutputLib", "MathLib", "IntervalLib", "CryptoLib",
                "ByteStringLib", "BitwiseLib", "AddressLib", "BlsLib", "NativeValueLib")) {
            fqcns.add(LIB + lib);
        }
        return fqcns;
    }

    /**
     * Creates the default registry with all standard library functions registered.
     *
     * @return a fully populated StdlibRegistry
     */
    public static StdlibRegistry defaultRegistry() {
        var reg = new StdlibRegistry();
        registerBuiltins(reg);
        registerListsLibHof(reg);
        registerContextsTrace(reg);
        registerJavaMathDelegates(reg);
        registerCollectionFactories(reg);
        registerLedgerTypeFactories(reg);
        registerOptionalFactories(reg);
        registerValueFactories(reg);
        registerIntervalFactories(reg);
        reg.pristineDefault = PRISTINE_DEFAULT;
        return reg;
    }

    // ---- Declarative builtin tables ----
    // Each entry: {methodName, DefaultFun, arity}. Registered as standard builtinApp1/2/3 wrappers.

    /** 1-arg builtin operations: methodName → Builtin(fun, arg0) */
    private static final Object[][] BUILTIN_1_ARG = {
            // List operations
            {"headList",            DefaultFun.HeadList},
            {"tailList",            DefaultFun.TailList},
            {"nullList",            DefaultFun.NullList},
            {"fstPair",             DefaultFun.FstPair},
            {"sndPair",             DefaultFun.SndPair},
            // Data encode/decode
            {"iData",               DefaultFun.IData},
            {"bData",               DefaultFun.BData},
            {"listData",            DefaultFun.ListData},
            {"mapData",             DefaultFun.MapData},
            {"unConstrData",        DefaultFun.UnConstrData},
            {"unIData",             DefaultFun.UnIData},
            {"unBData",             DefaultFun.UnBData},
            {"unListData",          DefaultFun.UnListData},
            {"unMapData",           DefaultFun.UnMapData},
            // Type-friendly aliases
            {"asBytes",             DefaultFun.UnBData},
            {"asInteger",           DefaultFun.UnIData},
            {"asList",              DefaultFun.UnListData},
            {"asMap",               DefaultFun.UnMapData},
            // ByteString operations
            {"lengthOfByteString",  DefaultFun.LengthOfByteString},
            {"encodeUtf8",          DefaultFun.EncodeUtf8},
            {"decodeUtf8",          DefaultFun.DecodeUtf8},
            {"serialiseData",       DefaultFun.SerialiseData},
            // Crypto operations
            {"sha2_256",            DefaultFun.Sha2_256},
            {"blake2b_256",         DefaultFun.Blake2b_256},
            {"sha3_256",            DefaultFun.Sha3_256},
            {"blake2b_224",         DefaultFun.Blake2b_224},
            {"keccak_256",          DefaultFun.Keccak_256},
            {"ripemd_160",          DefaultFun.Ripemd_160},
            // Bitwise operations
            {"complementByteString", DefaultFun.ComplementByteString},
            {"countSetBits",        DefaultFun.CountSetBits},
            {"findFirstSetBit",     DefaultFun.FindFirstSetBit},
            // BLS12-381 G1 operations (1-arg)
            {"bls12_381_G1_neg",              DefaultFun.Bls12_381_G1_neg},
            {"bls12_381_G1_compress",         DefaultFun.Bls12_381_G1_compress},
            {"bls12_381_G1_uncompress",       DefaultFun.Bls12_381_G1_uncompress},
            // BLS12-381 G2 operations (1-arg)
            {"bls12_381_G2_neg",              DefaultFun.Bls12_381_G2_neg},
            {"bls12_381_G2_compress",         DefaultFun.Bls12_381_G2_compress},
            {"bls12_381_G2_uncompress",       DefaultFun.Bls12_381_G2_uncompress},
            // PV11 Array operations (1-arg)
            {"listToArray",                   DefaultFun.ListToArray},
            {"lengthOfArray",                 DefaultFun.LengthOfArray},
            // PV11 MaryEraValue operations (1-arg)
            {"valueData",                     DefaultFun.ValueData},
            {"unValueData",                   DefaultFun.UnValueData},
    };

    /** 2-arg builtin operations: methodName → Builtin(fun, arg0, arg1) */
    private static final Object[][] BUILTIN_2_ARG = {
            {"mkCons",              DefaultFun.MkCons},
            {"mkPairData",          DefaultFun.MkPairData},
            {"constrData",          DefaultFun.ConstrData},
            {"equalsData",          DefaultFun.EqualsData},
            // ByteString operations
            {"indexByteString",     DefaultFun.IndexByteString},
            {"consByteString",      DefaultFun.ConsByteString},
            {"appendByteString",    DefaultFun.AppendByteString},
            {"equalsByteString",    DefaultFun.EqualsByteString},
            {"lessThanByteString",  DefaultFun.LessThanByteString},
            {"lessThanEqualsByteString", DefaultFun.LessThanEqualsByteString},
            {"byteStringToInteger", DefaultFun.ByteStringToInteger},
            {"replicateByte",       DefaultFun.ReplicateByte},
            // Bitwise operations
            {"readBit",             DefaultFun.ReadBit},
            {"shiftByteString",     DefaultFun.ShiftByteString},
            {"rotateByteString",    DefaultFun.RotateByteString},
            // BLS12-381 G1 operations (2-arg)
            {"bls12_381_G1_add",              DefaultFun.Bls12_381_G1_add},
            {"bls12_381_G1_scalarMul",        DefaultFun.Bls12_381_G1_scalarMul},
            {"bls12_381_G1_equal",            DefaultFun.Bls12_381_G1_equal},
            {"bls12_381_G1_hashToGroup",      DefaultFun.Bls12_381_G1_hashToGroup},
            // BLS12-381 G2 operations (2-arg)
            {"bls12_381_G2_add",              DefaultFun.Bls12_381_G2_add},
            {"bls12_381_G2_scalarMul",        DefaultFun.Bls12_381_G2_scalarMul},
            {"bls12_381_G2_equal",            DefaultFun.Bls12_381_G2_equal},
            {"bls12_381_G2_hashToGroup",      DefaultFun.Bls12_381_G2_hashToGroup},
            // BLS12-381 Pairing operations (2-arg)
            {"bls12_381_millerLoop",          DefaultFun.Bls12_381_millerLoop},
            {"bls12_381_mulMlResult",         DefaultFun.Bls12_381_mulMlResult},
            {"bls12_381_finalVerify",         DefaultFun.Bls12_381_finalVerify},
            // BLS12-381 Multi-Scalar Multiplication (2-arg: scalars list, points list)
            {"bls12_381_G1_multiScalarMul",   DefaultFun.Bls12_381_G1_multiScalarMul},
            {"bls12_381_G2_multiScalarMul",   DefaultFun.Bls12_381_G2_multiScalarMul},
            // PV11 List extensions (2-arg)
            {"dropList",                      DefaultFun.DropList},
            // PV11 Array operations (2-arg)
            {"indexArray",                    DefaultFun.IndexArray},
            // Kept registered so UplcGenerator emits the centralized future/unreleased diagnostic.
            {"multiIndexArray",               DefaultFun.MultiIndexArray},
            // PV11 MaryEraValue operations (2-arg)
            {"unionValue",                    DefaultFun.UnionValue},
            {"valueContains",                 DefaultFun.ValueContains},
            {"scaleValue",                    DefaultFun.ScaleValue},
    };

    /** 3-arg builtin operations: methodName → Builtin(fun, arg0, arg1, arg2) */
    private static final Object[][] BUILTIN_3_ARG = {
            {"sliceByteString",     DefaultFun.SliceByteString},
            {"integerToByteString", DefaultFun.IntegerToByteString},
            // Crypto operations
            {"verifyEd25519Signature",          DefaultFun.VerifyEd25519Signature},
            {"verifyEcdsaSecp256k1Signature",   DefaultFun.VerifyEcdsaSecp256k1Signature},
            {"verifySchnorrSecp256k1Signature", DefaultFun.VerifySchnorrSecp256k1Signature},
            // Bitwise operations
            {"andByteString",       DefaultFun.AndByteString},
            {"orByteString",        DefaultFun.OrByteString},
            {"xorByteString",       DefaultFun.XorByteString},
            {"writeBits",           DefaultFun.WriteBits},
            // Math operations
            {"expModInteger",       DefaultFun.ExpModInteger},
            // PV11 MaryEraValue operations (3-arg)
            {"lookupCoin",          DefaultFun.LookupCoin},
    };

    /**
     * Register raw UPLC builtin operations under the "Builtins" class name.
     * These are the bridge between Java stdlib sources and the UPLC machine.
     */
    private static void registerBuiltins(StdlibRegistry reg) {
        String B = PKG + "Builtins";

        // Table-driven registration for standard builtin wrappers
        for (var entry : BUILTIN_1_ARG) {
            var method = (String) entry[0];
            var fun = (DefaultFun) entry[1];
            reg.register(B, method, args -> {
                requireArgs("Builtins." + method, args, 1);
                return builtinApp1(fun, args.get(0));
            }, LoweringRequirements.builtin(fun));
        }
        for (var entry : BUILTIN_2_ARG) {
            var method = (String) entry[0];
            var fun = (DefaultFun) entry[1];
            reg.register(B, method, args -> {
                requireArgs("Builtins." + method, args, 2);
                return builtinApp2(fun, args.get(0), args.get(1));
            }, LoweringRequirements.builtin(fun));
        }
        for (var entry : BUILTIN_3_ARG) {
            var method = (String) entry[0];
            var fun = (DefaultFun) entry[1];
            reg.register(B, method, args -> {
                requireArgs("Builtins." + method, args, 3);
                return builtinApp3(fun, args.get(0), args.get(1), args.get(2));
            }, LoweringRequirements.builtin(fun));
        }

        // Special cases that don't follow the standard builtin pattern

        // 0-arg: mkNilData/mkNilPairData need unit argument
        reg.register(B, "mkNilData", args -> {
            requireArgs("Builtins.mkNilData", args, 0);
            return builtinApp1(DefaultFun.MkNilData, new PirTerm.Const(Constant.unit()));
        });
        reg.register(B, "mkNilPairData", args -> {
            requireArgs("Builtins.mkNilPairData", args, 0);
            return builtinApp1(DefaultFun.MkNilPairData, new PirTerm.Const(Constant.unit()));
        });

        // error: returns Error term (not a builtin application)
        reg.register(B, "error", args -> {
            requireArgs("Builtins.error", args, 0);
            return new PirTerm.Error(new PirType.DataType());
        });

        // trace: returns Trace term (not a builtin application)
        reg.register(B, "trace", args -> {
            requireArgs("Builtins.trace", args, 2);
            return new PirTerm.Trace(args.get(0), args.get(1));
        });

        // constrTag/constrFields: compound operations (UnConstrData + FstPair/SndPair)
        reg.register(B, "constrTag", args -> {
            requireArgs("Builtins.constrTag", args, 1);
            return builtinApp1(DefaultFun.FstPair,
                    builtinApp1(DefaultFun.UnConstrData, args.get(0)));
        });
        reg.register(B, "constrFields", args -> {
            requireArgs("Builtins.constrFields", args, 1);
            return builtinApp1(DefaultFun.SndPair,
                    builtinApp1(DefaultFun.UnConstrData, args.get(0)));
        });

        // emptyByteString: constant (not a builtin application)
        reg.register(B, "emptyByteString", args -> {
            requireArgs("Builtins.emptyByteString", args, 0);
            return new PirTerm.Const(Constant.byteString(new byte[0]));
        });

        // concat: variadic — right-fold of AppendByteString over at least two args
        reg.register(B, "concat", args -> {
            requireMinArgs("Builtins.concat", args, 2);
            PirTerm result = args.get(args.size() - 1);
            for (int i = args.size() - 2; i >= 0; i--) {
                result = builtinApp2(DefaultFun.AppendByteString, args.get(i), result);
            }
            return result;
        });

        // toByteString: identity on-chain (value is already a ByteString)
        reg.register(B, "toByteString", args -> {
            requireArgs("Builtins.toByteString", args, 1);
            return args.get(0);
        });

        // PV11 native Value literal (ADR-045): a Value constant, gated by the constant capability
        reg.register(B, "emptyValue", args -> {
            requireArgs("Builtins.emptyValue", args, 0);
            return new PirTerm.Const(new Constant.ValueConst(List.of()));
        }, LoweringRequirements.capability(ProtocolCapability.VALUE_CONSTANTS));
        var literalRequirements = new LoweringRequirements(Set.of(DefaultFun.InsertCoin), Set.of(ProtocolCapability.VALUE_CONSTANTS));
        reg.register(B, "singletonValue", args -> {
            requireArgs("Builtins.singletonValue", args, 3);
            return builtinApp4(DefaultFun.InsertCoin, args.get(0), args.get(1), args.get(2),
                    new PirTerm.Const(new Constant.ValueConst(List.of())));
        }, literalRequirements);
        reg.register(B, "lovelaceValue", args -> {
            requireArgs("Builtins.lovelaceValue", args, 1);
            return builtinApp4(DefaultFun.InsertCoin, new PirTerm.Const(Constant.byteString(new byte[0])),
                    new PirTerm.Const(Constant.byteString(new byte[0])), args.get(0),
                    new PirTerm.Const(new Constant.ValueConst(List.of())));
        }, literalRequirements);

        // ADR-047 native lists for multi-scalar multiplication: built by the typed lookup (the
        // elements need their types); these registrations carry the requirements.
        reg.register(B, "scalars", args -> nativeListLiteral("scalars", args, DefaultUni.INTEGER, SCALARS));
        reg.register(B, "scalarsFromList", args -> nativeListFromData("scalars", args.get(0), DefaultUni.INTEGER, SCALARS,
                e -> builtinApp1(DefaultFun.UnIData, e)));
        reg.register(B, "g1Points", args -> nativeListLiteral("g1Points", args, DefaultUni.BLS12_381_G1, G1_POINTS),
                LoweringRequirements.capability(ProtocolCapability.BLS_CONSTANTS));
        reg.register(B, "g1PointsFromCompressed", args -> nativeListFromData("g1Points", args.get(0), DefaultUni.BLS12_381_G1, G1_POINTS,
                e -> builtinApp1(DefaultFun.Bls12_381_G1_uncompress, builtinApp1(DefaultFun.UnBData, e))),
                new LoweringRequirements(Set.of(DefaultFun.Bls12_381_G1_uncompress), Set.of(ProtocolCapability.BLS_CONSTANTS)));
        reg.register(B, "g2Points", args -> nativeListLiteral("g2Points", args, DefaultUni.BLS12_381_G2, G2_POINTS),
                LoweringRequirements.capability(ProtocolCapability.BLS_CONSTANTS));
        reg.register(B, "g2PointsFromCompressed", args -> nativeListFromData("g2Points", args.get(0), DefaultUni.BLS12_381_G2, G2_POINTS,
                e -> builtinApp1(DefaultFun.Bls12_381_G2_uncompress, builtinApp1(DefaultFun.UnBData, e))),
                new LoweringRequirements(Set.of(DefaultFun.Bls12_381_G2_uncompress), Set.of(ProtocolCapability.BLS_CONSTANTS)));

        // ADR-047 amendment (#240): incremental native lists. The empty point lists are BLS
        // constants (the same empty constant g1Points()/g2Points() emit); a cons emits only MkCons.
        reg.register(B, "scalarsEmpty", args -> nativeListEmpty("scalarsEmpty", args, DefaultUni.INTEGER));
        reg.register(B, "scalarsCons", args -> nativeListCons("scalarsCons", args, SCALARS));
        reg.register(B, "g1PointsEmpty", args -> nativeListEmpty("g1PointsEmpty", args, DefaultUni.BLS12_381_G1),
                LoweringRequirements.capability(ProtocolCapability.BLS_CONSTANTS));
        reg.register(B, "g1PointsCons", args -> nativeListCons("g1PointsCons", args, G1_POINTS));
        reg.register(B, "g2PointsEmpty", args -> nativeListEmpty("g2PointsEmpty", args, DefaultUni.BLS12_381_G2),
                LoweringRequirements.capability(ProtocolCapability.BLS_CONSTANTS));
        reg.register(B, "g2PointsCons", args -> nativeListCons("g2PointsCons", args, G2_POINTS));

        // PV11 InsertCoin: 4-arg builtin (special case, not in tables)
        reg.register(B, "insertCoin", args -> {
            requireArgs("Builtins.insertCoin", args, 4);
            return builtinApp4(DefaultFun.InsertCoin, args.get(0), args.get(1), args.get(2), args.get(3));
        }, LoweringRequirements.builtin(DefaultFun.InsertCoin));
    }

    /**
     * Register ListsLib HOF methods that require lambda/LetRec support.
     * These cannot be compiled from @OnchainLibrary Java source.
     * Non-HOF methods are compiled from Java source in onchain/ListsLib.java.
     */
    private static void registerListsLibHof(StdlibRegistry reg) {
        String L = LIB + "ListsLib";
        reg.register(L, "any", args -> {
            requireArgs("ListsLib.any", args, 2);
            return ListsLibHof.any(args.get(0), args.get(1));
        });

        reg.register(L, "all", args -> {
            requireArgs("ListsLib.all", args, 2);
            return ListsLibHof.all(args.get(0), args.get(1));
        });

        reg.register(L, "find", args -> {
            requireArgs("ListsLib.find", args, 2);
            return ListsLibHof.find(args.get(0), args.get(1));
        });

        reg.register(L, "foldl", args -> {
            requireArgs("ListsLib.foldl", args, 3);
            return ListsLibHof.foldl(args.get(0), args.get(1), args.get(2));
        });

        reg.register(L, "map", args -> {
            requireArgs("ListsLib.map", args, 2);
            return ListsLibHof.map(args.get(0), args.get(1));
        });

        reg.register(L, "filter", args -> {
            requireArgs("ListsLib.filter", args, 2);
            return ListsLibHof.filter(args.get(0), args.get(1));
        });

        reg.register(L, "zip", args -> {
            requireArgs("ListsLib.zip", args, 2);
            return ListsLibHof.zip(args.get(0), args.get(1));
        });
    }

    /**
     * Register ContextsLib.trace as inline PIR.
     * This method uses UPLC Text type and cannot be compiled from @OnchainLibrary Java source.
     */
    private static void registerContextsTrace(StdlibRegistry reg) {
        reg.register(LIB + "ContextsLib", "trace", args -> {
            requireArgs("ContextsLib.trace", args, 1);
            return new PirTerm.Trace(args.get(0), new PirTerm.Const(Constant.unit()));
        });
    }

    /**
     * Delegates java.lang.Math static methods to inline PIR equivalents.
     * Allows developers to write {@code Math.abs(x)} instead of {@code MathLib.abs(x)}.
     */
    private static void registerJavaMathDelegates(StdlibRegistry reg) {
        // abs(x) = IfThenElse(LessThanInteger(x, 0), SubtractInteger(0, x), x)
        reg.register("Math", "abs", args -> {
            requireArgs("Math.abs", args, 1);
            var zero = new PirTerm.Const(Constant.integer(BigInteger.ZERO));
            return PirHelpers.readOnce(args.get(0), new PirType.IntegerType(), x -> {
                var ltZero = builtinApp2(DefaultFun.LessThanInteger, x, zero);
                var negX = builtinApp2(DefaultFun.SubtractInteger, zero, x);
                return new PirTerm.IfThenElse(ltZero, negX, x);
            });
        });

        // max(a, b) = IfThenElse(LessThanInteger(a, b), b, a)
        reg.register("Math", "max", args -> {
            requireArgs("Math.max", args, 2);
            return PirHelpers.readOnce(args.get(0), args.get(1), new PirType.IntegerType(), (a, b) ->
                    new PirTerm.IfThenElse(builtinApp2(DefaultFun.LessThanInteger, a, b), b, a));
        });

        // min(a, b) = IfThenElse(LessThanEqualsInteger(a, b), a, b)
        reg.register("Math", "min", args -> {
            requireArgs("Math.min", args, 2);
            return PirHelpers.readOnce(args.get(0), args.get(1), new PirType.IntegerType(), (a, b) ->
                    new PirTerm.IfThenElse(builtinApp2(DefaultFun.LessThanEqualsInteger, a, b), a, b));
        });

        reg.register("Math", "floorDiv", args -> {
            requireArgs("Math.floorDiv", args, 2);
            return builtinApp2(DefaultFun.DivideInteger, args.get(0), args.get(1));
        });

        reg.register("Math", "floorMod", args -> {
            requireArgs("Math.floorMod", args, 2);
            return builtinApp2(DefaultFun.ModInteger, args.get(0), args.get(1));
        });

        reg.register(LIB + "MathLib", "floorDiv", args -> {
            requireArgs("MathLib.floorDiv", args, 2);
            return builtinApp2(DefaultFun.DivideInteger, args.get(0), args.get(1));
        });

        reg.register(LIB + "MathLib", "floorMod", args -> {
            requireArgs("MathLib.floorMod", args, 2);
            return builtinApp2(DefaultFun.ModInteger, args.get(0), args.get(1));
        });
    }

    /**
     * Register JulcList factory methods as compiler intrinsics.
     * These allow on-chain code to create lists without going through ListsLib.
     */
    private static void registerCollectionFactories(StdlibRegistry reg) {
        // JulcList.empty() → MkNilData(unit)
        reg.register("JulcList", "empty", args -> {
            requireArgs("JulcList.empty", args, 0);
            return new PirTerm.App(
                    new PirTerm.Builtin(DefaultFun.MkNilData),
                    new PirTerm.Const(Constant.unit()));
        });

        // JulcList.of(a, b, c) → MkCons(a, MkCons(b, MkCons(c, MkNilData(unit))))
        reg.register("JulcList", "of", args -> {
            PirTerm result = new PirTerm.App(
                    new PirTerm.Builtin(DefaultFun.MkNilData),
                    new PirTerm.Const(Constant.unit()));
            for (int i = args.size() - 1; i >= 0; i--) {
                result = builtinApp2(DefaultFun.MkCons, args.get(i), result);
            }
            return result;
        });

        // JulcMap.empty() → MkNilPairData(unit)
        reg.register("JulcMap", "empty", args -> {
            requireArgs("JulcMap.empty", args, 0);
            return builtinApp1(DefaultFun.MkNilPairData, new PirTerm.Const(Constant.unit()));
        });

        // JulcArray.fromList(list) → ListToArray(list) — PV11 only
        reg.register("JulcArray", "fromList", args -> {
            requireArgs("JulcArray.fromList", args, 1);
            return builtinApp1(DefaultFun.ListToArray, args.get(0));
        }, LoweringRequirements.builtin(DefaultFun.ListToArray));
        // JulcArray.of(a, b, ...) is built by the typed lookup (the elements need their types);
        // this registration carries its target requirement.
        reg.register("JulcArray", "of", args -> {
            PirTerm result = builtinApp1(DefaultFun.MkNilData, new PirTerm.Const(Constant.unit()));
            for (int i = args.size() - 1; i >= 0; i--) {
                result = builtinApp2(DefaultFun.MkCons, args.get(i), result);
            }
            return builtinApp1(DefaultFun.ListToArray, result);
        }, LoweringRequirements.builtin(DefaultFun.ListToArray));
    }

    /**
     * Register .of() factory methods for ledger hash types.
     * On-chain, these are identity — the byte[] is already the underlying data.
     */
    private static void registerLedgerTypeFactories(StdlibRegistry reg) {
        String ledgerPkg = "org.julclang.ledger.";
        for (String type : List.of("PubKeyHash", "ScriptHash", "ValidatorHash",
                                    "PolicyId", "TokenName", "DatumHash", "TxId")) {
            reg.register(ledgerPkg + type, "of", args -> {
                requireArgs(type + ".of", args, 1);
                return args.get(0);
            });
        }
    }

    /**
     * Register Optional.of() and Optional.empty() factory methods.
     * On-chain, Optional follows Plutus Maybe convention:
     * Some(x) = ConstrData(0, [x]), None = ConstrData(1, []).
     *
     * Optional.of(x) is handled specially in the typed lookup override above
     * to get correct field type encoding. The registration here is a fallback
     * for the untyped lookup path (treats arg as already Data).
     */
    private static void registerOptionalFactories(StdlibRegistry reg) {
        // Register under both simple and FQCN for import flexibility
        for (String cls : List.of("Optional", "java.util.Optional")) {
            // Optional.of(x) — fallback for untyped lookup (arg assumed to be Data)
            reg.register(cls, "of", args -> {
                requireArgs("Optional.of", args, 1);
                var recordType = new PirType.RecordType("Optional",
                        List.of(new PirType.Field("value", new PirType.DataType())));
                return new PirTerm.DataConstr(0, recordType, List.of(args.get(0)));
            });

            // Optional.empty() → ConstrData(1, [])
            reg.register(cls, "empty", args -> {
                requireArgs("Optional.empty", args, 0);
                var recordType = new PirType.RecordType("Optional", List.of());
                return new PirTerm.DataConstr(1, recordType, List.of());
            });
        }
    }

    private static void requireArgs(String method, List<PirTerm> args, int expected) {
        if (args.size() != expected) {
            throw new IllegalArgumentException(
                    method + " expects " + expected + " arguments, got " + args.size());
        }
    }

    private static void requireMinArgs(String method, List<PirTerm> args, int minimum) {
        if (args.size() < minimum) {
            throw new IllegalArgumentException(
                    method + " expects at least " + minimum + " arguments, got " + args.size());
        }
    }

    private static PirTerm builtinApp1(DefaultFun fun, PirTerm arg) {
        return new PirTerm.App(new PirTerm.Builtin(fun), arg);
    }

    private static PirTerm builtinApp2(DefaultFun fun, PirTerm a, PirTerm b) {
        return new PirTerm.App(new PirTerm.App(new PirTerm.Builtin(fun), a), b);
    }

    private static PirTerm builtinApp3(DefaultFun fun, PirTerm a, PirTerm b, PirTerm c) {
        return new PirTerm.App(
                new PirTerm.App(
                        new PirTerm.App(new PirTerm.Builtin(fun), a),
                        b),
                c);
    }

    private static PirTerm builtinApp4(DefaultFun fun, PirTerm a, PirTerm b, PirTerm c, PirTerm d) {
        return new PirTerm.App(
                new PirTerm.App(
                        new PirTerm.App(
                                new PirTerm.App(new PirTerm.Builtin(fun), a), b), c), d);
    }

    // ---- Value factory methods ----

    private static final String LEDGER_PKG = "org.julclang.ledger.";

    /**
     * Register Value.zero(), Value.lovelace(amt), Value.singleton(policy, token, qty).
     * On-chain, Value is MapType (pair list). These produce raw pair lists;
     * DataConstr field encoding applies MapData when stored in records.
     */
    private static void registerValueFactories(StdlibRegistry reg) {
        String V = LEDGER_PKG + "Value";

        // Value.zero() → empty pair list, wrapped as MapData for Data encoding
        reg.register(V, "zero", args -> {
            requireArgs("Value.zero", args, 0);
            return builtinApp1(DefaultFun.MapData,
                    builtinApp1(DefaultFun.MkNilPairData, new PirTerm.Const(Constant.unit())));
        });

        // Value.lovelace(amount) → {emptyBS → {emptyBS → amount}}
        reg.register(V, "lovelace", args -> {
            requireArgs("Value.lovelace", args, 1);
            var amt = args.get(0);
            var unit = new PirTerm.Const(Constant.unit());
            var emptyBS = new PirTerm.Const(Constant.byteString(new byte[0]));
            var emptyPairList = builtinApp1(DefaultFun.MkNilPairData, unit);
            // Inner map: {emptyBS → IData(amt)}
            var innerPair = builtinApp2(DefaultFun.MkPairData,
                    builtinApp1(DefaultFun.BData, emptyBS),
                    builtinApp1(DefaultFun.IData, amt));
            var innerList = builtinApp2(DefaultFun.MkCons, innerPair, emptyPairList);
            // Outer map: {emptyBS → MapData(innerList)}
            var outerPair = builtinApp2(DefaultFun.MkPairData,
                    builtinApp1(DefaultFun.BData, emptyBS),
                    builtinApp1(DefaultFun.MapData, innerList));
            return builtinApp1(DefaultFun.MapData,
                    builtinApp2(DefaultFun.MkCons, outerPair,
                            builtinApp1(DefaultFun.MkNilPairData, unit)));
        });

        // Value.singleton(policy, token, qty) → {policy → {token → qty}}
        reg.register(V, "singleton", args -> {
            requireArgs("Value.singleton", args, 3);
            var policy = args.get(0);
            var token = args.get(1);
            var qty = args.get(2);
            var unit = new PirTerm.Const(Constant.unit());
            var emptyPairList = builtinApp1(DefaultFun.MkNilPairData, unit);
            // Inner map: {BData(token) → IData(qty)}
            var innerPair = builtinApp2(DefaultFun.MkPairData,
                    builtinApp1(DefaultFun.BData, token),
                    builtinApp1(DefaultFun.IData, qty));
            var innerList = builtinApp2(DefaultFun.MkCons, innerPair, emptyPairList);
            // Outer map: {BData(policy) → MapData(innerList)}
            var outerPair = builtinApp2(DefaultFun.MkPairData,
                    builtinApp1(DefaultFun.BData, policy),
                    builtinApp1(DefaultFun.MapData, innerList));
            return builtinApp1(DefaultFun.MapData,
                    builtinApp2(DefaultFun.MkCons, outerPair,
                            builtinApp1(DefaultFun.MkNilPairData, unit)));
        });
    }

    // ---- Interval factory methods ----

    /**
     * Register Interval.always(), never(), after(t), before(t), between(a,b).
     * Interval on-chain: Constr(0, [lower_bound, upper_bound]).
     * IntervalBound: Constr(0, [bound_type, inclusive_bool]).
     * IntervalBoundType: NegInf→Constr(0,[]), Finite(t)→Constr(1,[IData(t)]), PosInf→Constr(2,[]).
     */
    private static void registerIntervalFactories(StdlibRegistry reg) {
        String I = LEDGER_PKG + "Interval";

        // Interval.always() → Interval(IB(NegInf, True), IB(PosInf, True))
        reg.register(I, "always", args -> {
            requireArgs("Interval.always", args, 0);
            return intervalConstr(
                    intervalBound(negInf(), boolTrue()),
                    intervalBound(posInf(), boolTrue()));
        });

        // Interval.never() → Interval(IB(PosInf, True), IB(NegInf, True))
        reg.register(I, "never", args -> {
            requireArgs("Interval.never", args, 0);
            return intervalConstr(
                    intervalBound(posInf(), boolTrue()),
                    intervalBound(negInf(), boolTrue()));
        });

        // Interval.after(time) → Interval(IB(Finite(time), True), IB(PosInf, True))
        reg.register(I, "after", args -> {
            requireArgs("Interval.after", args, 1);
            return intervalConstr(
                    intervalBound(finite(args.get(0)), boolTrue()),
                    intervalBound(posInf(), boolTrue()));
        });

        // Interval.before(time) → Interval(IB(NegInf, True), IB(Finite(time), True))
        reg.register(I, "before", args -> {
            requireArgs("Interval.before", args, 1);
            return intervalConstr(
                    intervalBound(negInf(), boolTrue()),
                    intervalBound(finite(args.get(0)), boolTrue()));
        });

        // Interval.between(from, to) → Interval(IB(Finite(from), True), IB(Finite(to), True))
        reg.register(I, "between", args -> {
            requireArgs("Interval.between", args, 2);
            return intervalConstr(
                    intervalBound(finite(args.get(0)), boolTrue()),
                    intervalBound(finite(args.get(1)), boolTrue()));
        });
    }

    // -- Interval PIR construction helpers --

    private static PirTerm boolTrue() {
        return new PirTerm.DataConstr(1, new PirType.RecordType("True", List.of()), List.of());
    }

    private static PirTerm negInf() {
        return new PirTerm.DataConstr(0, new PirType.RecordType("NegInf", List.of()), List.of());
    }

    private static PirTerm posInf() {
        return new PirTerm.DataConstr(2, new PirType.RecordType("PosInf", List.of()), List.of());
    }

    /** Finite(time) → Constr(1, [IData(time)]). Field is IntegerType so UplcGenerator wraps with IData. */
    private static PirTerm finite(PirTerm time) {
        var type = new PirType.RecordType("Finite",
                List.of(new PirType.Field("time", new PirType.IntegerType())));
        return new PirTerm.DataConstr(1, type, List.of(time));
    }

    /** IntervalBound(boundType, inclusive) → Constr(0, [boundType, inclusive]).
     *  Both fields are DataType (already ConstrData-encoded). */
    private static PirTerm intervalBound(PirTerm boundType, PirTerm inclusive) {
        var type = new PirType.RecordType("IntervalBound", List.of(
                new PirType.Field("boundType", new PirType.DataType()),
                new PirType.Field("isInclusive", new PirType.DataType())));
        return new PirTerm.DataConstr(0, type, List.of(boundType, inclusive));
    }

    /** Interval(lower, upper) → Constr(0, [lower, upper]).
     *  Both fields are DataType (already ConstrData-encoded IntervalBounds). */
    private static PirTerm intervalConstr(PirTerm lower, PirTerm upper) {
        var type = new PirType.RecordType("Interval", List.of(
                new PirType.Field("from", new PirType.DataType()),
                new PirType.Field("to", new PirType.DataType())));
        return new PirTerm.DataConstr(0, type, List.of(lower, upper));
    }
}

package org.julclang.compiler.uplc.compact;

import org.julclang.core.Constant;
import org.julclang.core.DefaultUni;
import org.julclang.core.PlutusData;
import org.julclang.core.Term;

import java.util.ArrayDeque;
import java.util.List;

/**
 * Whether two terms are the same but for the names of their binders, constants compared by their type and value. It takes
 * no stack, where {@code equals} of a constant or of Data recurses.
 */
final class SameTerm {

    /** Corresponding parts of the two, one after the other: terms, constants, Data or types. */
    private final ArrayDeque<Object> pending = new ArrayDeque<>();

    private SameTerm() {
    }

    static boolean same(Term one, Term other) {
        return new SameTerm().compare(one, other);
    }

    private boolean compare(Object one, Object other) {
        push(one, other);
        while (!pending.isEmpty()) {
            var x = pending.pop();
            var y = pending.pop();
            if (x != y && !parts(x, y)) return false;
        }
        return true;
    }

    private boolean push(Object one, Object other) {
        pending.push(other);
        pending.push(one);
        return true;
    }

    private boolean push(List<?> one, List<?> other) {
        if (one.size() != other.size()) return false;
        for (int i = 0; i < one.size(); i++) push(one.get(i), other.get(i));
        return true;
    }

    /** Whether the two differ in nothing but their parts, which are still to be compared. */
    private boolean parts(Object one, Object other) {
        return switch (one) {
            case Term.Var(var name) -> other instanceof Term.Var(var same) && name.index() == same.index();
            case Term.Lam(_, var body) -> other instanceof Term.Lam(_, var same) && push(body, same);
            case Term.Apply(var function, var argument) -> other instanceof Term.Apply(var sameFunction, var sameArgument)
                    && push(function, sameFunction) && push(argument, sameArgument);
            case Term.Force(var inner) -> other instanceof Term.Force(var same) && push(inner, same);
            case Term.Delay(var inner) -> other instanceof Term.Delay(var same) && push(inner, same);
            case Term.Constr(var tag, var fields) -> other instanceof Term.Constr(var sameTag, var same) && tag == sameTag && push(fields, same);
            case Term.Case(var scrutinee, var branches) -> other instanceof Term.Case(var sameScrutinee, var same)
                    && push(scrutinee, sameScrutinee) && push(branches, same);
            case Term.Const(var value) -> other instanceof Term.Const(var same) && push(value, same);
            case Constant.ListConst list -> other instanceof Constant.ListConst same && push(list.elemType(), same.elemType())
                    && push(list.values(), same.values());
            case Constant.ArrayConst array -> other instanceof Constant.ArrayConst same && push(array.elemType(), same.elemType())
                    && push(array.values(), same.values());
            case Constant.PairConst(var first, var second) -> other instanceof Constant.PairConst(var sameFirst, var sameSecond)
                    && push(first, sameFirst) && push(second, sameSecond);
            case Constant.DataConst(var data) -> other instanceof Constant.DataConst(var same) && push(data, same);
            case PlutusData.ConstrData constr -> other instanceof PlutusData.ConstrData same
                    && constr.constructorTag().equals(same.constructorTag()) && push(constr.fields(), same.fields());
            case PlutusData.ListData(var items) -> other instanceof PlutusData.ListData(var same) && push(items, same);
            case PlutusData.MapData(var entries) -> other instanceof PlutusData.MapData(var same) && push(entries, same);
            case PlutusData.Pair(var key, var value) -> other instanceof PlutusData.Pair(var sameKey, var sameValue)
                    && push(key, sameKey) && push(value, sameValue);
            case DefaultUni.Apply(var function, var argument) -> other instanceof DefaultUni.Apply(var sameFunction, var sameArgument)
                    && push(function, sameFunction) && push(argument, sameArgument);
            // What has no parts: builtins, errors, the other constants, integers and bytes of Data, and the other types.
            default -> one.equals(other);
        };
    }
}

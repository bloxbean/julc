package org.julclang.compiler.uplc.compact;

import org.julclang.core.Constant;
import org.julclang.core.DefaultFun;
import org.julclang.core.Term;

import java.util.List;

/**
 * Rewrites like those of ADR-079, each without one of its side conditions. They are small and recursive: they exist to be
 * caught ({@link CompactOracleTest}).
 */
enum CompactUnsoundRewrite {
    /** D5b of a binding that is read once, wherever that is. */
    INLINE_ANYWHERE,
    /** D5b of a binding that is read more than once. */
    INLINE_REPEATED,
    /** D5's unused bindings, whatever the value does. */
    DROP_ANY_UNUSED,
    /** D5's unused bindings of forced builtins, however often they are forced. */
    DROP_OVER_FORCED,
    /** D5's unused bindings of constructors, whatever their fields do. */
    DROP_ANY_CONSTR,
    /** D6's {@code case c False True} of any {@code c}. */
    UNPROVEN_BOOLEAN,
    /** D6's case of a case, with the branches the wrong way round. */
    SWAPPED_BRANCHES,
    /** D6's {@code [t (error)]} of any {@code t}. */
    ERROR_BEFORE_FUNCTION,
    /** A {@code case} of a constructor whose tag is cut to 32 bits. */
    NARROW_TAG,
    /** D9's {@code constrData} of any tag. */
    FOLD_ANY_TAG,
    /** D9's {@code mkNilData} of any constant. */
    FOLD_ANY_NIL,
    /** D6's binding that moves out of a scrutinee, without shifting what it moves around. */
    FLOAT_WITHOUT_SHIFT,
    /** D7 of a call that is repeated in a constructor, whatever is evaluated before it. */
    HOIST_PAST_AN_EFFECT,
    /** D3's {@code equalsByteString v v}, left out as always true. */
    DROP_EQUALITY,
    /** A call whose arguments are literals, computed at compile time. */
    FOLD_AN_ADDITION,
    /** The operands of an addition, exchanged where that is the only difference. */
    SWAP_AN_ADDITION;

    Term apply(Term term) {
        return rewrite(TestTerms.mapChildren(term, this::apply));
    }

    private Term rewrite(Term term) {
        return switch (this) {
            case INLINE_ANYWHERE -> inline(term, 1);
            case INLINE_REPEATED -> inline(term, 2);
            case DROP_ANY_UNUSED -> inline(term, 0);
            case DROP_OVER_FORCED -> term instanceof Term.Apply(Term.Lam _, Term.Force _) ? inline(term, 0) : term;
            case DROP_ANY_CONSTR -> term instanceof Term.Apply(Term.Lam _, Term.Constr _) ? inline(term, 0) : term;
            case UNPROVEN_BOOLEAN -> term instanceof Term.Case(var condition, var branches) && branches.size() == 2
                    && isBool(branches.get(0), false) && isBool(branches.get(1), true) ? condition : term;
            case SWAPPED_BRANCHES -> term instanceof Term.Case(Term.Case(var condition, var inner), var branches)
                    && inner.size() == 2 && branches.size() == 2 && isBool(inner.get(0), false) && isBool(inner.get(1), true)
                    ? new Term.Case(condition, List.of(branches.get(1), branches.get(0))) : term;
            case ERROR_BEFORE_FUNCTION -> term instanceof Term.Apply(_, Term.Error error) ? error : term;
            case NARROW_TAG -> term instanceof Term.Case(Term.Constr(var tag, var fields), var branches) && fields.isEmpty()
                    && (int) tag >= 0 && (int) tag < branches.size() ? branches.get((int) tag) : term;
            case FOLD_ANY_TAG -> term instanceof Term.Apply(Term.Apply(Term.Builtin(var fun), Term.Const(Constant.IntegerConst(var tag))), _)
                    && fun == DefaultFun.ConstrData && tag.signum() < 0 ? CompactPrograms.data(0) : term;
            case FOLD_ANY_NIL -> term instanceof Term.Apply(Term.Builtin(var fun), Term.Const _) && fun == DefaultFun.MkNilData
                    ? CompactPrograms.constant(new Constant.ListConst(org.julclang.core.DefaultUni.DATA, List.of())) : term;
            case FLOAT_WITHOUT_SHIFT -> term instanceof Term.Case(Term.Apply(Term.Lam(var name, var body), var value), var branches)
                    ? Term.apply(Term.lam(name, new Term.Case(body, branches)), value) : term;
            case HOIST_PAST_AN_EFFECT -> term instanceof Term.Constr(var tag, var fields) && fields.size() > 1
                    && fields.getLast() instanceof Term.Apply call && !(call.function() instanceof Term.Lam)
                    ? Term.apply(Term.lam("hoisted", new Term.Constr(tag, java.util.stream.Stream.concat(
                            fields.subList(0, fields.size() - 1).stream().map(field -> TestTerms.shift(field, 1)),
                            java.util.stream.Stream.of(Term.var(1))).toList())), call) : term;
            case DROP_EQUALITY -> term instanceof Term.Apply(Term.Apply(Term.Builtin(var fun), var one), var other)
                    && fun == DefaultFun.EqualsByteString && one.equals(other) ? CompactPrograms.bool(true) : term;
            case FOLD_AN_ADDITION -> addition(term) && left(term) instanceof Term.Const(Constant.IntegerConst(var a))
                    && right(term) instanceof Term.Const(Constant.IntegerConst(var b))
                    && a.bitLength() < 64 && b.bitLength() < 64 ? CompactPrograms.constant(Constant.integer(a.add(b))) : term;
            case SWAP_AN_ADDITION -> addition(term) && left(term) instanceof Term.Const && right(term) instanceof Term.Const
                    ? CompactPrograms.add(right(term), left(term)) : term;
        };
    }

    private static Term inline(Term term, int uses) {
        if (!(term instanceof Term.Apply(Term.Lam(_, var body), var value))) return term;
        return TestTerms.uses(body) == uses ? TestTerms.substitute(body, value) : term;
    }

    private static boolean addition(Term term) {
        return term instanceof Term.Apply(Term.Apply(Term.Builtin(var fun), _), _) && fun == DefaultFun.AddInteger;
    }

    private static Term left(Term call) {
        return ((Term.Apply) ((Term.Apply) call).function()).argument();
    }

    private static Term right(Term call) {
        return ((Term.Apply) call).argument();
    }

    private static boolean isBool(Term term, boolean value) {
        return term instanceof Term.Const(Constant.BoolConst(var constant)) && constant == value;
    }
}

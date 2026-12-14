package org.julclang.compiler.boundary;

import org.julclang.compiler.pir.PirHelpers;
import org.julclang.compiler.pir.PirTerm;
import org.julclang.compiler.pir.PirType;
import org.julclang.core.Constant;
import org.julclang.core.DefaultFun;
import org.julclang.core.recursion.Trampoline;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.function.UnaryOperator;

/**
 * Defective boundary checkers, for the oracle's self-test (ADR-079 V6): each is today's checker with one of the defects
 * of an earlier draft of D3, made by rewriting the PIR a real compilation lowers. No main code is involved, and no D3:
 * the rewrites only recognise the shapes today's generator writes, by the names it gives its binders.
 */
enum BoundaryMutants {
    /** CX2: the byte string equality is dropped, so nothing applies {@code EqualsByteString}'s operand limit. */
    DROPPED_BYTES_EQUALITY("CX2"),
    /** CL2/CX5: in a sparse sum's chain, a tag that does not match fails instead of answering False. */
    FAILS_ON_SPARSE_TAG_MISMATCH("CL2/CX5"),
    /** CX24: the first constructor with the value's tag decides, as a {@code Case} on the tag would. */
    FIRST_TAG_DECIDES("CX24"),
    /** CX60: a short field list fails by {@code error} and not by {@code headList} of the empty list. */
    NIL_BRANCH_IS_ERROR("CX60"),
    /** A record's (or unit's) constructor tag is not compared. */
    DROPPED_RECORD_TAG("wrong tag"),
    /** A field list is not required to end. */
    DROPPED_FIELD_COUNT("field count");

    final String defect;

    BoundaryMutants(String defect) {
        this.defect = defect;
    }

    /** A rewritten term and the number of places rewritten. */
    record Rewritten(PirTerm term, int sites) { }

    /** The checker's binder: every rewrite stays inside the {@code letrec} that binds it, body included. */
    private static final String CHECKER = "#__julc-boundary-check";

    Rewritten apply(PirTerm program) {
        int[] sites = {0};
        PirTerm term = bottomUp(program, outer -> {
            if (!(outer instanceof PirTerm.LetRec checker) || !checker.bindings().getFirst().name().equals(CHECKER))
                return outer;
            PirTerm inside = bottomUp(checker, node -> {
                PirTerm rewritten = rewrite(node);
                if (rewritten != node) sites[0]++;
                return rewritten;
            });
            if (this != DROPPED_RECORD_TAG || !(inside instanceof PirTerm.LetRec rewritten)) return inside;
            // checkRecordComponents: the root record's tag test is the body itself.
            PirTerm root = droppedTag(rewritten.body());
            if (root != rewritten.body()) sites[0]++;
            return new PirTerm.LetRec(rewritten.bindings(), root);
        });
        return new Rewritten(term, sites[0]);
    }

    private PirTerm rewrite(PirTerm node) {
        return switch (this) {
            case DROPPED_BYTES_EQUALITY -> isCall(node, DefaultFun.EqualsByteString, 2)
                    && argument(node, 0).equals(argument(node, 1)) ? TRUE : node;
            case NIL_BRANCH_IS_ERROR -> node instanceof PirTerm.Let let && let.name().startsWith("#__field-")
                    && isCall(let.value(), DefaultFun.HeadList, 1)
                    ? new PirTerm.IfThenElse(call(DefaultFun.NullList, argument(let.value(), 0)),
                            new PirTerm.Error(new PirType.BoolType()), node)
                    : node;
            case DROPPED_RECORD_TAG -> withBody(node, body(node) == null ? null : droppedTag(body(node)));
            case DROPPED_FIELD_COUNT -> isCall(node, DefaultFun.NullList, 1)
                    && !(argument(node, 0) instanceof PirTerm.Var list
                            && (list.name().startsWith("#__items-") || list.name().startsWith("#__entries-")))
                    ? TRUE : node;
            case FAILS_ON_SPARSE_TAG_MISMATCH, FIRST_TAG_DECIDES ->
                    withBody(node, body(node) == null ? null : sum(body(node)));
        };
    }

    /** The body under a constructor pair's binder, as the generator writes it or as pair destructuring leaves it. */
    private static PirTerm body(PirTerm node) {
        if (node instanceof PirTerm.PairMatch match && isCall(match.scrutinee(), DefaultFun.UnConstrData, 1)) return match.body();
        if (node instanceof PirTerm.Let let && isCall(let.value(), DefaultFun.UnConstrData, 1)) return let.body();
        return null;
    }

    private static PirTerm withBody(PirTerm node, PirTerm body) {
        if (body == null || body == body(node)) return node;
        return node instanceof PirTerm.PairMatch match
                ? new PirTerm.PairMatch(match.scrutinee(), match.pairType(), match.firstName(), match.secondName(), body)
                : new PirTerm.Let(((PirTerm.Let) node).name(), ((PirTerm.Let) node).value(), body);
    }

    /** {@code if tag == k then fields else False}, a record's or unit's whole check, without its tag test. */
    private static PirTerm droppedTag(PirTerm check) {
        return check instanceof PirTerm.IfThenElse test && FALSE.equals(test.elseBranch()) && tagTest(test.cond()) != null
                ? test.thenBranch() : check;
    }

    /** The chain {@code if (if tag == k then fields else False) then True else rest}, alternative by alternative. */
    private PirTerm sum(PirTerm check) {
        var alternatives = new ArrayList<PirTerm.IfThenElse>();
        PirTerm rest = check;
        while (rest instanceof PirTerm.IfThenElse or && TRUE.equals(or.thenBranch())
                && or.cond() instanceof PirTerm.IfThenElse and && FALSE.equals(and.elseBranch())
                && tagTest(and.cond()) != null) {
            alternatives.add(and);
            rest = or.elseBranch();
        }
        if (!FALSE.equals(rest) || alternatives.isEmpty()) return check;
        var tags = alternatives.stream().map(a -> tagTest(a.cond())).toList();
        boolean dense = tags.size() >= 2;
        for (int i = 0; i < tags.size(); i++) dense &= tags.get(i).equals(BigInteger.valueOf(i));
        boolean distinct = new HashSet<>(tags).size() == tags.size();
        if (this == FAILS_ON_SPARSE_TAG_MISMATCH && (dense || tags.size() < 2 || !distinct)) return check;
        PirTerm chain = FALSE;
        for (int i = alternatives.size() - 1; i >= 0; i--) {
            var alternative = alternatives.get(i);
            chain = this == FIRST_TAG_DECIDES
                    ? new PirTerm.IfThenElse(alternative.cond(), alternative.thenBranch(), chain)
                    : new PirTerm.IfThenElse(new PirTerm.IfThenElse(alternative.cond(), alternative.thenBranch(),
                            new PirTerm.Error(new PirType.BoolType())), TRUE, chain);
        }
        return chain;
    }

    // ---- shapes ----

    private static final PirTerm TRUE = new PirTerm.Const(Constant.bool(true));
    private static final PirTerm FALSE = new PirTerm.Const(Constant.bool(false));

    /** {@code k} of {@code equalsInteger tag k}, or null; the tag is {@code fstPair p} or what pair destructuring bound. */
    private static BigInteger tagTest(PirTerm term) {
        if (!isCall(term, DefaultFun.EqualsInteger, 2)) return null;
        PirTerm tag = argument(term, 0);
        boolean isTag = isCall(tag, DefaultFun.FstPair, 1) || tag instanceof PirTerm.Var v && v.name().startsWith("#pair-first-");
        return isTag && argument(term, 1) instanceof PirTerm.Const constant
                && constant.value() instanceof Constant.IntegerConst integer ? integer.value() : null;
    }

    private static boolean isCall(PirTerm term, DefaultFun fun, int arity) {
        for (int i = 0; i < arity; i++) {
            if (!(term instanceof PirTerm.App app)) return false;
            term = app.function();
        }
        return term instanceof PirTerm.Builtin builtin && builtin.fun() == fun;
    }

    /** Argument {@code index} of a unary or binary call. */
    private static PirTerm argument(PirTerm call, int index) {
        var app = (PirTerm.App) call;
        if (app.function() instanceof PirTerm.App first) return index == 0 ? first.argument() : app.argument();
        return app.argument();
    }

    private static PirTerm call(DefaultFun fun, PirTerm argument) {
        return new PirTerm.App(new PirTerm.Builtin(fun), argument);
    }

    static PirTerm bottomUp(PirTerm term, UnaryOperator<PirTerm> rewrite) {
        return walk(term, rewrite).run();
    }

    private static Trampoline<PirTerm> walk(PirTerm term, UnaryOperator<PirTerm> rewrite) {
        return Trampoline.defer(() -> PirHelpers.traverseChildren(term, child -> walk(child, rewrite)).map(rewrite::apply));
    }
}

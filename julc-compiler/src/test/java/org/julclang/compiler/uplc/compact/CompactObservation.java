package org.julclang.compiler.uplc.compact;

import org.julclang.compiler.CompilerTestVm;
import org.julclang.core.Constant;
import org.julclang.core.DefaultUni;
import org.julclang.core.PlutusData;
import org.julclang.core.Program;
import org.julclang.core.Term;
import org.julclang.vm.EvalResult;
import org.julclang.vm.ExBudget;
import org.julclang.vm.JulcVm;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * What a program can be seen to do (ADR-079 I1): whether it returns or fails, with which text and which traces, and what
 * it returns. A constant is compared structurally, a constructor by its tag and by each field, and a function or a thunk by
 * applying, forcing and matching it, to a bounded depth. Every test that two programs mean the same uses this observation,
 * so {@link CompactOracleTest} first shows that it tells programs apart that differ.
 * <p>
 * Everything is asked of the program itself, in a context around it, never of the result the VM reports: a probe of a
 * returned function runs the program again, and traces again.
 */
final class CompactObservation {

    /** How deep a result is taken apart. */
    static final int DEPTH = 3;
    private static final ExBudget BUDGET = new ExBudget(2_000_000_000L, 14_000_000L);
    private static final ThreadLocal<JulcVm> VM = ThreadLocal.withInitial(CompilerTestVm::pv11);

    /** How two observations compare. A run that ended for lack of budget says nothing but what it had traced. */
    enum Verdict { SAME, DIFFERENT, INCONCLUSIVE }

    /**
     * One run: what ran, how it ended, what it returned or failed with, its traces, and the runs that take a result apart.
     * Two programs that are observed to do the same have the same probes, one by one.
     */
    record Run(Term program, Ending ending, String value, List<String> traces, List<Run> probes) {
        enum Ending { RETURNED, FAILED, EXHAUSTED }
    }

    private CompactObservation() {
    }

    static Run of(Term program) {
        return of(program, DEPTH);
    }

    /** Whether two programs are observed to do the same. */
    static Verdict compare(Term one, Term other) {
        return compare(of(one), of(other));
    }

    /**
     * Probe by probe: a probe that ended for lack of budget on one side says nothing, and the others still say what they say.
     */
    static Verdict compare(Run one, Run other) {
        if (one.ending() == Run.Ending.EXHAUSTED || other.ending() == Run.Ending.EXHAUSTED) {
            return couldContinueAlike(one.traces(), one.ending() == Run.Ending.EXHAUSTED, other.traces(),
                    other.ending() == Run.Ending.EXHAUSTED) ? Verdict.INCONCLUSIVE : Verdict.DIFFERENT;
        }
        if (one.ending() != other.ending() || !one.value().equals(other.value()) || !one.traces().equals(other.traces())
                || one.probes().size() != other.probes().size()) return Verdict.DIFFERENT;
        var verdict = Verdict.SAME;
        for (int i = 0; i < one.probes().size(); i++) {
            var probe = compare(one.probes().get(i), other.probes().get(i));
            if (probe == Verdict.DIFFERENT) return probe;
            if (probe == Verdict.INCONCLUSIVE) verdict = probe;
        }
        return verdict;
    }

    /** Whether two runs, of which one at least is unfinished, can still trace the same: one that ended has no trace to come. */
    static boolean couldContinueAlike(List<String> one, boolean oneUnfinished, List<String> other, boolean otherUnfinished) {
        int common = Math.min(one.size(), other.size());
        return one.subList(0, common).equals(other.subList(0, common)) && (oneUnfinished || one.size() >= other.size())
                && (otherUnfinished || other.size() >= one.size());
    }

    static Run of(Term program, int depth) {
        return switch (VM.get().evaluate(Program.plutusV3(program), BUDGET)) {
            case EvalResult.Failure failure -> new Run(program, Run.Ending.FAILED, failure.error(), failure.traces(), List.of());
            case EvalResult.BudgetExhausted exhausted -> new Run(program, Run.Ending.EXHAUSTED, "", exhausted.traces(), List.of());
            case EvalResult.Success success -> returned(program, success, depth);
        };
    }

    /** A run of {@code program} that returned, with what is seen of the value that the VM reports. */
    private static Run returned(Term program, EvalResult.Success success, int depth) {
        var probes = new ArrayList<Run>();
        String value;
        switch (success.resultTerm()) {
            case Term.Const(var constant) -> value = constant(constant);
            case Term.Constr(var tag, var fields) -> {
                value = "constr " + Long.toUnsignedString(tag) + " " + fields.size();
                for (int i = 0; i < fields.size() && depth > 0; i++) {
                    // A case with a branch for every tag up to this one can be written down only so far; past that the field
                    // is the VM's own, whose functions have nothing left of the program around them but what they hold.
                    probes.add(tag >= 0 && tag < 1_024 ? of(field(program, tag, fields.size(), i), depth - 1)
                            : of(fields.get(i), depth - 1));
                }
            }
            default -> {
                value = "a function or thunk";
                if (depth > 0) {
                    for (var use : uses(program)) probes.add(of(use, depth - 1));
                }
                if (depth == DEPTH) {
                    for (var argument : ARGUMENTS) probes.add(of(Term.apply(program, argument), depth - 1));
                }
            }
        }
        return new Run(program, Run.Ending.RETURNED, value, success.traces(), List.copyOf(probes));
    }

    /** {@code case program of} a branch for each tag, of which {@code tag}'s gives the field {@code i}. */
    private static Term field(Term program, long tag, int fields, int i) {
        var branches = new ArrayList<Term>();
        for (long other = 0; other < tag; other++) branches.add(Term.error());
        Term select = Term.var(fields - i);
        for (int j = 0; j < fields; j++) select = Term.lam("f", select);
        branches.add(select);
        return new Term.Case(program, branches);
    }

    /** More arguments, of every kind and around the numbers that programs compare with, for a result that is a function. */
    private static final List<Term> ARGUMENTS = arguments();

    private static List<Term> arguments() {
        var arguments = new ArrayList<Term>();
        for (var value : List.of(BigInteger.ONE.negate(), BigInteger.ZERO, BigInteger.TWO, BigInteger.valueOf(3), BigInteger.valueOf(4),
                BigInteger.ONE.shiftLeft(64))) {
            arguments.add(Term.const_(Constant.integer(value)));
        }
        for (int size : new int[] {0, 1, 2}) arguments.add(Term.const_(Constant.byteString(new byte[size])));
        arguments.add(Term.const_(Constant.string("a")));
        arguments.add(Term.const_(Constant.unit()));
        arguments.add(Term.const_(Constant.bool(false)));
        arguments.add(Term.const_(new Constant.PairConst(Constant.integer(1), Constant.integer(2))));
        arguments.add(Term.const_(new Constant.ListConst(DefaultUni.DATA, List.of())));
        arguments.add(Term.const_(Constant.data(new PlutusData.ConstrData(1, List.of(new PlutusData.IntData(BigInteger.TEN))))));
        arguments.add(Term.const_(Constant.data(new PlutusData.ListData(List.of()))));
        arguments.add(new Term.Constr(0, List.of(Term.const_(Constant.integer(5)))));
        arguments.add(new Term.Constr(1, List.of()));
        arguments.add(Term.delay(Term.const_(Constant.integer(6))));
        return List.copyOf(arguments);
    }

    /** Every way to use a function or a thunk, on arguments of the kinds a program is written for. */
    private static List<Term> uses(Term program) {
        Term one = Term.const_(Constant.integer(BigInteger.ONE));
        Term data = Term.const_(Constant.data(new PlutusData.IntData(BigInteger.TWO)));
        Term list = Term.const_(new Constant.ListConst(DefaultUni.DATA,
                List.of(Constant.data(new PlutusData.IntData(BigInteger.ONE)))));
        return List.of(Term.force(program), Term.apply(program, one),
                Term.apply(program, Term.const_(Constant.bool(true))), Term.apply(program, data), Term.apply(program, list),
                Term.apply(program, Term.lam("x", Term.var(1))), new Term.Case(program, List.of(one, one)));
    }

    /** A text that no other constant has, whatever is in its strings. */
    static String constant(Constant constant) {
        return sized(switch (constant) {
            case Constant.IntegerConst(var value) -> "integer " + value.toString(16);
            case Constant.ByteStringConst bytes -> "bytes " + HexFormat.of().formatHex(bytes.value());
            case Constant.StringConst(var value) -> "string " + value;
            case Constant.UnitConst _ -> "unit";
            case Constant.BoolConst(var value) -> "bool " + value;
            case Constant.DataConst(var data) -> "data " + data(data);
            case Constant.ListConst list -> "list " + list.elemType() + constants(list.values());
            case Constant.ArrayConst array -> "array " + array.elemType() + constants(array.values());
            case Constant.PairConst(var first, var second) -> "pair " + constants(List.of(first, second));
            case Constant.ValueConst value -> {
                var text = new StringBuilder("value ").append(value.entries().size());
                for (var entry : value.entries()) {
                    text.append(' ').append(HexFormat.of().formatHex(entry.policyId())).append(' ').append(entry.tokens().size());
                    for (var token : entry.tokens()) {
                        text.append(' ').append(HexFormat.of().formatHex(token.tokenName())).append(' ').append(token.quantity());
                    }
                }
                yield text.toString();
            }
            case Constant.Bls12_381_G1Element element -> "g1 " + HexFormat.of().formatHex(element.value());
            case Constant.Bls12_381_G2Element element -> "g2 " + HexFormat.of().formatHex(element.value());
            case Constant.Bls12_381_MlResult element -> "ml " + HexFormat.of().formatHex(element.value());
        });
    }

    private static String constants(List<Constant> constants) {
        var text = new StringBuilder(" ").append(constants.size());
        constants.forEach(constant -> text.append(' ').append(constant(constant)));
        return text.toString();
    }

    private static String data(PlutusData data) {
        return sized(switch (data) {
            case PlutusData.ConstrData constr -> "constr " + constr.constructorTag() + datas(constr.fields());
            case PlutusData.ListData(var items) -> "list" + datas(items);
            case PlutusData.MapData(var entries) -> {
                var text = new StringBuilder("map ").append(entries.size());
                entries.forEach(entry -> text.append(' ').append(data(entry.key())).append(' ').append(data(entry.value())));
                yield text.toString();
            }
            case PlutusData.IntData(var value) -> "i " + value.toString(16);
            case PlutusData.BytesData bytes -> "b " + HexFormat.of().formatHex(bytes.value());
        });
    }

    private static String datas(List<PlutusData> items) {
        var text = new StringBuilder(" ").append(items.size());
        items.forEach(item -> text.append(' ').append(data(item)));
        return text.toString();
    }

    private static String sized(String text) {
        return text.length() + ":" + text;
    }
}

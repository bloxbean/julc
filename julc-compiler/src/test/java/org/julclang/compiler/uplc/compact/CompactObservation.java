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

    /** One run: how it ended, what it returned as text that identifies it, and its traces. */
    record Run(Ending ending, String value, List<String> traces) {
        enum Ending { RETURNED, FAILED, EXHAUSTED }

        boolean exhausted() {
            return ending == Ending.EXHAUSTED || value.contains(EXHAUSTED_PROBE);
        }
    }

    private static final String EXHAUSTED_PROBE = "<<exhausted>>";

    private CompactObservation() {
    }

    static Run of(Term program) {
        return of(program, DEPTH);
    }

    /** Whether two programs are observed to do the same. */
    static Verdict compare(Term one, Term other) {
        return compare(of(one), of(other));
    }

    static Verdict compare(Run one, Run other) {
        if (one.ending() == Run.Ending.EXHAUSTED || other.ending() == Run.Ending.EXHAUSTED) {
            int common = Math.min(one.traces().size(), other.traces().size());
            return one.traces().subList(0, common).equals(other.traces().subList(0, common))
                    ? Verdict.INCONCLUSIVE : Verdict.DIFFERENT;
        }
        if (one.equals(other)) return one.exhausted() ? Verdict.INCONCLUSIVE : Verdict.SAME;
        // The two ended alike and only a probe of a result ran out of budget on one side.
        boolean probe = one.ending() == other.ending() && one.traces().equals(other.traces())
                && (one.exhausted() || other.exhausted());
        return probe ? Verdict.INCONCLUSIVE : Verdict.DIFFERENT;
    }

    static Run of(Term program, int depth) {
        return switch (VM.get().evaluate(Program.plutusV3(program), BUDGET)) {
            case EvalResult.Failure failure -> new Run(Run.Ending.FAILED, sized(failure.error()), failure.traces());
            case EvalResult.BudgetExhausted exhausted -> new Run(Run.Ending.EXHAUSTED, EXHAUSTED_PROBE, exhausted.traces());
            case EvalResult.Success success ->
                    new Run(Run.Ending.RETURNED, value(program, success.resultTerm(), depth), success.traces());
        };
    }

    /** The value that {@code program} returns, which the VM reports as {@code result}. */
    private static String value(Term program, Term result, int depth) {
        return switch (result) {
            case Term.Const(var constant) -> constant(constant);
            case Term.Constr(var tag, var fields) -> {
                var text = new StringBuilder("constr ").append(Long.toUnsignedString(tag)).append(' ').append(fields.size());
                // A tag this wide is matched by no case that could be written down.
                if (depth > 0 && tag >= 0 && tag < 64) {
                    for (int i = 0; i < fields.size(); i++) text.append(' ').append(probe(field(program, tag, fields.size(), i), depth - 1));
                }
                yield text.toString();
            }
            default -> {
                if (depth == 0) yield "a function or thunk";
                var text = new StringBuilder("use");
                for (var use : uses(program)) text.append(' ').append(probe(use, depth - 1));
                yield text.toString();
            }
        };
    }

    private static String probe(Term use, int depth) {
        var run = of(use, depth);
        var text = new StringBuilder(run.ending().name()).append(' ').append(run.value());
        run.traces().forEach(trace -> text.append(' ').append(sized(trace)));
        return sized(text.toString());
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
            case PlutusData.ConstrData constr -> "constr " + constr.tag() + datas(constr.fields());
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

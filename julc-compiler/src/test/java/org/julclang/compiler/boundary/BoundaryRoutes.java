package org.julclang.compiler.boundary;

import org.julclang.compiler.CompilationContext;
import org.julclang.compiler.CompilerOptions;
import org.julclang.compiler.CompilerTarget;
import org.julclang.compiler.CompilerTestVm;
import org.julclang.compiler.JulcCompiler;
import org.julclang.compiler.OptimizationLevel;
import org.julclang.compiler.backend.BackendContract;
import org.julclang.compiler.backend.CompilerBackend;
import org.julclang.compiler.backend.PirBackend;
import org.julclang.compiler.backend.ValidatorProgram;
import org.julclang.compiler.boundary.BoundaryReference.Decision;
import org.julclang.compiler.boundary.BoundaryReference.Verdict;
import org.julclang.compiler.boundary.BoundarySchemas.Schema;
import org.julclang.compiler.pir.PirTerm;
import org.julclang.compiler.pir.PirType;
import org.julclang.core.Constant;
import org.julclang.core.PlutusData;
import org.julclang.core.Program;
import org.julclang.ledger.TxId;
import org.julclang.ledger.TxOutRef;
import org.julclang.stdlib.StdlibRegistry;
import org.julclang.testkit.ScriptContextTestBuilder;
import org.julclang.vm.EvalResult;
import org.julclang.vm.JulcVm;

import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;

/**
 * The two routes to a validator with strict datum and redeemer roots, the checkers they are compiled with, and the
 * comparison of ADR-079's boundary oracle (V3).
 */
final class BoundaryRoutes {
    /** ADR-079 D3's rule. Nothing reports it until D3 exists. */
    static final String BOUNDARY_FUNCTIONS_RULE = "pv11.o18.boundary-functions";
    /** The other rules of the compact level, switched off so that only D3's rule differs from {@code PV11_SAFE}. */
    static final List<String> OTHER_COMPACT_RULES = List.of(
            "pv11.o20.single-use-inline", "pv11.o21.case-simplify", "pv11.o22.leading-unit-sharing");

    private static final JulcVm VM = CompilerTestVm.pv11();
    private static final StdlibRegistry STDLIB = StdlibRegistry.defaultRegistry();
    private static final TxOutRef REF = new TxOutRef(new TxId(new byte[32]), BigInteger.ZERO);

    private BoundaryRoutes() {
    }

    /** (a): today's checker. */
    static CompilerOptions safe() {
        return new CompilerOptions().setOptimizationLevel(OptimizationLevel.PV11_SAFE);
    }

    /** (b): the compact level with every rule but D3's switched off. */
    static CompilerOptions boundaryFunctionsOnly() {
        var options = new CompilerOptions().setOptimizationLevel(OptimizationLevel.PV11_COMPACT);
        OTHER_COMPACT_RULES.forEach(options::disableOptimizationRule);
        return options;
    }

    /** A compiled validator, the PIR it was lowered from, and the rules its compilation reports. */
    record Compiled(Program program, PirTerm pir, List<String> rules) {
        boolean boundaryFunctionsApplied() {
            return rules.contains(BOUNDARY_FUNCTIONS_RULE);
        }
    }

    static Compiled javaRoute(String source, CompilerOptions options) {
        var result = new JulcCompiler(STDLIB, options).compileWithDetails(source);
        return new Compiled(result.program(), result.pirTerm(), result.optimizationReport().appliedRules());
    }

    /** {@code \datum redeemer context -> True} for the schema's roots, as a generic-backend validator. */
    static Compiled genericRoute(Schema schema, CompilerOptions options) {
        PirType handlerType = new PirType.FunType(schema.datum(), new PirType.FunType(schema.redeemer(),
                new PirType.FunType(BoundarySchemas.DATA, BoundarySchemas.BOOL)));
        PirTerm handler = new PirTerm.Lam("datum", schema.datum(), new PirTerm.Lam("redeemer", schema.redeemer(),
                new PirTerm.Lam("ctx", BoundarySchemas.DATA, new PirTerm.Const(Constant.bool(true)))));
        var program = new ValidatorProgram(BackendContract.REVISION, Set.of(), "boundary.oracle",
                CompilerTarget.PLUTUS_V3_PV11, BackendContract.STRICT_BOUNDARY_V1, schema.named(), List.of(),
                new LinkedHashMap<>(), List.of(),
                List.of(ValidatorProgram.Handler.spending("boundary.spend", handler, handlerType)));
        var result = new CompilerBackend().compile(program, options);
        // The backend's result has no rule report of its own; the context that made it is not returned.
        return new Compiled(result.program(), result.backend().pir(), List.of());
    }

    /** The program a (rewritten) validator PIR lowers to at {@code PV11_SAFE}: the route of the self-test's mutants. */
    static Program lower(PirTerm pir) {
        return PirBackend.lower(pir, CompilationContext.resolve(safe()), null, true).program();
    }

    // ---- evaluation ----

    enum Kind { ACCEPT, FAIL, EXHAUSTED }

    /** What one evaluation showed: the outcome, the traces, and the Java VM's failure text (or the result). */
    record Outcome(Kind kind, List<String> traces, String text) { }

    static PlutusData context(PlutusData datum, PlutusData redeemer) {
        return ScriptContextTestBuilder.spending(REF, datum).redeemer(redeemer).buildPlutusData();
    }

    static Outcome run(Program program, PlutusData datum, PlutusData redeemer) {
        return switch (VM.evaluateWithArgs(program, List.of(context(datum, redeemer)))) {
            case EvalResult.Success success -> new Outcome(Kind.ACCEPT, success.traces(), success.resultTerm().toString());
            case EvalResult.Failure failure -> new Outcome(Kind.FAIL, failure.traces(), failure.error());
            case EvalResult.BudgetExhausted exhausted -> new Outcome(Kind.EXHAUSTED, exhausted.traces(), "");
        };
    }

    // ---- the comparison ----

    /** What the reference decoder says of a datum and redeemer pair. */
    static Decision reference(Schema schema, PlutusData datum, PlutusData redeemer) {
        Decision d = BoundaryReference.decide(schema.datum(), schema.named(), datum);
        Decision r = BoundaryReference.decide(schema.redeemer(), schema.named(), redeemer);
        Verdict verdict = d.verdict() == Verdict.REJECT || r.verdict() == Verdict.REJECT ? Verdict.REJECT
                : d.verdict() == Verdict.UNSPECIFIED || r.verdict() == Verdict.UNSPECIFIED ? Verdict.UNSPECIFIED
                : Verdict.ACCEPT;
        return new Decision(verdict, d.undeclaredDenseTag() || r.undeclaredDenseTag());
    }

    /** A judgement: null when the three checkers agree as ADR-079 requires, or what is wrong. */
    record Judgement(String problem, boolean usedCaseException) {
        boolean ok() {
            return problem == null;
        }
    }

    /**
     * The oracle. {@code old} is (a), {@code changed} is (b), {@code reference} is (c).
     * <ul>
     *   <li>(a) and (b): the same outcome, the same traces, the same failure text (I1, I2, I4). The one exception is I4's:
     *       both fail with the same traces, the value has an undeclared tag of a dense sum, Bool or Optional, (a) fails by
     *       {@code error} and (b) by a {@code Case} out of range.</li>
     *   <li>Neither may exhaust the (default, effectively unbounded) budget.</li>
     *   <li>(c): the handler returns true, so a run succeeds exactly if both roots are accepted. Where (c) is
     *       {@code UNSPECIFIED} only (a) = (b) is required.</li>
     * </ul>
     */
    static Judgement judge(Outcome old, Outcome changed, Decision reference) {
        boolean caseException = false;
        if (old.kind() == Kind.EXHAUSTED || changed.kind() == Kind.EXHAUSTED)
            return new Judgement("budget exhausted: old " + old.kind() + ", new " + changed.kind(), false);
        if (!old.equals(changed)) {
            caseException = old.kind() == Kind.FAIL && changed.kind() == Kind.FAIL && old.traces().equals(changed.traces())
                    && reference.undeclaredDenseTag() && reference.verdict() == Verdict.REJECT
                    && isPlainError(old.text()) && isCaseOutOfRange(changed.text());
            if (!caseException) return new Judgement("old and new checker differ: old " + brief(old) + ", new " + brief(changed), false);
        }
        for (var outcome : List.of(old, changed)) {
            if (reference.verdict() == Verdict.ACCEPT && outcome.kind() != Kind.ACCEPT)
                return new Judgement("the reference decoder accepts, the checker rejects: " + brief(outcome), caseException);
            if (reference.verdict() == Verdict.REJECT && outcome.kind() == Kind.ACCEPT)
                return new Judgement("the reference decoder rejects, the checker accepts", caseException);
        }
        return new Judgement(null, caseException);
    }

    /** The Java VM's text for an {@code error} term, pinned by the oracle's own test. */
    static boolean isPlainError(String text) {
        return text.equals(BoundaryOracleTest.ERROR_TEXT);
    }

    static boolean isCaseOutOfRange(String text) {
        return text.startsWith("Case: tag ") && text.contains(" out of range for ");
    }

    static String brief(Outcome outcome) {
        String text = outcome.text().length() > 160 ? outcome.text().substring(0, 160) + "..." : outcome.text();
        return outcome.kind() + " " + outcome.traces() + " \"" + text + "\"";
    }
}

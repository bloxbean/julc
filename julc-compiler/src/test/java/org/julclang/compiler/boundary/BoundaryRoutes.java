package org.julclang.compiler.boundary;

import org.julclang.compiler.CompactReport;
import org.julclang.compiler.CompilationContext;
import org.julclang.compiler.CompilerOptions;
import org.julclang.compiler.CompilerTarget;
import org.julclang.compiler.CompilerTestVm;
import org.julclang.compiler.JulcCompiler;
import org.julclang.compiler.OptimizationLevel;
import org.julclang.compiler.backend.BackendContract;
import org.julclang.compiler.backend.CompilerBackend;
import org.julclang.compiler.backend.Definition;
import org.julclang.compiler.backend.PirBackend;
import org.julclang.compiler.backend.ValidatorProgram;
import org.julclang.compiler.boundary.BoundaryReference.Decision;
import org.julclang.compiler.boundary.BoundaryReference.Verdict;
import org.julclang.compiler.boundary.BoundarySchemas.Schema;
import org.julclang.compiler.pir.PirTerm;
import org.julclang.compiler.pir.PirType;
import org.julclang.compiler.uplc.compact.CompactPhase;
import org.julclang.core.Constant;
import org.julclang.core.PlutusData;
import org.julclang.core.Program;
import org.julclang.ledger.TxId;
import org.julclang.ledger.TxOutRef;
import org.julclang.stdlib.StdlibRegistry;
import org.julclang.testkit.ScriptContextTestBuilder;
import org.julclang.vm.EvalResult;
import org.julclang.vm.ExBudget;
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
    private static final JulcVm VM = CompilerTestVm.pv11();
    private static final StdlibRegistry STDLIB = StdlibRegistry.defaultRegistry();
    private static final TxOutRef REF = new TxOutRef(new TxId(new byte[32]), BigInteger.ZERO);

    private BoundaryRoutes() {
    }

    /** (a): today's checker. */
    static CompilerOptions safe() {
        return new CompilerOptions().setOptimizationLevel(OptimizationLevel.PV11_SAFE);
    }

    /**
     * (b): the compact level with every rule of {@link CompactPhase#LEVEL_RULES} but D3's switched off, so that a program
     * differs from (a)'s exactly where D3's candidate was emitted (review P1-5: with D9 left on, most programs differed
     * without D3).
     */
    static CompilerOptions boundaryFunctionsOnly() {
        if (!CompactPhase.LEVEL_RULES.contains(CompactPhase.BOUNDARY_FUNCTIONS_RULE))
            throw new IllegalStateException("D3's rule is not a rule of the compact level: " + CompactPhase.LEVEL_RULES);
        var options = new CompilerOptions().setOptimizationLevel(OptimizationLevel.PV11_COMPACT);
        for (String rule : CompactPhase.LEVEL_RULES)
            if (!rule.equals(CompactPhase.BOUNDARY_FUNCTIONS_RULE)) options.disableOptimizationRule(rule);
        return options;
    }

    /** The compact level whole, as a user compiles at it: for budgets (I5). */
    static CompilerOptions compact() {
        return new CompilerOptions().setOptimizationLevel(OptimizationLevel.PV11_COMPACT);
    }

    /** A compiled validator, the PIR it was lowered from, and the compact level's report of it (null below that level). */
    record Compiled(Program program, PirTerm pir, CompactReport report) {
        /** Whether D3's candidate is the program: the report's first step is D3's, and it has the size without D3 (I6). */
        boolean boundaryFunctionsEmitted() {
            boolean first = report != null && !report.steps().isEmpty()
                    && report.steps().getFirst().rule().equals(CompactPhase.BOUNDARY_FUNCTIONS_RULE);
            if (first != (report != null && report.withoutD3() != null) || first && report.emitted() != CompactReport.Emitted.COMPACT)
                throw new IllegalStateException("the compact report does not say whether D3's candidate was emitted: " + report);
            return first;
        }
    }

    static Compiled javaRoute(String source, CompilerOptions options) {
        var result = new JulcCompiler(STDLIB, options).compileWithDetails(source);
        return new Compiled(result.program(), result.pirTerm(), result.compactReport());
    }

    /** {@code \datum redeemer context -> True} for the schema's roots, as a generic-backend validator. */
    static Compiled genericRoute(Schema schema, CompilerOptions options) {
        return genericRoute(schema, options, new LinkedHashMap<>(), new PirTerm.Const(Constant.bool(true)));
    }

    /**
     * {@link #genericRoute(Schema, CompilerOptions)} with producer definitions, which are evaluated in order before the
     * roots are checked, and the handler's body, which may read them and {@code datum}, {@code redeemer} and {@code ctx}.
     */
    static Compiled genericRoute(Schema schema, CompilerOptions options, java.util.SequencedMap<String, Definition> definitions,
                                 PirTerm body) {
        PirType handlerType = new PirType.FunType(schema.datum(), new PirType.FunType(schema.redeemer(),
                new PirType.FunType(BoundarySchemas.DATA, BoundarySchemas.BOOL)));
        PirTerm handler = new PirTerm.Lam("datum", schema.datum(), new PirTerm.Lam("redeemer", schema.redeemer(),
                new PirTerm.Lam("ctx", BoundarySchemas.DATA, body)));
        var program = new ValidatorProgram(BackendContract.REVISION, Set.of(), "boundary.oracle",
                CompilerTarget.PLUTUS_V3_PV11, BackendContract.STRICT_BOUNDARY_V1, schema.named(), List.of(),
                definitions, List.of(),
                List.of(ValidatorProgram.Handler.spending("boundary.spend", handler, handlerType)));
        var result = new CompilerBackend().compile(program, options);
        // The backend's result carries the same report as the Java route's: PirBackend.Result.compactReport().
        return new Compiled(result.program(), result.backend().pir(), result.backend().compactReport());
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
        return runOn(program, context(datum, redeemer));
    }

    /** The Java VM's budget of an accepting run; anything else is an error of the caller. */
    static ExBudget budget(Program program, PlutusData datum, PlutusData redeemer) {
        if (VM.evaluateWithArgs(program, List.of(context(datum, redeemer))) instanceof EvalResult.Success success)
            return success.consumed();
        throw new IllegalStateException("not an accepting run: " + brief(run(program, datum, redeemer)));
    }

    static Outcome runOn(Program program, PlutusData argument) {
        return switch (VM.evaluateWithArgs(program, List.of(argument))) {
            case EvalResult.Success success -> new Outcome(Kind.ACCEPT, success.traces(), success.resultTerm().toString());
            case EvalResult.Failure failure -> new Outcome(Kind.FAIL, failure.traces(), failure.error());
            case EvalResult.BudgetExhausted exhausted -> new Outcome(Kind.EXHAUSTED, exhausted.traces(), "");
        };
    }

    // ---- the comparison ----

    /** The two routes: they check the two roots in different orders (ADR-079 I8, pinned by the oracle's order test). */
    enum Route {
        JAVA, GENERIC;

        /**
         * Whether the datum is checked before the redeemer. The generic backend checks the datum first. A Java validator
         * checks a root that is not a record where it is prepared, the datum first, and a record root's components after
         * that, the redeemer's first.
         */
        boolean datumFirst(Schema schema) {
            if (this == GENERIC) return true;
            boolean datumRecord = schema.resolve(schema.datum()) instanceof PirType.RecordType;
            boolean redeemerRecord = schema.resolve(schema.redeemer()) instanceof PirType.RecordType;
            return datumRecord == redeemerRecord ? !datumRecord : redeemerRecord;
        }
    }

    /** What the reference decoder says of a datum and redeemer pair, read in the route's order. */
    static Decision reference(Route route, Schema schema, PlutusData datum, PlutusData redeemer) {
        return route.datumFirst(schema)
                ? BoundaryReference.decide(schema.named(), List.of(schema.datum(), schema.redeemer()), List.of(datum, redeemer))
                : BoundaryReference.decide(schema.named(), List.of(schema.redeemer(), schema.datum()), List.of(redeemer, datum));
    }

    /** A judgement: null when the three checkers agree as ADR-079 requires, or what is wrong. */
    record Judgement(String problem, boolean usedCaseException, boolean caseAllowed) {
        Judgement(String problem, boolean usedCaseException) {
            this(problem, usedCaseException, usedCaseException);
        }


        boolean ok() {
            return problem == null;
        }
    }

    /**
     * The oracle. {@code old} is (a), {@code changed} is (b), {@code reference} is (c).
     * <ul>
     *   <li>Both programs must agree on outcome, traces and failure text, even for unknown tags.</li>
     *   <li>Neither may exhaust the (default, effectively unbounded) budget.</li>
     *   <li>(c): the handler returns true, so a run succeeds exactly if both roots are accepted. Where (c) is
     *       {@code UNSPECIFIED} only (a) = (b) is required.</li>
     * </ul>
     */
    static Judgement judge(Outcome old, Outcome changed, Decision reference) {
        // Both candidates use equality on tags. Neither can claim a failure-text exception.
        if (old.kind() == Kind.EXHAUSTED || changed.kind() == Kind.EXHAUSTED)
            return new Judgement("budget exhausted: old " + old.kind() + ", new " + changed.kind(), false);
        if (!old.equals(changed))
            return new Judgement("old and new checker differ: old " + brief(old) + ", new " + brief(changed), false);
        for (var outcome : List.of(old, changed)) {
            if (reference.verdict() == Verdict.ACCEPT && outcome.kind() != Kind.ACCEPT)
                return new Judgement("the reference decoder accepts, the checker rejects: " + brief(outcome), false);
            if (reference.verdict() == Verdict.REJECT && outcome.kind() == Kind.ACCEPT)
                return new Judgement("the reference decoder rejects, the checker accepts", false);
        }
        return new Judgement(null, false);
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

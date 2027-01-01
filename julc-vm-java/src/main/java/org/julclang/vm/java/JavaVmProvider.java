package org.julclang.vm.java;

import org.julclang.core.Constant;
import org.julclang.core.PlutusData;
import org.julclang.core.Program;
import org.julclang.core.Term;
import org.julclang.core.source.SourceMap;
import org.julclang.vm.*;
import org.julclang.vm.java.cost.*;

import java.util.List;

/**
 * Pure Java {@link JulcVmProvider} implementation — a direct CEK machine interpreter.
 * <p>
 * Evaluates UPLC terms directly without any external dependency (no Scalus, no FLAT bridge).
 * Uses an iterative CEK machine with an explicit stack for deep recursion safety.
 * <p>
 * Priority 100 — preferred over the Scalus backend (priority 50) when both are on the classpath.
 */
public class JavaVmProvider implements JulcVmProvider {

    private static final System.Logger LOGGER =
            System.getLogger(JavaVmProvider.class.getName());

    private volatile ConfiguredCostModel customV1CostModel;
    private volatile ConfiguredCostModel customV2CostModel;
    private volatile ConfiguredCostModel customV3CostModel;
    private volatile ConfiguredCostModel customV4CostModel;

    @Override
    public void setCostModelParams(long[] costModelValues, PlutusLanguage language,
                                   int protocolMajorVersion, int protocolMinorVersion) {
        var target = new LedgerEvaluationTarget(
                language, new ProtocolVersion(protocolMajorVersion, protocolMinorVersion));
        var profile = ProtocolFeatureRegistry.resolve(target);
        var parsed = CostModelParser.parse(costModelValues, language, protocolMajorVersion, protocolMinorVersion);
        for (var warning : parsed.warnings()) {
            // PV12 can carry forward the PV11 vector for V1–V3. Keep the parser warning and padding.
            if (warning instanceof CostModelParser.TooFewParametersWarning shortModel
                    && protocolMajorVersion == 12 && language != PlutusLanguage.PLUTUS_V4
                    && shortModel.actual() == CostModelParser.expectedParameterCount(language, 11)) {
                LOGGER.log(System.Logger.Level.DEBUG,
                        "{0} PV12 received a PV11-length cost model ({1} of {2}). "
                                + "Missing trailing parameters were set to Long.MAX_VALUE",
                        language, shortModel.actual(), shortModel.expected());
            } else {
                LOGGER.log(System.Logger.Level.WARNING, warning.message());
            }
        }
        var configured = new ConfiguredCostModel(parsed, target, profile);
        switch (language) {
            case PLUTUS_V1 -> this.customV1CostModel = configured;
            case PLUTUS_V2 -> this.customV2CostModel = configured;
            case PLUTUS_V3 -> this.customV3CostModel = configured;
            case PLUTUS_V4 -> this.customV4CostModel = configured;
        }
    }

    @Override
    public EvalResult evaluate(Program program, PlutusLanguage language, ExBudget budget,
                               EvalOptions options) {
        return evaluateInternal(program, compatibilityTargetFor(language), budget, options);
    }

    @Override
    public EvalResult evaluateWithArgs(Program program, PlutusLanguage language,
                                       List<PlutusData> args, ExBudget budget,
                                       EvalOptions options) {
        return evaluateInternal(applyArgs(program, args), compatibilityTargetFor(language),
                budget, options);
    }

    @Override
    public EvalResult evaluate(Program program, LedgerEvaluationTarget target, ExBudget budget,
                               EvalOptions options) {
        return evaluateInternal(program, target, budget, options);
    }

    @Override
    public EvalResult evaluateWithArgs(Program program, LedgerEvaluationTarget target,
                                       List<PlutusData> args, ExBudget budget,
                                       EvalOptions options) {
        return evaluateInternal(applyArgs(program, args), target, budget, options);
    }

    /**
     * Start a stepwise evaluation of a program applied to arguments, for debuggers and tools that inspect the CEK
     * machine between transitions. It uses the same protocol profile, validation, cost model and result mapping as
     * {@link #evaluateWithArgs(Program, LedgerEvaluationTarget, List, ExBudget, EvalOptions)}, so stepping to the end
     * produces the same {@link EvalResult}.
     */
    public SteppingEvaluation startStepping(Program program, LedgerEvaluationTarget target,
                                            List<PlutusData> args, ExBudget budget, EvalOptions options) {
        return prepare(applyArgs(program, args), target).startStepping(budget, options);
    }

    /**
     * Check a program and resolve its cost models for a target once, so that it can be evaluated many times without
     * repeating that work, for example to time CEK evaluation alone. Evaluating the result gives the same
     * {@link EvalResult} as {@link #evaluate(Program, LedgerEvaluationTarget, ExBudget, EvalOptions)}. The cost model
     * configured for the target's language now is the one the prepared program keeps; see {@link PreparedProgram}.
     */
    public PreparedProgram prepare(Program program, LedgerEvaluationTarget target) {
        ProtocolFeatureProfile profile;
        ConfiguredCostModel configured;
        try {
            profile = ProtocolFeatureRegistry.resolve(target);
            ProgramValidator.validate(program, profile);
            configured = getCustomCostModel(target.ledgerLanguage());
            if (configured != null
                    && !configured.target().hasSamePlutusSemantics(target)) {
                throw new UnsupportedLedgerTargetException(
                        "Configured cost model targets " + configured.target()
                                + " but evaluation requested " + target);
            }
        } catch (RuntimeException e) {
            return PreparedProgram.failed(new EvalResult.Failure(messageOf(e), ExBudget.ZERO, List.of()));
        }

        MachineCosts mc;
        BuiltinCostModel bcm;
        if (configured != null) {
            mc = configured.costModel().machineCosts();
            bcm = configured.costModel().builtinCostModel();
        } else {
            mc = DefaultCostModel.defaultMachineCosts(profile);
            bcm = DefaultCostModel.defaultBuiltinCostModel(profile);
        }
        return PreparedProgram.ready(program, profile, mc, bcm);
    }

    private EvalResult evaluateInternal(Program program, LedgerEvaluationTarget target,
                                        ExBudget budget,
                                        EvalOptions options) {
        return prepare(program, target).evaluate(budget, options);
    }

    static EvalResult successOf(CekValue result, CostTracker costTracker, CekMachine machine) {
        Term resultTerm = ValueConverter.toTerm(result);
        return new EvalResult.Success(resultTerm, costTracker.consumed(), machine.getTraces(),
                machine.getExecutionTrace(), machine.getBuiltinTrace());
    }

    static EvalResult failureOf(Exception e, CostTracker costTracker, CekMachine machine) {
        if (e instanceof BudgetExhaustedException budget) {
            return new EvalResult.BudgetExhausted(costTracker.consumed(), machine.getTraces(),
                    budget.failedTerm(), machine.getExecutionTrace(), machine.getBuiltinTrace());
        }
        if (e instanceof CekEvaluationException evaluation) {
            String errorMsg = evaluation.getMessage() != null
                    ? evaluation.getMessage() : evaluation.getClass().getSimpleName();
            return new EvalResult.Failure(errorMsg, costTracker.consumed(), machine.getTraces(),
                    evaluation.failedTerm(), machine.getExecutionTrace(), machine.getBuiltinTrace());
        }
        return new EvalResult.Failure(messageOf(e), costTracker.consumed(), machine.getTraces(),
                null, machine.getExecutionTrace(), machine.getBuiltinTrace());
    }

    /**
     * Return the target used by the legacy language-only API. A configured
     * model supplies its retained target; otherwise the documented default is PV10.
     */
    public LedgerEvaluationTarget compatibilityTargetFor(PlutusLanguage language) {
        var configured = getCustomCostModel(language);
        return configured != null ? configured.target() : LedgerEvaluationTarget.pv10(language);
    }

    private ConfiguredCostModel getCustomCostModel(PlutusLanguage language) {
        return switch (language) {
            case PLUTUS_V1 -> customV1CostModel;
            case PLUTUS_V2 -> customV2CostModel;
            case PLUTUS_V3 -> customV3CostModel;
            case PLUTUS_V4 -> customV4CostModel;
        };
    }

    private static Program applyArgs(Program program, List<PlutusData> args) {
        Term term = program.term();
        for (var arg : args) {
            term = new Term.Apply(term, new Term.Const(Constant.data(arg)));
        }
        return new Program(program.major(), program.minor(), program.patch(), term);
    }

    private static String messageOf(Exception e) {
        return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
    }

    @Override
    public String name() {
        return "Java";
    }

    @Override
    public int priority() {
        return 100;
    }
}

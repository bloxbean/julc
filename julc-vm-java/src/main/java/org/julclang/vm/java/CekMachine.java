package org.julclang.vm.java;

import org.julclang.core.Constant;
import org.julclang.core.DefaultFun;
import org.julclang.core.DefaultUni;
import org.julclang.core.PlutusData;
import org.julclang.core.Term;
import org.julclang.core.source.SourceMap;
import org.julclang.vm.LedgerEvaluationTarget;
import org.julclang.vm.PlutusLanguage;
import org.julclang.vm.ProtocolFeatureProfile;
import org.julclang.vm.ProtocolFeatureRegistry;
import org.julclang.vm.UplcVersion;
import org.julclang.vm.java.builtins.BuiltinHelper;
import org.julclang.vm.java.builtins.BuiltinRuntime;
import org.julclang.vm.java.builtins.BuiltinSemantics;
import org.julclang.vm.java.builtins.BuiltinTable;
import org.julclang.vm.java.cost.CostTracker;
import org.julclang.vm.java.cost.MachineCosts.StepKind;
import org.julclang.vm.java.trace.BuiltinTraceCollector;
import org.julclang.vm.java.trace.ExecutionTraceCollector;
import org.julclang.vm.trace.BuiltinExecution;
import org.julclang.vm.trace.ExecutionTraceEntry;

import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * Iterative CEK machine for UPLC evaluation.
 * <p>
 * Uses an explicit stack ({@link ArrayDeque}) instead of recursion to avoid
 * stack overflow on deeply nested programs.
 * <p>
 * The machine alternates between two phases:
 * <ul>
 *   <li><b>COMPUTE</b> — evaluates a term in an environment, pushing frames onto the stack</li>
 *   <li><b>RETURN</b> — pops a frame from the stack and processes a value</li>
 * </ul>
 */
public final class CekMachine {

    private final ArrayDeque<CekFrame> stack = new ArrayDeque<>();
    private final List<String> traces = new ArrayList<>();
    private final CostTracker costTracker;
    private final ProtocolFeatureProfile profile;
    private final boolean caseOnData;
    private final BuiltinTable.VersionedBuiltinTable builtinTable;
    private final SourceMap sourceMap;
    private final ExecutionTraceCollector executionTraceCollector;
    private final BuiltinTraceCollector builtinTraceCollector;

    // Machine state
    private Term currentTerm;
    private CekEnvironment currentEnv;
    private CekValue currentValue;
    private boolean inComputePhase;

    /** Create a CekMachine without cost tracking (for backward compatibility). Defaults to V3. */
    public CekMachine() {
        this(null, PlutusLanguage.PLUTUS_V3);
    }

    /** Create a CekMachine with optional cost tracking. Defaults to V3. */
    public CekMachine(CostTracker costTracker) {
        this(costTracker, PlutusLanguage.PLUTUS_V3);
    }

    /** Create a CekMachine with optional cost tracking and language version. */
    public CekMachine(CostTracker costTracker, PlutusLanguage language) {
        this(costTracker, language, null, false);
    }

    /**
     * Create a CekMachine with optional cost tracking, language version, source map and tracing.
     * Builtin trace is enabled by default.
     */
    public CekMachine(CostTracker costTracker, PlutusLanguage language,
                      SourceMap sourceMap, boolean tracingEnabled) {
        this(costTracker, language, sourceMap, tracingEnabled, true);
    }

    /**
     * Create a CekMachine with fine-grained trace control.
     *
     * @param costTracker         optional cost tracking
     * @param language            Plutus language version
     * @param sourceMap           optional source map for source-level diagnostics
     * @param executionTraceEnabled  true to record per-step execution trace (requires sourceMap)
     * @param builtinTraceEnabled    true to record last N builtin executions with argument values
     */
    public CekMachine(CostTracker costTracker, PlutusLanguage language,
                      SourceMap sourceMap, boolean executionTraceEnabled, boolean builtinTraceEnabled) {
        this(costTracker, ProtocolFeatureRegistry.resolve(LedgerEvaluationTarget.pv10(language)),
                sourceMap, executionTraceEnabled, builtinTraceEnabled);
    }

    /** Create a machine for one immutable protocol feature profile. */
    public CekMachine(CostTracker costTracker, ProtocolFeatureProfile profile,
                      SourceMap sourceMap, boolean executionTraceEnabled, boolean builtinTraceEnabled) {
        this(costTracker, profile, UplcVersion.V1_1_0, sourceMap, executionTraceEnabled, builtinTraceEnabled);
    }

    CekMachine(CostTracker costTracker, ProtocolFeatureProfile profile, UplcVersion version,
               SourceMap sourceMap, boolean executionTraceEnabled, boolean builtinTraceEnabled) {
        this.caseOnData = profile.isUplcVersionAvailable(UplcVersion.V1_2_0) && version.equals(UplcVersion.V1_2_0);
        this.costTracker = costTracker;
        this.profile = profile;
        this.builtinTable = BuiltinTable.forProfile(profile);
        this.sourceMap = sourceMap;
        this.executionTraceCollector = (executionTraceEnabled && sourceMap != null && !sourceMap.isEmpty())
                ? new ExecutionTraceCollector(costTracker) : null;
        this.builtinTraceCollector = builtinTraceEnabled ? new BuiltinTraceCollector(20) : null;
    }

    public ProtocolFeatureProfile profile() {
        return profile;
    }

    /**
     * Evaluate a UPLC term.
     *
     * @param term the term to evaluate
     * @return the evaluated value
     * @throws CekEvaluationException on evaluation error
     */
    public CekValue evaluate(Term term) {
        start(term);
        try {
            while (true) {
                if (inComputePhase) {
                    compute();
                } else {
                    if (stack.isEmpty()) {
                        return currentValue;
                    }
                    returnValue();
                }
            }
        } catch (org.julclang.vm.java.cost.BudgetExhaustedException e) {
            // Re-throw with currentTerm attached for source map resolution
            if (e.failedTerm() == null && currentTerm != null) {
                throw new org.julclang.vm.java.cost.BudgetExhaustedException(
                        e.getMessage(), currentTerm);
            }
            throw e;
        }
    }

    // === Stepwise evaluation ===

    /**
     * Reset the machine to evaluate {@code term} one transition at a time with {@link #step()}. The initial state and
     * the startup charge are the same as for {@link #evaluate(Term)}.
     *
     * @throws org.julclang.vm.java.cost.BudgetExhaustedException if the budget does not cover the startup cost
     */
    public void start(Term term) {
        this.currentTerm = term;
        this.currentEnv = CekEnvironment.EMPTY;
        this.currentValue = null;
        this.inComputePhase = true;
        this.stack.clear();
        this.traces.clear();

        if (costTracker != null) {
            costTracker.chargeMachineStep(StepKind.STARTUP);
        }
    }

    /**
     * Perform one machine transition: compute the current term, or return the current value to the top frame.
     * Repeating {@code step()} until it returns {@code false} is equivalent to {@link #evaluate(Term)}.
     *
     * @return {@code true} while more transitions remain, {@code false} once {@link #result()} is available
     * @throws CekEvaluationException on evaluation error, with the same failed term as {@link #evaluate(Term)}
     */
    public boolean step() {
        if (isDone()) {
            return false;
        }
        try {
            if (inComputePhase) {
                compute();
            } else {
                returnValue();
            }
        } catch (org.julclang.vm.java.cost.BudgetExhaustedException e) {
            if (e.failedTerm() == null && currentTerm != null) {
                throw new org.julclang.vm.java.cost.BudgetExhaustedException(
                        e.getMessage(), currentTerm);
            }
            throw e;
        }
        return !isDone();
    }

    /** Whether the machine holds its final value (the stack is empty in the return phase). */
    public boolean isDone() {
        return !inComputePhase && stack.isEmpty();
    }

    /** The final value of a stepwise evaluation. */
    public CekValue result() {
        if (!isDone() || currentValue == null) {
            throw new IllegalStateException("Evaluation has not finished");
        }
        return currentValue;
    }

    /** Whether the next transition computes {@link #currentTerm()} (otherwise it returns {@link #currentValue()}). */
    public boolean isComputing() {
        return inComputePhase;
    }

    /** The term being computed; meaningful in the compute phase. */
    public Term currentTerm() {
        return currentTerm;
    }

    /** The environment of {@link #currentTerm()}; meaningful in the compute phase. */
    public CekEnvironment currentEnvironment() {
        return currentEnv;
    }

    /** The value being returned; meaningful in the return phase. */
    public CekValue currentValue() {
        return currentValue;
    }

    /** Number of continuation frames. */
    public int stackDepth() {
        return stack.size();
    }

    /** Up to {@code max} continuation frames, innermost first. */
    public List<CekFrame> frames(int max) {
        if (max < 0) {
            throw new IllegalArgumentException("max must be non-negative: " + max);
        }
        var frames = new ArrayList<CekFrame>(Math.min(max, stack.size()));
        var iterator = stack.iterator();
        while (iterator.hasNext() && frames.size() < max) {
            frames.add(iterator.next());
        }
        return List.copyOf(frames);
    }

    /** Number of trace messages emitted so far (without copying them). */
    public int traceCount() {
        return traces.size();
    }

    /** Get trace messages collected during evaluation. */
    public List<String> getTraces() {
        return List.copyOf(traces);
    }

    /** Returns the collected execution trace entries (empty if tracing is disabled). */
    public List<ExecutionTraceEntry> getExecutionTrace() {
        if (executionTraceCollector == null) return List.of();
        return executionTraceCollector.getEntries();
    }

    /** Returns the last N builtin executions (empty if builtin tracing is disabled). */
    public List<BuiltinExecution> getBuiltinTrace() {
        if (builtinTraceCollector == null) return List.of();
        return builtinTraceCollector.getEntries();
    }

    // === COMPUTE phase ===

    private void compute() {
        switch (currentTerm) {
            case Term.Var v -> {
                chargeStep(StepKind.VAR);
                currentValue = currentEnv.lookup(v.name().index());
                inComputePhase = false;
            }
            case Term.Const c -> {
                chargeStep(StepKind.CONST);
                currentValue = new CekValue.VCon(c.value());
                inComputePhase = false;
            }
            case Term.Lam lam -> {
                chargeStep(StepKind.LAM);
                currentValue = new CekValue.VLam(lam.paramName(), lam.body(), currentEnv);
                inComputePhase = false;
            }
            case Term.Delay delay -> {
                chargeStep(StepKind.DELAY);
                currentValue = new CekValue.VDelay(delay.term(), currentEnv);
                inComputePhase = false;
            }
            case Term.Builtin b -> {
                chargeStep(StepKind.BUILTIN);
                var sig = builtinTable.getSignature(b.fun());
                currentValue = CekValue.VBuiltin.initial(b.fun(), sig.forceCount(), sig.arity());
                inComputePhase = false;
            }
            case Term.Error _ -> {
                recordTrace("Error");
                throw new CekEvaluationException("Error term encountered", currentTerm);
            }
            case Term.Force f -> {
                chargeStep(StepKind.FORCE);
                recordTrace("Force");
                stack.push(new CekFrame.ForceFrame());
                currentTerm = f.term();
            }
            case Term.Apply app -> {
                chargeStep(StepKind.APPLY);
                recordTrace("Apply");
                // Push frame: "after function evaluates, evaluate argument in current env"
                stack.push(new CekFrame.ComputeArgFrame(app.argument(), currentEnv));
                currentTerm = app.function();
                // currentEnv stays the same
            }
            case Term.Constr constr -> {
                if (!profile.availableUplcVersions().contains(UplcVersion.V1_1_0)) {
                    throw new CekEvaluationException(
                            "Constr term is not available for " + profile.target(), currentTerm);
                }
                chargeStep(StepKind.CONSTR);
                if (constr.fields().isEmpty()) {
                    currentValue = new CekValue.VConstr(constr.tag(), List.of());
                    inComputePhase = false;
                } else {
                    var remaining = constr.fields().subList(1, constr.fields().size());
                    stack.push(new CekFrame.ConstrFrame(constr.tag(), new ArrayList<>(),
                            remaining, currentEnv));
                    currentTerm = constr.fields().getFirst();
                }
            }
            case Term.Case cs -> {
                if (!profile.availableUplcVersions().contains(UplcVersion.V1_1_0)) {
                    throw new CekEvaluationException(
                            "Case term is not available for " + profile.target(), currentTerm);
                }
                chargeStep(StepKind.CASE);
                recordTrace("Case");
                stack.push(new CekFrame.CaseFrame(cs.branches(), currentEnv));
                currentTerm = cs.scrutinee();
            }
        }
    }

    // === RETURN phase ===

    private void returnValue() {
        var frame = stack.pop();
        switch (frame) {
            case CekFrame.ForceFrame _ -> handleForce(currentValue);

            case CekFrame.ComputeArgFrame caf -> {
                // Function has been evaluated to currentValue. Now evaluate the argument.
                var function = currentValue;
                stack.push(new CekFrame.ApplyArgFrame(function));
                currentTerm = caf.term();
                currentEnv = caf.env();
                inComputePhase = true;
            }

            case CekFrame.ApplyArgFrame af -> {
                // Argument has been evaluated. Apply function to argument.
                applyFunction(af.function(), currentValue);
            }

            case CekFrame.ValueArgFrame vaf -> {
                // Apply the current value (a function) to the pre-evaluated argument.
                applyFunction(currentValue, vaf.value());
            }

            case CekFrame.ConstrFrame cf -> {
                var evaluated = new ArrayList<>(cf.evaluatedFields());
                evaluated.add(currentValue);
                if (cf.remainingTerms().isEmpty()) {
                    currentValue = new CekValue.VConstr(cf.tag(), evaluated);
                    // stay in return phase
                } else {
                    stack.push(new CekFrame.ConstrFrame(cf.tag(), evaluated,
                            cf.remainingTerms().subList(1, cf.remainingTerms().size()),
                            cf.env()));
                    currentTerm = cf.remainingTerms().getFirst();
                    currentEnv = cf.env();
                    inComputePhase = true;
                }
            }

            case CekFrame.CaseFrame cf -> {
                // Decompose the scrutinee into (tag, fields) for case dispatch.
                // Supports both VConstr and built-in constant types.
                int tag;
                List<CekValue> fields;

                if (currentValue instanceof CekValue.VConstr vc) {
                    // Constr tags are Word64 values represented in a signed Java long.
                    // Check the full unsigned value before narrowing it for List indexing;
                    // otherwise tags such as 2^32 wrap to branch zero.
                    if (Long.compareUnsigned(vc.tag(), cf.branches().size()) >= 0) {
                        throw new CekEvaluationException(
                                "Case: tag " + Long.toUnsignedString(vc.tag())
                                        + " out of range for " + cf.branches().size()
                                        + " branches", currentTerm);
                    }
                    tag = (int) vc.tag();
                    fields = vc.fields();
                } else if (currentValue instanceof CekValue.VCon vcon) {
                    if (!profile.caseOnBuiltinConstants()) {
                        throw new CekEvaluationException(
                                "Case on builtin constants is not available for "
                                        + profile.target(), currentTerm);
                    }
                    var decomposed = decomposeConstantForCase(vcon.constant(), cf.branches().size(),
                            currentTerm);
                    tag = decomposed.tag;
                    fields = decomposed.fields;
                } else {
                    throw new CekEvaluationException(
                            "Case scrutinee must be a constructor or built-in value, got: " +
                            describeValue(currentValue), currentTerm);
                }

                if (tag < 0 || tag >= cf.branches().size()) {
                    throw new CekEvaluationException(
                            "Case: tag " + tag + " out of range for " +
                            cf.branches().size() + " branches", currentTerm);
                }
                Term branch = cf.branches().get(tag);

                if (fields.isEmpty()) {
                    currentTerm = branch;
                    currentEnv = cf.env();
                    inComputePhase = true;
                } else {
                    for (int i = fields.size() - 1; i >= 1; i--) {
                        stack.push(new CekFrame.ValueArgFrame(fields.get(i)));
                    }
                    stack.push(new CekFrame.ValueArgFrame(fields.getFirst()));
                    currentTerm = branch;
                    currentEnv = cf.env();
                    inComputePhase = true;
                }
            }
        }
    }

    private void handleForce(CekValue value) {
        switch (value) {
            case CekValue.VDelay vd -> {
                currentTerm = vd.body();
                currentEnv = vd.env();
                inComputePhase = true;
            }
            case CekValue.VBuiltin vb -> {
                var forced = vb.applyForce();
                if (forced.isReady()) {
                    currentValue = executeBuiltin(forced);
                } else {
                    currentValue = forced;
                }
                // stay in return phase
            }
            default -> throw new CekEvaluationException(
                    "Cannot force value: " + describeValue(value), currentTerm);
        }
    }

    private void applyFunction(CekValue function, CekValue argument) {
        switch (function) {
            case CekValue.VLam vlam -> {
                currentTerm = vlam.body();
                currentEnv = vlam.env().extend(argument);
                inComputePhase = true;
            }
            case CekValue.VBuiltin vb -> {
                var applied = vb.applyArg(argument);
                if (applied.isReady()) {
                    currentValue = executeBuiltin(applied);
                } else {
                    currentValue = applied;
                }
                // stay in return phase
            }
            default -> throw new CekEvaluationException(
                    "Cannot apply non-function value: " + describeValue(function), currentTerm);
        }
    }

    private CekValue executeBuiltin(CekValue.VBuiltin vb) {
        // Special handling for Trace: extract and record the message
        if (vb.fun() == DefaultFun.Trace) {
            var msg = BuiltinHelper.asString(vb.collectedArgs().getFirst(), "Trace");
            traces.add(msg);
        }

        // Charge builtin execution cost
        if (costTracker != null) {
            costTracker.chargeBuiltin(vb.fun(), vb.collectedArgs());
        }

        BuiltinRuntime runtime = builtinTable.getRuntime(vb.fun());
        try {
            CekValue result = BuiltinSemantics.execute(
                    profile, vb.fun(), runtime, vb.collectedArgs());
            if (builtinTraceCollector != null) {
                builtinTraceCollector.record(vb.fun(), vb.collectedArgs(), result);
            }
            return result;
        } catch (Exception e) {
            if (builtinTraceCollector != null) {
                builtinTraceCollector.recordError(vb.fun(), vb.collectedArgs(), e);
            }
            throw e;
        }
    }

    private void chargeStep(StepKind kind) {
        if (costTracker != null) {
            costTracker.chargeMachineStep(kind);
        }
    }

    private void recordTrace(String nodeType) {
        if (executionTraceCollector != null) {
            executionTraceCollector.record(sourceMap.lookup(currentTerm), nodeType);
        }
    }

    private static String describeValue(CekValue v) {
        return switch (v) {
            case CekValue.VCon vc -> "VCon(" + vc.constant().type() + ")";
            case CekValue.VDelay _ -> "VDelay";
            case CekValue.VLam _ -> "VLam";
            case CekValue.VConstr vc -> "VConstr(" + vc.tag() + ")";
            case CekValue.VBuiltin vb -> "VBuiltin(" + vb.fun() + ")";
        };
    }

    /**
     * Decompose a constant value for case expression dispatch.
     * Built-in types are treated as constructors:
     * - Bool: False=tag0, True=tag1 (no fields)
     * - Unit: tag0 (no fields)
     * - Integer: tag=value (no fields)
     * - List: Cons=tag0(head, tail), Nil=tag1
     * - Pair: tag0(fst, snd)
     */
    private record CaseDecomposition(int tag, List<CekValue> fields) {}

    /**
     * Decompose a constant for case dispatch, also validating branch count.
     *
     * @param c the constant to decompose
     * @param branchCount the number of case branches (for validation)
     */
    /**
     * @param sourceTerm the term currently attributed for failures; at return phase this is
     *                   the scrutinee term, matching the constructor-tag path above
     */
    private CaseDecomposition decomposeConstantForCase(Constant c, int branchCount,
            Term sourceTerm) {
        return switch (c) {
            case Constant.DataConst dc when caseOnData -> {
                if (!(dc.value() instanceof PlutusData.ConstrData data))
                    throw new CekEvaluationException("Case on Data requires a constructor", sourceTerm);
                var tag = data.constructorTag();
                if (tag.signum() < 0 || tag.compareTo(BigInteger.valueOf(branchCount)) >= 0)
                    throw new CekEvaluationException("Case: Data tag out of range: " + tag, sourceTerm);
                var fields = data.fields().stream().map(Constant::data).toList();
                yield new CaseDecomposition(tag.intValueExact(), List.of(BuiltinHelper.mkList(DefaultUni.DATA, fields)));
            }
            case Constant.BoolConst bc -> {
                validateMaxBranches("Bool", branchCount, 2);
                yield new CaseDecomposition(bc.value() ? 1 : 0, List.of());
            }
            case Constant.UnitConst _ -> {
                validateMaxBranches("Unit", branchCount, 1);
                yield new CaseDecomposition(0, List.of());
            }
            case Constant.IntegerConst ic -> {
                // Integer scrutinees select by value over an unbounded domain. Check the
                // full value against the branch count before narrowing so tags beyond the
                // int range fail as the same machine error as any other out-of-range tag
                // instead of an ArithmeticException.
                var value = ic.value();
                if (value.signum() < 0
                        || value.compareTo(BigInteger.valueOf(branchCount)) >= 0) {
                    throw new CekEvaluationException(
                            "Case: tag " + value + " out of range for " + branchCount
                                    + " branches", sourceTerm);
                }
                yield new CaseDecomposition(value.intValue(), List.of());
            }
            case Constant.ListConst lc -> {
                validateMaxBranches("List", branchCount, 2);
                if (lc.values().isEmpty()) {
                    yield new CaseDecomposition(1, List.of());
                } else {
                    yield new CaseDecomposition(0, List.of(
                            new CekValue.VCon(lc.values().getFirst()),
                            new CekValue.VCon(new Constant.ListConst(lc.elemType(),
                                    lc.values().subList(1, lc.values().size())))));
                }
            }
            case Constant.PairConst pc -> {
                validateMaxBranches("Pair", branchCount, 1);
                yield new CaseDecomposition(0, List.of(
                        new CekValue.VCon(pc.first()),
                        new CekValue.VCon(pc.second())));
            }
            default -> throw new CekEvaluationException(
                    "Cannot use case on constant type: " + c.type());
        };
    }

    private static void validateMaxBranches(String typeName, int actual, int max) {
        if (actual > max) {
            throw new CekEvaluationException(
                    "Case on " + typeName + " allows at most " + max +
                    " branch(es), got " + actual);
        }
    }
}

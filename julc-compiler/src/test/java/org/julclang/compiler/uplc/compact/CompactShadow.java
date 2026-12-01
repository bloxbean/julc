package org.julclang.compiler.uplc.compact;

import org.julclang.compiler.CompilationContext;
import org.julclang.compiler.CompilerOptions;
import org.julclang.compiler.OptimizationLevel;
import org.julclang.compiler.uplc.UplcOptimizer;
import org.julclang.core.Constant;
import org.julclang.core.PlutusData;
import org.julclang.core.Program;
import org.julclang.core.Term;
import org.julclang.core.flat.UplcFlatEncoder;
import org.julclang.vm.EvalOptions;
import org.julclang.vm.EvalResult;
import org.julclang.vm.ExBudget;
import org.julclang.vm.LedgerEvaluationTarget;
import org.julclang.vm.OptimizationCostProfiles;
import org.julclang.vm.PlutusLanguage;
import org.julclang.vm.corpus.EvaluationRecorder;
import org.julclang.vm.java.JavaVmProvider;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * ADR-079's shadow campaign (M0's classification by observation, V4, V10): while any module's tests run, every program a
 * {@code JulcVm} evaluates is also rewritten by the script-size rules, whatever level it was compiled at, and evaluated on
 * the same arguments. The two must end alike, with the same failure text, traces and result; a run that succeeds
 * and costs more is listed for the cost gate. So each of the repository's tests that evaluates
 * something is a differential test of the rules, on its own programs and inputs.
 * <p>
 * It is an {@link EvaluationRecorder}, so nothing in the VM is made for it; {@code adr/evidence/079/shadow.init.gradle} puts
 * it on every test's class path and names it. Differences are written to a file, which the campaign requires to be empty,
 * beside the counts of what ran: evaluations, those too large, eligible, changed, succeeded, inconclusive, dearer, different.
 */
public final class CompactShadow implements EvaluationRecorder {

    private static final ExBudget UNLIMITED = new ExBudget(20_000_000_000L, 60_000_000L);
    private static final int MAX_FLAT_BYTES = 30_000;
    private static final CompilationContext CONTEXT =
            CompilationContext.resolve(new CompilerOptions().setOptimizationLevel(OptimizationLevel.PV11_COMPACT));

    private final Path directory;
    private final Map<String, Term> rewritten = new HashMap<>();
    private final AtomicLong evaluations = new AtomicLong();
    private final AtomicLong large = new AtomicLong();
    private final AtomicLong eligible = new AtomicLong();
    private final AtomicLong changed = new AtomicLong();
    private final AtomicLong succeeded = new AtomicLong();
    private final AtomicLong inconclusive = new AtomicLong();
    private final AtomicLong dearer = new AtomicLong();
    private final AtomicLong differences = new AtomicLong();

    public CompactShadow(String directory) {
        this.directory = Path.of(directory);
        Runtime.getRuntime().addShutdownHook(new Thread(this::summary));
    }

    @Override
    public void record(String provider, String target, List<CostConfiguration> configuration, Program program,
                       List<PlutusData> args, ExBudget budget, EvalResult result) {
        if (!target.contains("V3")) return;
        evaluations.incrementAndGet();
        try {
            Term compact = compact(program);
            if (compact == null) return;
            compare(program.term(), compact, args);
        } catch (StackOverflowError | OutOfMemoryError e) {
            inconclusive.incrementAndGet();
        }
    }

    /** {@code program} after the rules, or null if it is ineligible or they change nothing. */
    private Term compact(Program program) {
        if (program.major() != 1 || program.minor() != 1) return null;
        // The tests of the operand limits evaluate thousands of programs with constants of 65,537 bytes and more, at this
        // level too. Reading each of those again here would take days.
        if (UplcFlatEncoder.encodeProgram(program).length > MAX_FLAT_BYTES) {
            large.incrementAndGet();
            return null;
        }
        if (LedgerEligibility.problem(program, CONTEXT).isPresent()) return null;
        eligible.incrementAndGet();
        var key = java.util.HexFormat.of().formatHex(digest(UplcFlatEncoder.encodeProgram(program)));
        synchronized (rewritten) {
            if (rewritten.size() > 2_000) rewritten.clear();
            if (!rewritten.containsKey(key)) {
                var term = CompactPhase.rewrite(program.term(), Set.copyOf(CompactPhase.RULES), CompactPhase.Observer.NONE).term();
                rewritten.put(key, UplcOptimizer.alphaEquals(term, program.term()) ? null : term);
            }
            return rewritten.get(key);
        }
    }

    private void compare(Term before, Term after, List<PlutusData> args) {
        changed.incrementAndGet();
        var was = run(apply(before, args));
        var is = run(apply(after, args));
        if (was instanceof EvalResult.BudgetExhausted || is instanceof EvalResult.BudgetExhausted) {
            inconclusive.incrementAndGet();
            if (!CompactObservation.couldContinueAlike(traces(was), was instanceof EvalResult.BudgetExhausted, traces(is),
                    is instanceof EvalResult.BudgetExhausted)) difference("traces", before, args, was, is);
            return;
        }
        String problem = null;
        if (was instanceof EvalResult.Success one && is instanceof EvalResult.Success other) {
            succeeded.incrementAndGet();
            if (!one.traces().equals(other.traces())) problem = "traces";
            else if (!same(one.resultTerm(), other.resultTerm())) problem = "result";
            else if (other.consumed().cpuSteps() > one.consumed().cpuSteps()
                    || other.consumed().memoryUnits() > one.consumed().memoryUnits()) dearer(one, other);
        } else if (was instanceof EvalResult.Failure one && is instanceof EvalResult.Failure other) {
            if (!one.traces().equals(other.traces())) problem = "traces";
            else if (!one.error().equals(other.error())) problem = "failure text";
        } else {
            problem = "outcome";
        }
        if (problem != null) difference(problem, before, args, was, is);
    }

    /** A run that succeeds and costs more: I5 bounds it, and it is listed for the cost gate. */
    private synchronized void dearer(EvalResult.Success was, EvalResult.Success is) {
        dearer.incrementAndGet();
        write("costs.tsv", (is.consumed().cpuSteps() - was.consumed().cpuSteps()) + "\t" + was.consumed().cpuSteps() + "\t"
                + (is.consumed().memoryUnits() - was.consumed().memoryUnits()) + "\t" + was.consumed().memoryUnits() + "\n");
    }

    private static Term apply(Term term, List<PlutusData> args) {
        for (var arg : args) term = Term.apply(term, Term.const_(Constant.data(arg)));
        return term;
    }

    /** On a provider of its own, so that the evaluation that is shadowed keeps its configuration, and nothing is recorded. */
    private static EvalResult run(Term term) {
        var profile = OptimizationCostProfiles.PLUTUS_V3_PV11_COSTS_V1;
        var vm = new JavaVmProvider();
        vm.setCostModelParams(profile.costModelParameters(), profile.target());
        return vm.evaluate(Program.plutusV3(term), LedgerEvaluationTarget.pv11(PlutusLanguage.PLUTUS_V3), UNLIMITED, EvalOptions.DEFAULT);
    }

    /** Equal constants, constructors of one tag and equal fields, two thunks, or two functions: the text of those is rewritten. */
    private static boolean same(Term one, Term other) {
        return switch (one) {
            case Term.Const _ -> UplcOptimizer.alphaEquals(one, other);
            case Term.Constr(var tag, var fields) -> other instanceof Term.Constr(var otherTag, var otherFields)
                    && tag == otherTag && fields.size() == otherFields.size()
                    && java.util.stream.IntStream.range(0, fields.size()).allMatch(i -> same(fields.get(i), otherFields.get(i)));
            case Term.Delay _ -> other instanceof Term.Delay;
            // A lambda and a partial application are both functions, and either can be written as the other.
            default -> !(other instanceof Term.Const || other instanceof Term.Constr || other instanceof Term.Delay);
        };
    }

    private static List<String> traces(EvalResult result) {
        return switch (result) {
            case EvalResult.Success success -> success.traces();
            case EvalResult.Failure failure -> failure.traces();
            case EvalResult.BudgetExhausted exhausted -> exhausted.traces();
        };
    }

    private static byte[] digest(byte[] bytes) {
        try {
            return java.security.MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private synchronized void difference(String what, Term before, List<PlutusData> args, EvalResult was, EvalResult is) {
        long number = differences.incrementAndGet();
        write("differences-" + ProcessHandle.current().pid() + ".txt", what + "\n  was " + summary(was) + "\n  is  " + summary(is) + "\n  args "
                + args + "\n" + (number <= 20 ? "  program " + java.util.HexFormat.of().formatHex(
                UplcFlatEncoder.encodeProgram(Program.plutusV3(before))) + "\n" : ""));
    }

    private static String summary(EvalResult result) {
        return switch (result) {
            case EvalResult.Success success -> "returned " + success.consumed() + " " + success.traces();
            case EvalResult.Failure failure -> "failed " + failure.error() + " " + failure.traces();
            case EvalResult.BudgetExhausted _ -> "exhausted";
        };
    }

    private void summary() {
        write("counts.tsv", evaluations + "\t" + large + "\t" + eligible + "\t" + changed + "\t" + succeeded + "\t" + inconclusive + "\t"
                + dearer + "\t" + differences + "\t" + System.getProperty("user.dir") + "\n");
    }

    private void write(String file, String text) {
        try {
            Files.createDirectories(directory);
            Files.writeString(directory.resolve(file), text, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}

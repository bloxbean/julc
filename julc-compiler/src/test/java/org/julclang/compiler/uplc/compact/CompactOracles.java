package org.julclang.compiler.uplc.compact;

import org.julclang.compiler.CompilerTestVm;
import org.julclang.core.Program;
import org.julclang.core.Term;
import org.julclang.vm.EvalResult;
import org.julclang.vm.ExBudget;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.function.Supplier;

/** The oracles of ADR-079 together, on one program and what a rule made of it. */
final class CompactOracles {

    private CompactOracles() {
    }

    /**
     * Fails unless the two are observed to do the same (I1, I4) with the same effects in the same order (I3), also where a
     * function, thunk or constructor they return is used: what it calls then is in no log of the run that returned it.
     */
    static void assertSame(Term before, Term after, Supplier<String> what) {
        assertSame(before, after, what, CompactEffects.Log::agrees);
    }

    private static void assertSame(Term before, Term after, Supplier<String> what,
                                   BiPredicate<CompactEffects.Log, CompactEffects.Log> agree) {
        var one = CompactObservation.of(before);
        var other = CompactObservation.of(after);
        if (CompactObservation.compare(one, other) == CompactObservation.Verdict.DIFFERENT) {
            throw new AssertionError(what.get() + " changes what is observed of " + before + "\n" + one + "\n" + other
                    + "\nafter: " + after);
        }
        assertSameEffects(one, other, what, agree);
    }

    /** Of each run of the observation, however deep in a result what it uses stands. */
    private static void assertSameEffects(CompactObservation.Run one, CompactObservation.Run other, Supplier<String> what,
                                          BiPredicate<CompactEffects.Log, CompactEffects.Log> agree) {
        var effects = CompactEffects.of(one.program());
        var changed = CompactEffects.of(other.program());
        if (!agree.test(effects, changed)) {
            throw new AssertionError(what.get() + " changes the effects of " + one.program() + "\n" + effects + "\n" + changed);
        }
        for (int i = 0; i < Math.min(one.probes().size(), other.probes().size()); i++) {
            assertSameEffects(one.probes().get(i), other.probes().get(i), what, agree);
        }
    }

    /** {@link #assertSame}, but for calls that are not made again: D7's exception in I3. */
    static void assertSameUpToRepetition(Term before, Term after, Supplier<String> what) {
        assertSame(before, after, what, CompactEffects.Log::agreesUpToRepetition);
    }

    /** {@link #assertSame} of what {@code rules} made, with D7's exception only if D7 is one of them. */
    static void assertSame(Set<String> rules, Term before, Term after, Supplier<String> what) {
        if (rules.contains(LeadingUnits.RULE)) assertSameUpToRepetition(before, after, what);
        else assertSame(before, after, what);
    }

    /** The directed programs that the ledger decodes, and the random ones of {@code count} seeds. */
    static List<Term> programs(long from, int count) {
        var undecodable = CompactPrograms.undecodable();
        var programs = new ArrayList<Term>();
        for (var program : CompactPrograms.directed()) {
            if (!undecodable.contains(program)) programs.add(program);
        }
        // -Dadr079.programs=<n> runs n random programs where a test has its own number, for a campaign.
        for (long seed = from; seed < from + Integer.getInteger("adr079.programs", count); seed++) programs.add(CompactPrograms.program(seed));
        return programs;
    }

    /** What a run costs that ends by itself, or null. */
    static ExBudget budget(Term program) {
        var result = CompilerTestVm.pv11().evaluate(Program.plutusV3(program), new ExBudget(2_000_000_000L, 14_000_000L));
        return result instanceof EvalResult.BudgetExhausted ? null : result.budgetConsumed();
    }

    /** What a run that succeeds costs, or null if it does not. */
    static ExBudget successBudget(Term program) {
        return CompilerTestVm.pv11().evaluate(Program.plutusV3(program), new ExBudget(2_000_000_000L, 14_000_000L))
                instanceof EvalResult.Success success ? success.consumed() : null;
    }
}

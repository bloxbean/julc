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

    /**
     * {@link #assertSame} of what {@code rules} made, with D7's exception only if D7 is one of them, and none for D9's
     * folds: a run in which D9 folds is checked by {@link #assertSameRun}, against the sites it reports.
     */
    static void assertSame(Set<String> rules, Term before, Term after, Supplier<String> what) {
        if (rules.contains(LeadingUnits.RULE)) assertSameUpToRepetition(before, after, what);
        else assertSame(before, after, what);
    }

    /** A walk of D9's as the phase's observer saw it. */
    record Walk(String walk, Term before, List<Integer> sites, Term after) {
    }

    /**
     * {@link #assertSame} of a whole run of {@code rules} that made {@code after} of {@code before}, in which D9's walks
     * were {@code walks}. Two checks, and neither stands in for the other:
     * <ul>
     *   <li><b>The ends.</b> {@code before} against {@code after}, observed directly, with the exceptions of the rules
     *       that ran: D7's if it is one of them, and a fold's only if D9 is one of them and its FOLD reports a site. A
     *       chain of steps that each cannot be told apart, for lack of budget in between, does not make the ends the
     *       same.</li>
     *   <li><b>The sites.</b> I3's exception for a fold is granted to a call that FOLD reports and to nothing else: what
     *       the other rules made, before D9, is held to their own exceptions; each walk of D9 to its own, FOLD's sites
     *       replayed; and the walks must lead from the one to the other, as D9 runs last (D10). Without a reported fold
     *       nothing may be missing: a call D9 leaves, because its constant would be longer, is still made.</li>
     * </ul>
     * A walk of D9's where D9 is not one of the rules is an error of the caller's, or of the phase.
     */
    static void assertSameRun(Set<String> rules, Term before, Term after, List<Walk> walks, Supplier<String> what) {
        if (!walks.isEmpty() && !rules.contains(ClosedConstants.RULE)) {
            throw new AssertionError(what.get() + ": D9's walks " + walks.stream().map(Walk::walk).toList() + " without D9 in " + rules);
        }
        var alphaEquals = (BiPredicate<Term, Term>) org.julclang.compiler.uplc.UplcOptimizer::alphaEquals;
        boolean repetitions = rules.contains(LeadingUnits.RULE);
        boolean folds = walks.stream().anyMatch(walk -> walk.walk().equals("FOLD") && !walk.sites().isEmpty());
        if (!alphaEquals.test(before, after)) {
            assertSame(before, after, what, repetitions && folds ? CompactEffects.Log::agreesUpToRepetitionAndFolds
                    : repetitions ? CompactEffects.Log::agreesUpToRepetition
                    : folds ? CompactEffects.Log::agreesUpToFolds : CompactEffects.Log::agrees);
        }
        if (walks.isEmpty()) return;
        Term reached = walks.getFirst().before();
        if (!alphaEquals.test(before, reached)) assertSame(rules, before, reached, what);
        for (var walk : walks) {
            if (!alphaEquals.test(reached, walk.before())) {
                throw new AssertionError(what.get() + ": D9's " + walk.walk() + " did not start from " + reached);
            }
            assertSameWalk(ClosedConstants.RULE, walk.walk(), walk.before(), walk.sites(), walk.after(), what);
            reached = walk.after();
        }
        if (!alphaEquals.test(reached, after)) {
            throw new AssertionError(what.get() + ": the walks D9 reports end at " + reached + ", not at " + after);
        }
    }

    /**
     * {@link #assertSame} of one walk: D9's FOLD may make a call it folds at compile time, and nothing else may change an
     * effect, D9's SHARE included; D7's walk may leave out a call it binds.
     */
    static void assertSameWalk(String rule, String walk, Term before, List<Integer> sites, Term after, Supplier<String> what) {
        if (rule.equals(ClosedConstants.RULE) && walk.equals("FOLD")) {
            // The exception holds only for the calls FOLD reports, and those are exactly what changed.
            org.junit.jupiter.api.Assertions.assertTrue(
                    org.julclang.compiler.uplc.UplcOptimizer.alphaEquals(replayFolds(before, sites), after),
                    () -> what.get() + ": FOLD's sites " + sites + " are not what changed in " + before);
            assertSame(before, after, what, CompactEffects.Log::agreesUpToFolds);
        } else if (rule.equals(LeadingUnits.RULE)) assertSameUpToRepetition(before, after, what);
        else assertSame(before, after, what);
    }

    /**
     * {@code program} with the calls at {@code sites}, pre-order numbers in increasing order, made the constants D9 folds
     * them to; each number must name such a call, and each must be met exactly once.
     */
    static Term replayFolds(Term program, List<Integer> sites) {
        for (int i = 1; i < sites.size(); i++) {
            if (sites.get(i) <= sites.get(i - 1)) throw new AssertionError("FOLD's sites are not increasing: " + sites);
        }
        var consumed = new int[1];
        var next = new int[1];
        Term result = replay(program, next, sites, consumed);
        if (consumed[0] != sites.size()) throw new AssertionError("FOLD's sites " + sites + " name no call in " + program);
        return result;
    }

    private static Term replay(Term term, int[] next, List<Integer> sites, int[] consumed) {
        int number = next[0]++;
        if (consumed[0] < sites.size() && sites.get(consumed[0]) == number) {
            var constant = ClosedConstants.folded(term);
            if (constant == null) throw new AssertionError("no call D9 folds at " + number + ": " + term);
            consumed[0]++;
            next[0] += TestTerms.nodes(term) - 1;
            return Term.const_(constant);
        }
        return switch (term) {
            case Term.Lam(var name, var body) -> Term.lam(name, replay(body, next, sites, consumed));
            default -> TestTerms.mapChildren(term, child -> replay(child, next, sites, consumed));
        };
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

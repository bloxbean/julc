package org.julclang.compiler.uplc.compact;

import org.julclang.compiler.CompilerTestVm;
import org.julclang.compiler.uplc.UplcOptimizer;
import org.julclang.core.Constant;
import org.julclang.core.DefaultFun;
import org.julclang.core.DefaultUni;
import org.julclang.core.PlutusData;
import org.julclang.core.Program;
import org.julclang.core.Term;
import org.julclang.core.flat.UplcFlatEncoder;
import org.julclang.core.text.UplcNames;
import org.julclang.core.text.UplcParser;
import org.julclang.core.text.UplcPrinter;
import org.julclang.vm.EvalResult;
import org.julclang.vm.ExBudget;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;

import static org.julclang.compiler.uplc.compact.CompactPrograms.call;
import static org.julclang.compiler.uplc.compact.CompactPrograms.constant;
import static org.julclang.compiler.uplc.compact.CompactPrograms.integer;
import static org.julclang.compiler.uplc.compact.CompactPrograms.let;
import static org.julclang.compiler.uplc.compact.CompactPrograms.trace;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ADR-079 D9: what is folded and shared, that undoing it gives the program, and what it may cost (V1, V5, I5). */
class ClosedConstantsTest {

    private static final Term UNIT = constant(Constant.unit());
    private static final Set<String> D9 = Set.of(ClosedConstants.RULE);

    // --- FOLD ---

    @Test
    void theThreeCallsAreFoldedWhereFlatDoesNotGrow() {
        assertEquals(new Constant.ListConst(DefaultUni.DATA, List.of()), ClosedConstants.folded(call(DefaultFun.MkNilData, UNIT)));
        // The type of a list of pairs takes more bits than the call: it stays.
        assertNull(ClosedConstants.folded(call(DefaultFun.MkNilPairData, UNIT)));
        assertTrue(ClosedConstants.made(call(DefaultFun.MkNilPairData, UNIT)) != null);
        var fields = constant(new Constant.ListConst(DefaultUni.DATA, List.of(new Constant.DataConst(PlutusData.integer(5)))));
        assertEquals(new Constant.DataConst(new PlutusData.ConstrData(3, List.of(PlutusData.integer(5)))),
                ClosedConstants.folded(call(DefaultFun.ConstrData, integer(3), fields)));
    }

    /** {@code constrData} fails on a tag that is not a Word64; a fold takes only {@code 0..2^31-1}, and anything else stays. */
    @Test
    void aTagOutsideTheRangeOrArgumentsThatAreNotConstantsStay() {
        var empty = constant(new Constant.ListConst(DefaultUni.DATA, List.of()));
        assertTrue(ClosedConstants.made(call(DefaultFun.ConstrData, integer(Integer.MAX_VALUE), empty)) != null);
        for (var tag : List.of(BigInteger.valueOf(-1), BigInteger.valueOf(1L << 31), BigInteger.ONE.shiftLeft(64))) {
            assertNull(ClosedConstants.made(call(DefaultFun.ConstrData, constant(Constant.integer(tag)), empty)), tag::toString);
        }
        assertNull(ClosedConstants.made(call(DefaultFun.ConstrData, Term.var(1), empty)));
        // A list of anything but Data fails when it runs on the ledger, whose unlifting checks the list's type even when it
        // is empty (JuLC's Java VM accepts the empty one): it is not made a constant.
        var integers = constant(new Constant.ListConst(DefaultUni.INTEGER, List.of()));
        assertNull(ClosedConstants.made(call(DefaultFun.ConstrData, integer(0), integers)));
        assertNull(ClosedConstants.made(call(DefaultFun.ConstrData, integer(0), Term.var(1))));
        assertNull(ClosedConstants.made(call(DefaultFun.MkNilData, Term.var(1))));
        assertNull(ClosedConstants.made(call(DefaultFun.ConstrData, integer(0))));
        // Under a delay the call is folded as anywhere else: the constant is what it would make whenever it ran.
        var delayed = Term.delay(call(DefaultFun.MkNilData, UNIT));
        var result = CompactPhase.rewrite(delayed, D9, CompactPhase.Observer.NONE).term();
        assertTrue(result instanceof Term.Delay(Term.Const _), result::toString);
        var wide = Term.delay(call(DefaultFun.ConstrData, constant(Constant.integer(BigInteger.ONE.shiftLeft(32))), empty));
        assertTrue(UplcOptimizer.alphaEquals(wide, CompactPhase.rewrite(wide, D9, CompactPhase.Observer.NONE).term()));
    }

    /** V1 for the folds: each constant is what evaluating its call gives. */
    @Test
    void eachFoldIsWhatTheCallEvaluatesTo() {
        var random = new Random(9);
        int folds = 0;
        for (int i = 0; i < 400; i++) {
            Term call = randomCall(random);
            var made = ClosedConstants.made(call);
            if (made == null) continue;
            folds++;
            var evaluated = CompilerTestVm.pv11().evaluate(Program.plutusV3(call), new ExBudget(1_000_000_000L, 10_000_000L));
            assertTrue(evaluated instanceof EvalResult.Success, evaluated::toString);
            assertEquals(Term.const_(made), ((EvalResult.Success) evaluated).resultTerm(), call::toString);
        }
        assertTrue(folds > 300, folds + " folds");
    }

    /** Wherever a call stands, so whatever padding its byte strings take, the program does not grow when it is folded. */
    @Test
    void aFoldNeverGrowsTheProgram() {
        var random = new Random(91);
        int folded = 0;
        for (int i = 0; i < 3_000; i++) {
            Term call = randomCall(random);
            // Bits before the call, from none to seven past a byte.
            // Bits before the call: each constr adds 13 (5 mod 8) and each delay 4, so every offset past a byte is met.
            Term program = call;
            for (int pad = random.nextInt(8); pad > 0; pad--) program = new Term.Constr(0, List.of(program));
            if (random.nextBoolean()) program = Term.delay(program);
            var result = ClosedConstants.fold(Node.of(program));
            if (result.sites().isEmpty()) continue;
            folded++;
            assertTrue(size(Node.term(result.program())) <= size(program), program::toString);
        }
        assertTrue(folded > 1_000, folded + " folded");
    }

    // --- SHARE ---

    @Test
    void aRepeatedClosedValueIsBoundAtTheRoot() {
        var bytes = constant(Constant.byteString(new byte[40]));
        Term program = Term.lam("x", new Term.Constr(0, List.of(bytes, bytes, bytes)));
        var result = run(program);
        assertTrue(result instanceof Term.Apply(Term.Lam _, Term.Const _), result::toString);
        assertTrue(UplcOptimizer.alphaEquals(program, undo(result)), result::toString);
        // A lam and a delay, and a lam that reads a shared constant it contains, which is bound outside it.
        var function = Term.lam("y", call(DefaultFun.AppendByteString, Term.var(1), bytes));
        Term nested = new Term.Constr(0, List.of(function, function, Term.delay(bytes), Term.delay(bytes), bytes));
        var shared = run(nested);
        assertTrue(roots(shared) >= 2, shared::toString);
        assertTrue(UplcOptimizer.alphaEquals(nested, undo(shared)), shared::toString);
        CompactOracles.assertSame(D9, nested, shared, () -> "nested");
    }

    /** Each binder has a name of its own, so the program's text, with names made printable, parses back to its bytes. */
    @Test
    void theTextOfTwoSharedValuesParsesBack() {
        var one = constant(Constant.byteString(new byte[40]));
        var two = constant(Constant.byteString(new byte[] {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20}));
        var result = run(Term.lam("x", new Term.Constr(0, List.of(one, two, one, two, one, two))));
        assertEquals(2, roots(result), result::toString);
        var program = Program.plutusV3(result);
        var text = UplcPrinter.print(UplcNames.uniquify(program));
        assertEquals(UplcFlatEncoder.encodeProgram(program).length,
                UplcFlatEncoder.encodeProgram(UplcParser.parseProgram(text)).length, text);
        assertTrue(java.util.Arrays.equals(UplcFlatEncoder.encodeProgram(program),
                UplcFlatEncoder.encodeProgram(UplcParser.parseProgram(text))), text);
    }

    /** A saturated application runs where it stands; an open value reads a binder; neither is moved to the root. */
    @Test
    void neitherACallNorAnOpenValueIsShared() {
        var bytes = constant(Constant.byteString(new byte[40]));
        Term saturated = call(DefaultFun.AppendByteString, bytes, bytes);
        Term program = new Term.Constr(0, List.of(trace("first", UNIT), saturated, saturated, saturated));
        var result = run(program);
        // The byte string is shared; the call stays where it was, after the trace, three times.
        assertEquals(1, roots(result), result::toString);
        assertTrue(rootValues(result).getFirst() instanceof Term.Const, result::toString);
        assertTrue(UplcOptimizer.alphaEquals(program, undo(result)), result::toString);
        CompactOracles.assertSame(D9, program, result, () -> "saturated");
        Term open = Term.lam("x", new Term.Constr(0, List.of(Term.lam("y", call(DefaultFun.AppendByteString, Term.var(2), bytes)),
                Term.lam("y", call(DefaultFun.AppendByteString, Term.var(2), bytes)))));
        var openResult = run(open);
        for (var value : rootValues(openResult)) assertTrue(TestTerms.closed(value), value::toString);
    }

    /**
     * Where the constant is within the call's bits only at its shortest padding, it could grow the program where it stands:
     * it is not made.
     */
    @Test
    void aFoldThatCouldGrowIsNotMade() {
        var random = new Random(912);
        int band = 0;
        for (int i = 0; i < 40_000 && band < 20; i++) {
            Term call = randomCall(random);
            var made = ClosedConstants.made(call);
            if (made == null) continue;
            long call_ = ClosedConstants.callBits(call);
            if (ClosedConstants.bits(made, false) + 4 <= call_ && ClosedConstants.bits(made, true) + 4 > call_) {
                band++;
                assertNull(ClosedConstants.folded(call), call::toString);
            }
        }
        assertTrue(band > 0, "no call in the band was drawn");
    }

    /** A builtin forced fewer times than its type arity is not the value D9 shares: it shares builtins forced exactly so. */
    @Test
    void anUnderForcedBuiltinIsNotShared() {
        var once = Term.force(Term.builtin(DefaultFun.FstPair));
        var fields = new ArrayList<Term>();
        for (int i = 0; i < 12; i++) fields.add(once);
        var result = run(Term.lam("x", new Term.Constr(0, fields)));
        for (var value : rootValues(result)) assertTrue(!value.equals(once), result::toString);
    }

    /** Sizes counted against what is already chosen: a thunk of a shared value is not worth a binding of its own. */
    @Test
    void aValueIsPricedWithWhatIsChosenInIt() {
        var bytes = constant(Constant.byteString(new byte[100]));
        Term program = new Term.Constr(0, List.of(Term.delay(bytes), Term.delay(bytes), bytes));
        Term onlyTheBytes = Term.apply(Term.lam("s", new Term.Constr(0, List.of(Term.delay(Term.var(1)), Term.delay(Term.var(1)),
                Term.var(1)))), bytes);
        assertTrue(size(run(program)) <= size(onlyTheBytes), () -> run(program).toString());
        // And framing counts: sixteen thunks of an empty constructor are worth sharing.
        var fields = new ArrayList<Term>();
        for (int i = 0; i < 16; i++) fields.add(Term.delay(new Term.Constr(0, List.of())));
        Term many = new Term.Constr(0, fields);
        assertTrue(size(run(many)) < size(many), () -> run(many).toString());
    }

    /** D10: nothing runs after D9; a binding its FOLD made trivial stays, as no round follows it. */
    @Test
    void whatFoldMadeIsLeftAlone() {
        Term program = Term.apply(Term.lam("u", UNIT), call(DefaultFun.MkNilData, UNIT));
        var result = CompactPhase.rewrite(program, Set.copyOf(CompactPhase.RULES), CompactPhase.Observer.NONE).term();
        assertTrue(result instanceof Term.Apply(Term.Lam _, Term.Const _), result::toString);
    }

    /** A builtin forced more often than its type arity fails when it is evaluated: binding it at the root would fail there. */
    @Test
    void anOverForcedBuiltinIsNotShared() {
        var overForced = Term.force(Term.force(Term.builtin(DefaultFun.HeadList)));
        // Under a lambda that is never applied, the program returns the lambda and never forces the builtin twice.
        Term program = Term.lam("x", new Term.Constr(0, List.of(overForced, overForced, overForced, overForced, overForced)));
        var result = run(program);
        for (var value : rootValues(result)) assertTrue(!value.equals(overForced), result::toString);
        CompactOracles.assertSame(D9, program, result, () -> "over-forced");
    }

    /** D10: D9 runs once and last, so no rule's step follows its steps. */
    @Test
    void nothingRunsAfterD9() {
        int ended = 0;
        for (var program : CompactOracles.programs(11_000_000, 1_500)) {
            var steps = CompactPhase.rewrite(program, Set.copyOf(CompactPhase.RULES), CompactPhase.Observer.NONE).steps();
            boolean seen = false;
            for (var step : steps) {
                if (step.rule().equals(ClosedConstants.RULE)) seen = true;
                else assertTrue(!seen, () -> step.rule() + " after D9 in " + steps);
            }
            if (seen) ended++;
        }
        assertTrue(ended > 100, ended + " ended with D9");
    }

    @Test
    void atMostSixtyFourValuesAreShared() {
        var fields = new ArrayList<Term>();
        for (int i = 0; i < 100; i++) {
            var bytes = constant(Constant.byteString(new byte[] {(byte) i, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15}));
            fields.add(bytes);
            fields.add(bytes);
        }
        var result = run(new Term.Constr(0, fields));
        assertEquals(ClosedConstants.MAX_SHARED, roots(result));
    }

    /** V1 and V5 on random programs: undoing the root bindings gives the program D9 shared from, and it means the same. */
    @Test
    void undoingTheBindingsGivesTheProgram() {
        int shared = 0;
        int folded = 0;
        for (var program : CompactOracles.programs(9_000_000, 4_000)) {
            var walks = new ArrayList<String>();
            var before = new Term[1];
            var result = CompactPhase.rewrite(program, D9, (rule, walk, from, sites, after) -> {
                walks.add(walk);
                if (walk.equals("FOLD")) CompactOracles.assertSameWalk(rule, walk, from, sites, after, from::toString);
                if (walk.equals("SHARE")) {
                    assertEquals(readSites(from, after), sites, from::toString);
                    // Sharing changes no effect: only the folds are I3's exception.
                    CompactOracles.assertSameWalk(rule, walk, from, sites, after, from::toString);
                    before[0] = from;
                    assertTrue(UplcOptimizer.alphaEquals(from, undo(after)), () -> "undo " + from + "\n" + after);
                    assertEquals(sites.size(), sites.stream().distinct().count());
                    assertTrue(size(after) < size(from));
                }
            }).term();
            if (walks.contains("FOLD")) folded++;
            if (walks.contains("SHARE")) shared++;
            if (!walks.isEmpty()) CompactOracles.assertSame(D9, program, result, program::toString);
        }
        assertTrue(shared > 200 && folded > 200, shared + " shared, " + folded + " folded");
    }

    /** I5: a run costs at most 2 + v steps more for each shared value of v steps, once; a fold only saves. */
    @Test
    void aRunCostsAtMostWhatI5Allows() {
        int compared = 0;
        for (var program : CompactOracles.programs(10_000_000, 3_000)) {
            var result = CompactPhase.rewrite(program, D9, CompactPhase.Observer.NONE).term();
            var before = CompactOracles.successBudget(program);
            if (before == null || UplcOptimizer.alphaEquals(program, result)) continue;
            var after = CompactOracles.successBudget(result);
            assertTrue(after != null, program::toString);
            long steps = 0;
            for (var value : rootValues(result)) steps += 2 + valueSteps(value);
            compared++;
            assertTrue(after.cpuSteps() <= before.cpuSteps() + 16_000 * steps
                    && after.memoryUnits() <= before.memoryUnits() + 100 * steps, () -> program + "\n" + after + " against " + before);
        }
        assertTrue(compared > 200, compared + " compared");
    }

    /** I5, exactly: a shared value of v steps read k times on the path that runs costs 2 + v + k(1 - v) steps more. */
    @Test
    void aSharedValueCostsWhatI5Says() {
        var bytes = constant(Constant.byteString(new byte[40]));
        var fstPair = Term.force(Term.force(Term.builtin(DefaultFun.FstPair)));
        for (int k : new int[] {2, 3, 8}) {
            var reads = new ArrayList<Term>();
            for (int i = 0; i < k; i++) reads.add(bytes);
            check(new Term.Constr(0, reads), 1, k);
        }
        for (int k : new int[] {8, 16}) {
            // A builtin forced twice is three steps, and each read of its variable one: k reads save 2k.
            var calls = new ArrayList<Term>();
            for (int i = 0; i < k; i++) {
                calls.add(call(fstPair, constant(new Constant.PairConst(Constant.integer(i), Constant.integer(2)))));
            }
            check(new Term.Constr(0, calls), 3, k);
        }
    }

    /** {@code program} after D9 costs {@code 2 + v + k(1 - v)} steps more than before, for one value of {@code v} steps. */
    private static void check(Term program, int v, int k) {
        var result = run(program);
        assertEquals(1, roots(result), result::toString);
        var before = CompactOracles.successBudget(program);
        var after = CompactOracles.successBudget(result);
        long steps = 2 + v + (long) k * (1 - v);
        assertEquals(before.cpuSteps() + 16_000 * steps, after.cpuSteps(), program::toString);
        assertEquals(before.memoryUnits() + 100 * steps, after.memoryUnits(), program::toString);
    }

    @Test
    void longProgramsNeedNoStack() throws InterruptedException {
        int length = 60_000;
        var bytes = constant(Constant.byteString(new byte[20]));
        Term deep = UNIT;
        Term lets = UNIT;
        for (int i = 0; i < length; i++) {
            deep = Term.delay(new Term.Constr(0, List.of(bytes, call(DefaultFun.MkNilData, UNIT), deep)));
            lets = Term.lam("x", lets);
        }
        // A chain of forces: the shareable value at its bottom is found in one pass, not once for each force.
        Term forces = Term.builtin(DefaultFun.HeadList);
        for (int i = 0; i < length; i++) forces = Term.force(forces);
        var programs = List.of(deep, lets, forces);
        var failure = new Throwable[1];
        var thread = new Thread(null, () -> {
            try {
                for (var program : programs) CompactPhase.rewrite(program, D9, CompactPhase.Observer.NONE);
            } catch (Throwable e) {
                failure[0] = e;
            }
        }, "small stack", 256 << 10);
        thread.start();
        thread.join(120_000);
        assertTrue(!thread.isAlive(), "not done");
        if (failure[0] != null) throw new AssertionError(failure[0]);
    }

    // --- helpers ---

    private static Term run(Term program) {
        return CompactPhase.rewrite(program, D9, CompactPhase.Observer.NONE).term();
    }

    /** How many of D9's binders are at the root. */
    private static int roots(Term term) {
        return rootValues(term).size();
    }

    private static List<Term> rootValues(Term term) {
        var values = new ArrayList<Term>();
        while (term instanceof Term.Apply(Term.Lam(var name, var body), var value) && name.matches("#shared\\d+")) {
            values.add(value);
            term = body;
        }
        return values;
    }

    /**
     * The pre-order numbers of the nodes of {@code before} that {@code after} reads through a root binder of D9's: read off
     * the program D9 emitted, its body against {@code before} and each binding against its value's first occurrence there.
     */
    private static List<Integer> readSites(Term before, Term after) {
        var bound = new ArrayList<Term>();
        Term body = after;
        while (body instanceof Term.Apply(Term.Lam(var name, var inner), var value) && name.matches("#shared\\d+")) {
            bound.add(value);
            body = inner;
        }
        var reads = new java.util.TreeSet<Integer>();
        zip(before, body, 0, new int[1], reads);
        // Each binding is its value's first occurrence, in which the smaller values it holds are read too.
        for (int i = 0; i < bound.size(); i++) {
            Term value = bound.get(i);
            for (int j = i - 1; j >= 0; j--) value = TestTerms.substitute(value, undone(bound, j));
            int first = firstOccurrence(before, value, new int[1]);
            assertTrue(first >= 0, "a shared value that does not occur");
            zip(subterm(before, first, new int[1]), bound.get(i), 0, new int[] {first}, reads);
        }
        return List.copyOf(reads);
    }

    /** The bound value {@code j} with the ones bound outside it substituted, closed. */
    private static Term undone(List<Term> bound, int j) {
        Term value = bound.get(j);
        for (int k = j - 1; k >= 0; k--) value = TestTerms.substitute(value, undone(bound, k));
        return value;
    }

    /** Walks {@code from} and {@code to} together; a variable of {@code to} past its own lambdas is a read of {@code from}'s node. */
    private static void zip(Term from, Term to, int lambdas, int[] next, Set<Integer> reads) {
        int number = next[0]++;
        if (to instanceof Term.Var(var name) && name.index() > lambdas && !(from instanceof Term.Var)) {
            reads.add(number);
            next[0] += TestTerms.nodes(from) - 1;
            return;
        }
        var fromChildren = children(from);
        var toChildren = children(to);
        assertEquals(fromChildren.size(), toChildren.size(), () -> "shapes differ: " + from + " / " + to);
        for (int i = 0; i < fromChildren.size(); i++) {
            zip(fromChildren.get(i), toChildren.get(i), to instanceof Term.Lam ? lambdas + 1 : lambdas, next, reads);
        }
    }

    private static List<Term> children(Term term) {
        var children = new ArrayList<Term>();
        TestTerms.mapChildren(term, child -> {
            children.add(child);
            return child;
        });
        if (term instanceof Term.Lam(_, var body)) return List.of(body);
        return children;
    }

    private static int firstOccurrence(Term term, Term value, int[] next) {
        int number = next[0]++;
        if (UplcOptimizer.alphaEquals(term, value)) return number;
        for (var child : children(term)) {
            int found = firstOccurrence(child, value, next);
            if (found >= 0) return found;
        }
        return -1;
    }

    private static Term subterm(Term term, int target, int[] next) {
        int number = next[0]++;
        if (number == target) return term;
        for (var child : children(term)) {
            int before = next[0];
            if (target < before + TestTerms.nodes(child)) return subterm(child, target, next);
            next[0] = before + TestTerms.nodes(child);
        }
        throw new AssertionError("no node " + target);
    }

    /** The root bindings substituted back, outermost first, with the textbook substitution. */
    private static Term undo(Term term) {
        while (term instanceof Term.Apply(Term.Lam(var name, var body), var value) && name.matches("#shared\\d+")) {
            term = TestTerms.substitute(body, value);
        }
        return term;
    }

    /** The steps a shared value takes to evaluate: one, or one for each force and one for its builtin. */
    private static long valueSteps(Term value) {
        long steps = 1;
        while (value instanceof Term.Force(var inner)) {
            steps++;
            value = inner;
        }
        return steps;
    }

    private static Term randomCall(Random random) {
        return switch (random.nextInt(4)) {
            case 0 -> call(DefaultFun.MkNilData, UNIT);
            case 1 -> call(DefaultFun.MkNilPairData, UNIT);
            default -> {
                var fields = new ArrayList<Constant>();
                for (int i = random.nextInt(4); i > 0; i--) {
                    byte[] bytes = new byte[random.nextInt(300)];
                    random.nextBytes(bytes);
                    fields.add(new Constant.DataConst(random.nextBoolean() ? PlutusData.bytes(bytes)
                            : PlutusData.integer(new BigInteger(random.nextInt(200), random))));
                }
                long tag = switch (random.nextInt(4)) {
                    case 0 -> random.nextInt(7);
                    case 1 -> 121 + random.nextInt(200);
                    case 2 -> Integer.MAX_VALUE - random.nextInt(3);
                    default -> random.nextInt(Integer.MAX_VALUE);
                };
                yield call(DefaultFun.ConstrData, integer(tag), constant(new Constant.ListConst(DefaultUni.DATA, fields)));
            }
        };
    }

    private static int size(Term term) {
        return UplcFlatEncoder.encodeProgram(Program.plutusV3(term)).length;
    }
}

package org.julclang.decompiler.input;

import org.julclang.compiler.CompileResult;
import org.julclang.compiler.CompilerOptions;
import org.julclang.compiler.JulcCompiler;
import org.julclang.compiler.OptimizationLevel;
import org.julclang.compiler.codegen.SharedBindings;
import org.julclang.compiler.uplc.UplcOptimizer;
import org.julclang.core.Constant;
import org.julclang.core.DefaultFun;
import org.julclang.core.DefaultUni;
import org.julclang.core.NamedDeBruijn;
import org.julclang.core.PlutusData;
import org.julclang.core.Program;
import org.julclang.core.Term;
import org.julclang.core.flat.UplcFlatEncoder;
import org.julclang.decompiler.DecompileOptions;
import org.julclang.decompiler.JulcDecompiler;
import org.julclang.vm.EvalResult;
import org.julclang.vm.JulcVm;
import org.julclang.stdlib.StdlibRegistry;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ADR-076 and ADR-079 D9: the decompiler reads a script with shared root bindings as it was before the sharing. */
class SharedRootBindingsTest {

    private static final Term HEAD = Term.force(Term.builtin(DefaultFun.HeadList));
    private static final Term TAIL = Term.force(Term.builtin(DefaultFun.TailList));

    /** {@code \datum \ctx. headList (tailList ctx)} with the forced builtins written out, or read from root binders. */
    private static Term validator(Term head, Term tail) {
        return Term.lam("datum", Term.lam("ctx", Term.apply(head, Term.apply(tail, Term.var(1)))));
    }

    @Test
    void sharedRootBindingsAreSubstitutedBack() {
        Term original = validator(HEAD, TAIL);
        // Root binders: #headList outermost, #tailList inside it; under the two lambdas they are indices 4 and 3.
        Term shared = Term.apply(Term.lam("#headList", Term.apply(Term.lam("#tailList",
                validator(Term.var(4), Term.var(3))), TAIL)), HEAD);
        var program = Program.plutusV3(shared);
        assertEquals(original, SharedRootBindings.inline(program).term());
        assertEquals(2, ScriptAnalyzer.analyze(SharedRootBindings.inline(program)).estimatedArity());
        assertEquals(0, ScriptAnalyzer.analyze(program).estimatedArity(), "the arity the decompiler saw before");
    }

    @Test
    void aScriptWithoutSharedBindingsIsUnchanged() {
        var program = Program.plutusV3(validator(HEAD, TAIL));
        assertSame(program, SharedRootBindings.inline(program));
        // A root let of something other than a shared value is not touched either: a saturated application, which would
        // run on paths that never read it, and builtins forced fewer or more times than their type arity.
        for (Term value : List.of(Term.apply(Term.apply(Term.builtin(DefaultFun.AddInteger), integer(1)), integer(2)),
                Term.builtin(DefaultFun.HeadList), Term.force(HEAD), Term.error(), Term.constr(0, integer(1)))) {
            var other = Program.plutusV3(Term.apply(Term.lam("x", validator(HEAD, TAIL)), value));
            assertSame(other, SharedRootBindings.inline(other), value.toString());
            assertEquals(0, SharedRootBindings.estimatedArity(other));
        }
    }

    // ---- ADR-079 D9: constants, lams, delays and forced builtins, which may read earlier root bindings ----

    private static Term integer(long value) {
        return Term.const_(Constant.integer(value));
    }

    /** {@code [(\s. body) value]}, a root binding. */
    private static Term let(String name, Term value, Term body) {
        return Term.apply(Term.lam(name, body), value);
    }

    /** A builtin applied to its arguments. */
    private static Term call(DefaultFun fun, Term... arguments) {
        Term term = Term.builtin(fun);
        for (Term argument : arguments) term = Term.apply(term, argument);
        return term;
    }

    @Test
    void everyKindOfValueIsPeeled() {
        var data = PlutusData.constr(1, PlutusData.integer(5), PlutusData.bytes(new byte[] {1, 2}));
        var values = List.of(
                integer(-42),
                Term.const_(Constant.byteString(new byte[] {(byte) 0xca, (byte) 0xfe})),
                Term.const_(Constant.string("shared")),
                Term.const_(Constant.unit()),
                Term.const_(Constant.bool(true)),
                Term.const_(Constant.data(data)),
                Term.const_(new Constant.ListConst(DefaultUni.INTEGER, List.of(Constant.integer(1), Constant.integer(2)))),
                Term.const_(new Constant.PairConst(Constant.integer(1), Constant.data(data))),
                Term.const_(Constant.array(DefaultUni.INTEGER, List.of(Constant.integer(3)))),
                Term.const_(Constant.ValueConst.normalize(List.of(new Constant.ValueConst.ValueEntry(new byte[28],
                        List.of(new Constant.ValueConst.TokenEntry(new byte[] {7}, BigInteger.TEN)))))),
                Term.lam("x", Term.var(1)),
                Term.delay(Term.error()),
                Term.builtin(DefaultFun.AddInteger),
                HEAD,
                Term.force(Term.force(Term.builtin(DefaultFun.FstPair))));
        for (Term value : values) {
            // \datum \ctx. [s datum], with the root binder at index 3 under the validator's lambdas.
            var program = Program.plutusV3(let("#s", value, Term.lam("datum", Term.lam("ctx",
                    Term.apply(Term.var(3), Term.var(2))))));
            var expected = Term.lam("datum", Term.lam("ctx", Term.apply(value, Term.var(2))));
            assertEquals(expected, SharedRootBindings.inline(program).term(), value.toString());
            assertEquals(2, SharedRootBindings.estimatedArity(program), value.toString());
            assertEquals(0, ScriptAnalyzer.estimatedArity(program), "the arity before peeling");
        }
    }

    /**
     * A parameterized validator {@code \p \datum \ctx} under dependent root bindings: a constant, a {@code lam} that
     * reads it, a {@code delay} that reads that {@code lam} twice, and a builtin. It is {@code True} when
     * {@code p + 7 == 5 + 7 + 7}, so when {@code p} is 12, and fails when {@code p} is not an integer.
     */
    private static Program dependent() {
        Term seven = integer(7);
        Term addSeven = Term.lam("x", call(DefaultFun.AddInteger, Term.var(1), Term.var(2)));  // reads s1
        Term twice = Term.delay(Term.apply(Term.var(1), Term.apply(Term.var(1), integer(5)))); // reads s2
        Term unI = Term.builtin(DefaultFun.UnIData);
        // Under the root binders s1 .. s4 and \p \datum \ctx: s4 = 4, s3 = 5, s2 = 6, s1 = 7; p = 3.
        Term body = Term.lam("p", Term.lam("datum", Term.lam("ctx", call(DefaultFun.EqualsInteger,
                Term.apply(Term.var(6), Term.apply(Term.var(4), Term.var(3))), Term.force(Term.var(5))))));
        return Program.plutusV3(let("#seven", seven, let("#addSeven", addSeven, let("#twice", twice,
                let("#unI", unI, body)))));
    }

    @Test
    void dependentBindingsAreSubstitutedInOrderWithoutCapture() {
        var program = dependent();
        Term addSeven = Term.lam("x", call(DefaultFun.AddInteger, Term.var(1), integer(7)));
        Term expected = Term.lam("p", Term.lam("datum", Term.lam("ctx", call(DefaultFun.EqualsInteger,
                Term.apply(addSeven, Term.apply(Term.builtin(DefaultFun.UnIData), Term.var(3))),
                Term.force(Term.delay(Term.apply(addSeven, Term.apply(addSeven, integer(5)))))))));
        assertEquals(expected, SharedRootBindings.inline(program).term());
        assertEquals(3, SharedRootBindings.estimatedArity(program));
        assertEquals(3, JulcDecompiler.decompile(program, DecompileOptions.disassembly()).stats().estimatedArity());
    }

    /** The original and the peeled program, applied to the same arguments, give the same outcome on the Java VM. */
    private static void assertSameApplied(Program original, List<List<PlutusData>> argumentLists) {
        var peeled = SharedRootBindings.inline(original);
        var vm = JulcVm.create("Java");
        for (var arguments : argumentLists) {
            var before = vm.evaluateWithArgs(original, arguments);
            var after = vm.evaluateWithArgs(peeled, arguments);
            assertEquals(before.getClass(), after.getClass(), arguments.toString());
            assertEquals(before.traces(), after.traces(), arguments.toString());
            if (before instanceof EvalResult.Success success) {
                assertEquals(success.resultTerm(), ((EvalResult.Success) after).resultTerm(), arguments.toString());
            }
        }
    }

    @Test
    void appliedResultsAgree() {
        var unit = PlutusData.constr(0);
        assertSameApplied(dependent(), List.of(
                List.of(PlutusData.integer(12), unit, unit),
                List.of(PlutusData.integer(13), unit, unit),
                List.of(PlutusData.bytes(new byte[] {1}), unit, unit)));
        var vm = JulcVm.create("Java");
        var accepted = vm.evaluateWithArgs(dependent(), List.of(PlutusData.integer(12), unit, unit));
        assertEquals(Term.const_(Constant.bool(true)), ((EvalResult.Success) accepted).resultTerm());
        assertTrue(vm.evaluateWithArgs(dependent(), List.of(PlutusData.bytes(new byte[] {1}), unit, unit))
                instanceof EvalResult.Failure, "the failure path is compared too");
        assertSameApplied(doubling(10), List.of(List.of(PlutusData.integer(3), unit, unit)));
    }

    /**
     * {@code k} root bindings, each but the first a {@code lam} that reads the one before twice,
     * {@code si = \x. s(i-1) (s(i-1) x)}, from {@code s1 = \x. x}, under the parameterized validator
     * {@code \p \datum \ctx. sk p}. Each link doubles the term that substitution gives.
     */
    private static Program doubling(int k) {
        Term term = Term.lam("p", Term.lam("datum", Term.lam("ctx", Term.apply(Term.var(4), Term.var(3)))));
        for (int i = k; i >= 2; i--) {
            term = let("#s" + i, Term.lam("x", Term.apply(Term.var(2), Term.apply(Term.var(2), Term.var(1)))), term);
        }
        return Program.plutusV3(let("#s1", Term.lam("x", Term.var(1)), term));
    }

    /** The number of nodes {@code doubling(k)} has once substituted: {@code |r1| = 2, |ri| = 4 + 2 |r(i-1)|}, plus 5. */
    private static long doublingSize(int k) {
        long size = 2;
        for (int i = 2; i <= k; i++) size = 4 + 2 * size;
        return size + 5;
    }

    @Test
    void aChainThatDoublesIsPeeledUpToTheBoundAndRefusedBeyondIt() {
        assertTrue(doublingSize(18) <= SharedRootBindings.MIN_LIMIT && doublingSize(19) > SharedRootBindings.MIN_LIMIT);
        assertEquals(SharedRootBindings.MIN_LIMIT, SharedRootBindings.limit(doubling(19).term()), "a small script");
        var peeled = SharedRootBindings.inline(doubling(18));
        assertEquals(doublingSize(18), ScriptAnalyzer.analyze(peeled).totalNodes());
        assertEquals(3, ScriptAnalyzer.estimatedArity(peeled));
        for (int k : List.of(19, 64)) {
            var program = doubling(k);
            var refused = assertThrows(UnsupportedScriptException.class, () -> SharedRootBindings.inline(program));
            assertTrue(refused.getMessage().contains("does not support"), refused.getMessage());
            assertEquals(3, SharedRootBindings.estimatedArity(program), "the arity without substituting");
        }
    }

    @Test
    void theDecompilerRefusesAChainBeyondTheBoundAndStillDisassemblesIt() {
        var program = doubling(64);
        for (var options : List.of(DecompileOptions.structured(), DecompileOptions.typed(), DecompileOptions.defaults())) {
            assertThrows(UnsupportedScriptException.class, () -> JulcDecompiler.decompile(program, options));
            assertThrows(UnsupportedScriptException.class,
                    () -> JulcDecompiler.decompile(hex(program), options), "decoded from FLAT, too");
        }
        // The disassembly shows the script as deployed, with the validator's three parameters: never the none that the
        // root bindings show, and never a structure or a signature from a chain it has not peeled.
        var disassembly = JulcDecompiler.disassemble(hex(program));
        assertEquals(3, disassembly.stats().estimatedArity());
        assertEquals(ScriptAnalyzer.analyze(program).totalNodes(), disassembly.stats().totalNodes());
        assertTrue(disassembly.hir() == null && disassembly.javaSource() == null);
        // Within the bound the same validator decompiles, with its parameters.
        var within = JulcDecompiler.decompile(doubling(10), DecompileOptions.defaults());
        assertEquals(3, within.stats().estimatedArity());
        assertTrue(within.javaSource() != null);
        assertTrue(JulcDecompiler.decompile(dependent(), DecompileOptions.defaults()).javaSource() != null);
    }

    @Test
    void aValueThatIsNotClosedOverTheChainEndsIt() {
        // s1 = 1; s2 = \x. [[x s1] v] where v reaches past s1: a free variable of the script. Only s1 is peeled.
        Term open = Term.lam("x", Term.apply(Term.apply(Term.var(1), Term.var(2)),
                Term.var(new NamedDeBruijn("free", 3))));
        Term body = Term.lam("datum", Term.apply(Term.var(2), Term.var(1)));
        var program = Program.plutusV3(let("#s1", integer(1), let("#s2", open, body)));
        // The second binding stays; s1 inside it is substituted, and the variable past the chain loses the binder peeled.
        Term expected = let("#s2", Term.lam("x", Term.apply(Term.apply(Term.var(1), integer(1)),
                Term.var(new NamedDeBruijn("free", 2)))), body);
        assertEquals(expected, SharedRootBindings.inline(program).term());
        assertEquals(0, SharedRootBindings.estimatedArity(program), "the validator's lambdas are not reached");

        // The first value reads a free variable: nothing is peeled.
        var first = Program.plutusV3(let("#s1", Term.lam("x", Term.var(2)), Term.lam("datum", Term.var(2))));
        assertSame(first, SharedRootBindings.inline(first));
        // A delay that reaches past the binders before it ends the chain too: index 1 at its depth would be s1.
        var pastTheChain = Program.plutusV3(let("#s1", integer(1), let("#s2",
                Term.delay(Term.var(new NamedDeBruijn("free", 2))), Term.lam("datum", Term.var(2)))));
        assertEquals(let("#s2", Term.delay(Term.var(new NamedDeBruijn("free", 1))), Term.lam("datum", Term.var(2))),
                SharedRootBindings.inline(pastTheChain).term());
    }

    /**
     * The arity read without substituting is the arity of what substitution gives, round after round, on random closed
     * terms whose roots apply lambdas, variables and thunks to each other: the two are computed apart, and the first
     * is what a refused script shows.
     */
    @Test
    void theArityReadWithoutSubstitutingIsThatOfTheSubstitutedTerm() {
        var random = new Random(79);
        int peeled = 0;
        int again = 0;
        int refused = 0;
        for (int i = 0; i < 40_000; i++) {
            var program = Program.plutusV3(random(random, 0, 5, true));
            Program inlined;
            try {
                inlined = SharedRootBindings.inline(program);
            } catch (UnsupportedScriptException e) {
                refused++;
                continue;
            }
            assertEquals(ScriptAnalyzer.estimatedArity(inlined), SharedRootBindings.estimatedArity(program), program.term()::toString);
            if (inlined != program) peeled++;
            // A second round: one substitution leaves a binding at the root.
            if (inlined != program && !inlined.term().equals(once(program.term()))) again++;
        }
        assertTrue(peeled > 2_000 && again > 200, peeled + " peeled, " + again + " more than once, " + refused + " refused");
    }

    /**
     * The arity read without substituting counts the rounds that {@code inline} counts (Codex's case). Sixty-four functions
     * are bound, each calling the one before it, and the last is called: one round substitutes them all, the second peels
     * every call, and the first function's {@code \\a. a} is the script's one parameter. A round for each variable in a
     * function's place would stop at the bound and say none.
     */
    @Test
    void theArityWithoutSubstitutingCountsTheRoundsOfInline() {
        var program = Program.plutusV3(callChain(64, false));
        assertEquals(1, ScriptAnalyzer.estimatedArity(SharedRootBindings.inline(program)));
        assertEquals(1, SharedRootBindings.estimatedArity(program));
        // And where inline refuses the script, for the weight of a literal read 256 times, the disassembly says the same.
        var heavy = Program.plutusV3(let("#lit", Term.const_(Constant.byteString(new byte[4_096])), callChain(64, true)));
        assertThrows(UnsupportedScriptException.class, () -> SharedRootBindings.inline(heavy));
        assertTrue(UplcFlatEncoder.encodeProgram(heavy).length < 16_384);
        assertEquals(1, SharedRootBindings.estimatedArity(heavy));
        assertEquals(1, JulcDecompiler.decompile(heavy, DecompileOptions.disassembly()).stats().estimatedArity());
        assertEquals(1, JulcDecompiler.disassemble(hex(heavy)).stats().estimatedArity());
    }

    /**
     * {@code let f0 = \\x. \\a. a, f1 = \\x. f0 (), ... in f(n-1) ()}; with {@code literal}, which is bound around
     * them all, the last function also binds a thunk of a constructor of 256 reads of it, which nothing reads.
     */
    private static Term callChain(int functions, boolean literal) {
        Term unit = Term.const_(Constant.unit());
        Term body = Term.apply(Term.var(1), unit);
        for (int i = functions - 1; i >= 1; i--) {
            // Under its own x, the function before it is variable 2.
            Term call = Term.apply(Term.var(2), unit);
            if (i == functions - 1 && literal) {
                // The literal is bound outside every function: past x and the functions before this one.
                Term ignored = Term.delay(new Term.Constr(0, java.util.Collections.nCopies(256, Term.var(functions + 1))));
                call = Term.apply(Term.lam("ignored", Term.apply(Term.var(3), unit)), ignored);
            }
            body = let("#f" + i, Term.lam("x", call), body);
        }
        return let("#f0", Term.lam("x", Term.lam("a", Term.var(1))), body);
    }

    /**
     * A chain of aliases is read in time near linear in it (Codex's case): each alias reads a binder further out, and
     * following the scope a link at a time would take as many steps as the square of the chain.
     */
    @Test
    void aLongChainOfAliasesIsReadInNearLinearTime() {
        int aliases = 200_000;
        Term body = Term.lam("ctx", new Term.Constr(0, java.util.Collections.nCopies(256, Term.var(aliases + 2))));
        for (int i = aliases; i >= 1; i--) body = let("#a" + i, Term.var(i), body);
        var program = Program.plutusV3(let("#lit", Term.const_(Constant.byteString(new byte[4_096])), body));
        assertEquals(1, org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(20),
                () -> SharedRootBindings.estimatedArity(program)));
    }

    /** One round of {@link SharedRootBindings#inline}: what it gave before it peeled its result again, to count the rest. */
    private static Term once(Term term) {
        var values = new ArrayList<Term>();
        Term body = term;
        while (body instanceof Term.Apply(Term.Lam(_, var inner), var value) && SharedRootBindings.peels(value, values.size())) {
            values.add(value);
            body = inner;
        }
        var resolved = new ArrayList<Term>();
        for (Term value : values) resolved.add(SharedRootBindings.substituted(value, resolved));
        return SharedRootBindings.substituted(body, resolved);
    }

    /** A random closed term under {@code binders} binders; at the root, mostly applications. */
    private static Term random(Random random, int binders, int depth, boolean root) {
        int kind = depth == 0 ? random.nextInt(2) : root ? 2 + random.nextInt(3) : random.nextInt(6);
        return switch (kind) {
            case 0 -> binders == 0 ? integer(1) : Term.var(1 + random.nextInt(binders));
            case 1 -> integer(2);
            // At the root a binder is often applied: its value there is what a later round peels.
            case 2, 3 -> Term.apply(root && binders > 0 && random.nextBoolean() ? Term.var(1 + random.nextInt(binders))
                    : random(random, binders, depth - 1, root), random(random, binders, depth - 1, false));
            case 4 -> Term.lam("x", random(random, binders + 1, depth - 1, root && random.nextBoolean()));
            default -> Term.delay(random(random, binders, depth - 1, false));
        };
    }

    @Test
    void anArityReadThroughAPeeledLam() {
        // \datum. s where s = \ctx. ...: the validator's second lambda is the shared value's own.
        Term value = Term.lam("ctx", Term.var(1));
        var program = Program.plutusV3(let("#s1", integer(9), let("#s2", value, Term.lam("datum", Term.var(2)))));
        assertEquals(Term.lam("datum", value), SharedRootBindings.inline(program).term());
        assertEquals(2, SharedRootBindings.estimatedArity(program));
        assertEquals(ScriptAnalyzer.estimatedArity(SharedRootBindings.inline(program)),
                SharedRootBindings.estimatedArity(program));
    }

    /** A method whose loop and recursion each bind a fixpoint, so its script shares the Z combinator and builtins. */
    private static final String RECURSIVE = """
            import java.math.BigInteger;
            import org.julclang.core.types.JulcList;
            class Sums {
                static BigInteger sum(JulcList<BigInteger> xs, long n) {
                    if (n <= 0) return BigInteger.ZERO;
                    BigInteger acc = BigInteger.ZERO;
                    for (BigInteger x : xs) { acc = acc.add(x); }
                    return acc.add(sum(xs, n - 1));
                }
            }
            """;

    private static Program compile(Function<JulcCompiler, CompileResult> compile, boolean sharing) {
        var options = new CompilerOptions().setOptimizationLevel(OptimizationLevel.SAFE);
        if (!sharing) {
            options.disableOptimizationRule(SharedBindings.RULE);
            options.disableOptimizationRule(UplcOptimizer.SHARED_CLOSED_VALUES_RULE);
        }
        return compile.apply(new JulcCompiler(StdlibRegistry.defaultRegistry(), options)).program();
    }

    /** The issue #325 counter, a multi-validator that shares handler bindings and closed values at SAFE. */
    private static String plainCounter() throws IOException {
        return Files.readString(Path.of("..", "julc-compiler", "src", "test", "resources", "size", "PlainCounter.java.txt"));
    }

    private static String hex(Program program) {
        return HexFormat.of().formatHex(UplcFlatEncoder.encodeProgram(program));
    }

    @Test
    void aSerializedScriptIsReadAsItWasBeforeTheSharing() {
        var shared = compile(compiler -> compiler.compileMethod(RECURSIVE, "sum"), true);
        var unshared = compile(compiler -> compiler.compileMethod(RECURSIVE, "sum"), false);
        // Decoded from FLAT, every lambda has a fresh name, so the Z combinator is recognised by its indices alone.
        var decoded = ScriptLoader.fromHex(hex(shared));
        boolean sharesZ = false;
        for (Term term = decoded.term(); term instanceof Term.Apply(Term.Lam(var name, var body), var value); term = body) {
            sharesZ |= SharedRootBindings.isZ(value);
        }
        assertTrue(sharesZ, "the fixture shares the Z combinator");
        // Both forms bind the recursive helper. Normalize it on both sides of the byte comparison.
        var plain = SharedRootBindings.inline(unshared);
        assertArrayEquals(UplcFlatEncoder.encodeProgram(plain), UplcFlatEncoder.encodeProgram(SharedRootBindings.inline(decoded)));
        // One leading lambda, then a strict list decode before the second argument.
        assertEquals(1, ScriptAnalyzer.estimatedArity(plain));
        assertEquals(1, JulcDecompiler.disassemble(hex(shared)).stats().estimatedArity());
    }

    @Test
    void statisticsDescribeTheDeployedScriptAndTheArityTheValidatorTakes() throws IOException {
        String source = plainCounter();
        var shared = ScriptLoader.fromHex(hex(compile(compiler -> compiler.compile(source), true)));
        var stats = JulcDecompiler.disassemble(hex(shared)).stats();
        var deployed = ScriptAnalyzer.analyze(shared);
        assertEquals(deployed.withEstimatedArity(ScriptAnalyzer.estimatedArity(SharedRootBindings.inline(shared))), stats);
        assertEquals(deployed.totalNodes(), stats.totalNodes());
        assertEquals(deployed.maxDepth(), stats.maxDepth());
        assertTrue(stats.estimatedArity() > deployed.estimatedArity(), "the root bindings hide the validator's lambdas");
    }

    @Test
    void aSharingMultiValidatorHasTheArityOfTheProgramWithoutSharing() throws IOException {
        String source = plainCounter();
        var shared = compile(compiler -> compiler.compile(source), true);
        var unshared = compile(compiler -> compiler.compile(source), false);
        var stats = JulcDecompiler.disassemble(hex(shared)).stats();
        assertEquals(ScriptAnalyzer.estimatedArity(unshared), stats.estimatedArity());
        assertEquals(1, stats.estimatedArity(), "a multi-validator takes its script context");
    }

    /** A literal counts its bytes: a chain that copies a large one often is refused, though it has few nodes. */
    @Test
    void aChainThatCopiesALargeLiteralIsRefused() {
        Term term = Term.lam("p", Term.lam("datum", Term.lam("ctx", Term.apply(Term.var(4), Term.var(3)))));
        int k = 12;
        for (int i = k; i >= 2; i--) {
            term = let("#s" + i, Term.lam("x", Term.apply(Term.var(2), Term.apply(Term.var(2), Term.var(1)))), term);
        }
        var literal = Term.const_(Constant.byteString(new byte[4_000]));
        var program = Program.plutusV3(let("#s0", literal, let("#s1", Term.lam("x", Term.apply(Term.var(2), Term.var(1))), term)));
        // Each copy of the literal is a node; it is 4,000 bytes, and 2^11 copies of it are far past the bound.
        assertThrows(UnsupportedScriptException.class, () -> SharedRootBindings.inline(program));
        assertEquals(3, SharedRootBindings.estimatedArity(program));
    }

    /** The lifter recurses on depth: a chain of values each nested in the next is refused past the bound on depth. */
    @Test
    void aChainThatNestsTooDeeplyIsRefused() {
        int k = 400;
        Term term = Term.lam("p", Term.lam("datum", Term.lam("ctx", Term.var(4))));
        for (int i = k; i >= 1; i--) {
            // Each value: ten lambdas around the one before it.
            Term value = i == 1 ? Term.const_(Constant.unit()) : Term.var(10 + 1);
            for (int j = 0; j < 10; j++) value = Term.lam("y", value);
            term = let("#s" + i, value, term);
        }
        var program = Program.plutusV3(term);
        assertThrows(UnsupportedScriptException.class, () -> SharedRootBindings.inline(program));
        // A shorter chain is under it, and is substituted.
        int short_ = 20;
        Term small = Term.lam("p", Term.lam("datum", Term.lam("ctx", Term.var(4))));
        for (int i = short_; i >= 1; i--) {
            Term value = i == 1 ? Term.const_(Constant.unit()) : Term.var(10 + 1);
            for (int j = 0; j < 10; j++) value = Term.lam("y", value);
            small = let("#s" + i, value, small);
        }
        var inlined = SharedRootBindings.inline(Program.plutusV3(small));
        assertTrue(inlined.term() instanceof Term.Lam, inlined::toString);
    }
}

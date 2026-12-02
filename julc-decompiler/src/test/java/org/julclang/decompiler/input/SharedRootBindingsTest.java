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
import java.util.HexFormat;
import java.util.List;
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
        var options = new CompilerOptions().setOptimizationLevel(OptimizationLevel.PV11_SAFE);
        if (!sharing) {
            options.disableOptimizationRule(SharedBindings.RULE);
            options.disableOptimizationRule(UplcOptimizer.SHARED_CLOSED_VALUES_RULE);
        }
        return compile.apply(new JulcCompiler(StdlibRegistry.defaultRegistry(), options)).program();
    }

    /** The issue #325 counter, a multi-validator that shares handler bindings and closed values at PV11_SAFE. */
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
        assertArrayEquals(UplcFlatEncoder.encodeProgram(unshared), UplcFlatEncoder.encodeProgram(SharedRootBindings.inline(decoded)));
        assertEquals(ScriptAnalyzer.estimatedArity(unshared), JulcDecompiler.disassemble(hex(shared)).stats().estimatedArity());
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

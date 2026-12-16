package org.julclang.compiler.codegen;

import org.julclang.compiler.CompileResult;
import org.julclang.compiler.CompilerTarget;
import org.julclang.compiler.backend.BackendContract;
import org.julclang.compiler.backend.CompilerBackend;
import org.julclang.compiler.backend.FrontendProgram;
import org.julclang.compiler.backend.ValidatorProgram;
import org.julclang.compiler.pir.PirType;
import org.julclang.compiler.schema.ContractSchema;
import org.julclang.compiler.CompilerOptions;
import org.julclang.compiler.JulcCompiler;
import org.julclang.compiler.OptimizationLevel;
import org.julclang.compiler.pir.PirTerm;
import org.julclang.compiler.uplc.UplcOptimizer;
import org.julclang.compiler.uplc.compact.CompactPhase;
import org.julclang.core.Constant;
import org.julclang.core.Program;
import org.julclang.core.flat.UplcFlatEncoder;
import org.julclang.stdlib.StdlibRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ADR-079 M4a: I6's fork for D3. D3's form of a check is today's until M4b, so the fork's two candidates are equal and the
 * result is the one before it; a form that a test makes differ shows which candidate's results reach the caller.
 */
class BoundaryForkTest {

    private static final String VALIDATOR = """
            import java.math.BigInteger;
            import org.julclang.ledger.*;
            import org.julclang.stdlib.annotation.*;
            @SpendingValidator
            class Sample {
                record Datum(BigInteger low, BigInteger high) {}
                sealed interface Action permits Up, Down {}
                record Up(BigInteger by) implements Action {}
                record Down(BigInteger by) implements Action {}
                @Entrypoint
                static boolean validate(Datum datum, Action redeemer, ScriptContext ctx) {
                    return switch (redeemer) {
                        case Up u -> u.by().compareTo(datum.low()) >= 0;
                        case Down d -> d.by().compareTo(datum.high()) < 0;
                    };
                }
            }
            """;

    @AfterEach
    void noForm() {
        BoundaryForms.TEST_FORM.remove();
    }

    /** With D3's form today's, the fork asks for each check's form, and the result is what it was without the fork. */
    @Test
    void equalCandidatesGiveTheResultOfTheFirst() {
        var plain = compile(new ArrayList<>());
        var forms = new ArrayList<PirTerm>();
        BoundaryForms.TEST_FORM.set(form -> {
            forms.add(form);
            return form;
        });
        var lines = new ArrayList<String>();
        var forked = compile(lines);
        assertEquals(2, forms.size(), "the datum's and the redeemer's checks");
        assertArrayEquals(flat(plain), flat(forked));
        assertEquals(plain.optimizationReport(), forked.optimizationReport());
        assertEquals(plain.compactReport(), forked.compactReport());
        assertEquals(plain.diagnostics(), forked.diagnostics());
        assertEquals(compileLog(), lines, "each line once, as without the fork");
    }

    /** A D3 candidate that is smaller is the result, with its own report: nothing of the first reaches the caller. */
    @Test
    void aSmallerCandidateIsTheResultWithItsOwnReport() {
        // O16 and O17 off, so that what they share cannot differ between the candidates.
        var plain = compile(new ArrayList<>(), false);
        // Not a check at all: only a test can do this, to see the candidate win.
        BoundaryForms.TEST_FORM.set(form -> new PirTerm.Const(Constant.bool(true)));
        var lines = new ArrayList<String>();
        var forked = compile(lines, false);
        assertTrue(flat(forked).length < flat(plain).length);
        assertEquals(flat(forked).length, forked.compactReport().compact().flatBytes(), "the report is the candidate's");
        assertNotEquals(plain.compactReport(), forked.compactReport());
        assertEquals(compileLog(false).size(), lines.size(), "one candidate's log lines, not both");
    }

    /**
     * I5: the first's O17 selection is given to D3's candidate, which shares what of it still occurs, so a smaller candidate
     * is taken with O16 and O17 on (the guard on what they report is BoundaryForkSelectionTest's).
     */
    @Test
    void aSmallerCandidateIsTakenWithSharingOn() {
        var plain = compileWithoutD3(new ArrayList<>());
        BoundaryForms.TEST_FORM.set(form -> new PirTerm.Const(Constant.bool(true)));
        var forked = compile(new ArrayList<>());
        assertTrue(flat(forked).length < flat(plain).length, flat(forked).length + " against " + flat(plain).length);
        assertEquals(CompactPhase.BOUNDARY_FUNCTIONS_RULE, forked.compactReport().steps().getFirst().rule());
        assertEquals(flat(plain).length, forked.compactReport().withoutD3().flatBytes());
        // D11: D3's sites are the two checks it replaced, the datum's and the redeemer's, in program order.
        var sites = forked.compactReport().steps().getFirst().sites();
        assertEquals(2, sites.size(), sites::toString);
        assertTrue(sites.get(0) < sites.get(1), sites::toString);
        assertEquals(forked.compactReport().compact(), forked.compactReport().withD3());
    }

    /** A D3 candidate that is not smaller is not the result, and leaves nothing behind. */
    @Test
    void aLargerCandidateLeavesNothing() {
        var plainLines = new ArrayList<String>();
        var plain = compileWithoutD3(plainLines);
        UnaryOperator<PirTerm> larger = form -> new PirTerm.Trace(
                new PirTerm.Const(Constant.string("a message that only makes the candidate larger ".repeat(20))), form);
        BoundaryForms.TEST_FORM.set(larger);
        var lines = new ArrayList<String>();
        var forked = compile(lines);
        assertArrayEquals(flat(plain), flat(forked));
        // D11: the candidate compared is reported by its size, and nothing else of it is.
        var withD3 = forked.compactReport().withD3();
        assertTrue(withD3 != null && withD3.flatBytes() > flat(plain).length, () -> String.valueOf(withD3));
        assertEquals(plain.compactReport().withD3Compared(withD3), forked.compactReport());
        assertEquals(plain.optimizationReport(), forked.optimizationReport());
        assertEquals(plainLines, lines);
    }

    /** The generic backend's routes fork too: a frontend's program and a validator program, whose roots are checked. */
    @Test
    void theGenericBackendsRoutesFork() {
        var backend = new CompilerBackend();
        var options = new CompilerOptions().setOptimizationLevel(OptimizationLevel.PV11_COMPACT);
        var plainSpend = flat(backend.compile(spend(), options).program());
        var plainValidator = flat(backend.compile(mint(), options).backend().program());
        var asked = new int[1];
        BoundaryForms.TEST_FORM.set(form -> {
            asked[0]++;
            return form;
        });
        assertArrayEquals(plainSpend, flat(backend.compile(spend(), options).program()));
        int spendChecks = asked[0];
        assertArrayEquals(plainValidator, flat(backend.compile(mint(), options).backend().program()));
        assertEquals(2, spendChecks, "the datum's and the redeemer's");
        assertEquals(3, asked[0], "and the minting redeemer's");
    }

    private static final PirType INT = new PirType.IntegerType();
    private static final PirType DATA = new PirType.DataType();
    private static final PirType BOOL = new PirType.BoolType();

    private static FrontendProgram spend() {
        var term = new PirTerm.Lam("datum", INT, new PirTerm.Lam("redeemer", INT, new PirTerm.Lam("context", DATA,
                new PirTerm.Const(Constant.bool(true)))));
        var type = new PirType.FunType(INT, new PirType.FunType(INT, new PirType.FunType(DATA, BOOL)));
        return new FrontendProgram(term, type, CompilerTarget.PLUTUS_V3_PV11,
                new FrontendProgram.Entrypoint("example", FrontendProgram.Purpose.SPEND, "julc-strict-v1"), Map.of());
    }

    private static ValidatorProgram mint() {
        var handler = new PirTerm.Lam("redeemer", INT, new PirTerm.Lam("context", DATA, new PirTerm.Const(Constant.bool(true))));
        return new ValidatorProgram(BackendContract.REVISION_2, Set.of(), "test.fork", CompilerTarget.PLUTUS_V3_PV11,
                BackendContract.STRICT_BOUNDARY_V1, Map.of(), List.of(), new LinkedHashMap<>(), List.of(), List.of(ValidatorProgram.Handler.of(
                ContractSchema.Purpose.MINT, "handler", handler, new PirType.FunType(INT, new PirType.FunType(DATA, BOOL)))));
    }

    private static final String TWO_RECORDS = """
            import java.math.BigInteger;
            import org.julclang.ledger.*;
            import org.julclang.stdlib.annotation.*;
            @SpendingValidator
            class Sample {
                record Datum(BigInteger low, BigInteger high) {}
                record Redeemer(BigInteger value) {}
                @Entrypoint
                static boolean validate(Datum datum, Redeemer redeemer, ScriptContext ctx) {
                    return redeemer.value().compareTo(datum.low()) >= 0 && redeemer.value().compareTo(datum.high()) < 0;
                }
            }
            """;

    /**
     * A validator with two record roots: the redeemer's transform rebuilds the body around the datum's check, and keeps the
     * check the same object, so the fork finds both and its candidate can win (Codex's review of M4a).
     */
    @Test
    void twoRecordRootsKeepTheirCandidate() {
        var options = new CompilerOptions().setOptimizationLevel(OptimizationLevel.PV11_COMPACT)
                .disableOptimizationRule(SharedBindings.RULE).disableOptimizationRule(UplcOptimizer.SHARED_CLOSED_VALUES_RULE);
        var plain = new JulcCompiler(StdlibRegistry.defaultRegistry(), new CompilerOptions().setOptimizationLevel(OptimizationLevel.PV11_COMPACT)
                .disableOptimizationRule(SharedBindings.RULE).disableOptimizationRule(UplcOptimizer.SHARED_CLOSED_VALUES_RULE)
                .disableOptimizationRule(CompactPhase.BOUNDARY_FUNCTIONS_RULE)).compile(TWO_RECORDS);
        var asked = new int[1];
        BoundaryForms.TEST_FORM.set(form -> {
            asked[0]++;
            return new PirTerm.Const(Constant.bool(true));
        });
        var forked = new JulcCompiler(StdlibRegistry.defaultRegistry(), options).compile(TWO_RECORDS);
        assertEquals(2, asked[0]);
        assertTrue(flat(forked).length < flat(plain).length);
        assertEquals(flat(forked).length, forked.compactReport().compact().flatBytes());
        assertEquals(flat(plain).length, forked.compactReport().withoutD3().flatBytes(), "the size without D3 is the first's");
    }

    /** A form that reads what the check it replaces does not is refused, whatever binds that name in the program. */
    @Test
    void aFormReadsOnlyWhatItsCheckReads() {
        // A form that reads what its check does not is no form of that check: there is then no D3 candidate, and the
        // compilation is the one without it, not a failure (Codex CX-R55).
        var plain = compileWithoutD3(new ArrayList<>());
        BoundaryForms.TEST_FORM.set(form -> new PirTerm.Var("datum", new PirType.BoolType()));
        var forked = compile(new ArrayList<>());
        assertArrayEquals(flat(plain), flat(forked));
        assertEquals(plain.compactReport(), forked.compactReport());
    }

    /**
     * A form that binds a name the compiler did not invent is an error of D3's own, and fails the compilation rather than
     * falling back to the candidate without D3 (Codex, review of the CX-R55 fix; ADR-079: an error while building a
     * candidate is an error of the compilation).
     */
    @Test
    void aFormThatBindsAPlainNameFailsTheCompilation() {
        BoundaryForms.TEST_FORM.set(form -> new PirTerm.Let("accidental", new PirTerm.Const(Constant.unit()), form));
        var thrown = assertThrows(RuntimeException.class, () -> compile(new ArrayList<>()));
        String message = thrown.getMessage() + " / " + (thrown.getCause() == null ? "" : thrown.getCause().getMessage());
        assertTrue(message.contains("binds a name the compiler did not invent"), thrown.getClass() + ": " + message);
    }

    /** D3's rule off, and the routes that build no root's check, do not fork. */
    @Test
    void theRuleOffAndOtherRoutesDoNotFork() {
        var asked = new int[1];
        BoundaryForms.TEST_FORM.set(form -> {
            asked[0]++;
            return form;
        });
        new JulcCompiler(StdlibRegistry.defaultRegistry(), new CompilerOptions().setOptimizationLevel(OptimizationLevel.PV11_COMPACT)
                .disableOptimizationRule(CompactPhase.BOUNDARY_FUNCTIONS_RULE)).compile(VALIDATOR);
        new JulcCompiler(StdlibRegistry.defaultRegistry(), new CompilerOptions().setOptimizationLevel(OptimizationLevel.PV11_COMPACT))
                .compileMethod("import java.math.BigInteger; class M { static BigInteger twice(BigInteger x) { return x.add(x); } }", "twice");
        assertEquals(0, asked[0]);
    }

    /** Below the compact level, and in a source-map build, there is no fork. */
    @Test
    void thereIsNoForkWhereTheRulesDoNotApply() {
        var asked = new int[1];
        BoundaryForms.TEST_FORM.set(form -> {
            asked[0]++;
            return form;
        });
        new JulcCompiler(StdlibRegistry.defaultRegistry(), new CompilerOptions().setOptimizationLevel(OptimizationLevel.PV11_SAFE))
                .compile(VALIDATOR);
        new JulcCompiler(StdlibRegistry.defaultRegistry(), new CompilerOptions().setOptimizationLevel(OptimizationLevel.PV11_COMPACT)
                .setSourceMapEnabled(true)).compile(VALIDATOR);
        assertEquals(0, asked[0]);
    }

    private static List<String> compileLog() {
        return compileLog(true);
    }

    private static List<String> compileLog(boolean sharing) {
        var lines = new ArrayList<String>();
        var saved = BoundaryForms.TEST_FORM.get();
        BoundaryForms.TEST_FORM.remove();
        compile(lines, sharing);
        if (saved != null) BoundaryForms.TEST_FORM.set(saved);
        return lines;
    }

    private static CompileResult compile(List<String> lines) {
        return compile(lines, true);
    }

    private static CompileResult compile(List<String> lines, boolean sharing) {
        var options = new CompilerOptions().setOptimizationLevel(OptimizationLevel.PV11_COMPACT).setVerbose(true).setLogger(lines::add);
        if (!sharing) options.disableOptimizationRule(SharedBindings.RULE).disableOptimizationRule(UplcOptimizer.SHARED_CLOSED_VALUES_RULE);
        var result = new JulcCompiler(StdlibRegistry.defaultRegistry(), options).compile(VALIDATOR);
        assertTrue(!result.hasErrors(), result.diagnostics()::toString);
        return result;
    }

    /** The validator with D3's rule off: no fork, the first candidate's result. */
    private static CompileResult compileWithoutD3(List<String> lines) {
        var options = new CompilerOptions().setOptimizationLevel(OptimizationLevel.PV11_COMPACT).setVerbose(true).setLogger(lines::add)
                .disableOptimizationRule(CompactPhase.BOUNDARY_FUNCTIONS_RULE);
        var result = new JulcCompiler(StdlibRegistry.defaultRegistry(), options).compile(VALIDATOR);
        assertTrue(!result.hasErrors(), result.diagnostics()::toString);
        return result;
    }

    private static byte[] flat(CompileResult result) {
        return flat(result.program());
    }

    private static byte[] flat(Program program) {
        return UplcFlatEncoder.encodeProgram(program);
    }
}

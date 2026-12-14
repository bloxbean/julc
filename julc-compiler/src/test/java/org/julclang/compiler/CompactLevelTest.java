package org.julclang.compiler;

import org.julclang.compiler.backend.BackendContract;
import org.julclang.compiler.backend.BoundaryPrograms;
import org.julclang.compiler.backend.CompilerBackend;
import org.julclang.compiler.backend.FrontendProgram;
import org.julclang.compiler.backend.FunctionProgram;
import org.julclang.compiler.backend.ValidatorProgram;
import org.julclang.compiler.error.CompilerDiagnostic;
import org.julclang.compiler.frontend.javac.JavacCompilation;
import org.julclang.compiler.frontend.javac.JavacFrontend;
import org.julclang.compiler.pir.PirTerm;
import org.julclang.compiler.pir.PirType;
import org.julclang.compiler.pir.StdlibLookup;
import org.julclang.compiler.pir.ValueConversionSharingPass;
import org.julclang.compiler.schema.ContractSchema;
import org.julclang.compiler.uplc.compact.CompactPhase;
import org.julclang.core.Constant;
import org.julclang.core.Program;
import org.julclang.core.Term;
import org.julclang.core.flat.UplcFlatEncoder;
import org.julclang.stdlib.StdlibRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.StringJoiner;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ADR-079 D1, D11, I6 and I7: the opt-in level, its two results, and that with no rule it is {@code PV11_SAFE}. */
class CompactLevelTest {

    private static final String VALIDATOR = """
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
    private static final String METHOD = """
            import java.math.BigInteger;
            class M {
                static BigInteger twice(BigInteger x) { return x.add(x); }
            }
            """;

    private static final PirType INT = new PirType.IntegerType();
    private static final PirType BOOL = new PirType.BoolType();
    private static final PirType DATA = new PirType.DataType();

    // --- D1: the level ---

    @Test
    void theLevelIsOptInAndHasAnExactPreviewIdentifier() {
        assertEquals(OptimizationLevel.PV11_COMPACT, OptimizationLevel.forProfileId("pv11-compact-preview1"));
        assertEquals(OptimizationLevel.PV11_SAFE, OptimizationLevel.DEFAULT);
        assertEquals(List.of("none", "baseline", "pv11-safe", "pv11-costed", "pv11-compact-preview1"),
                OptimizationLevel.supportedProfileIds());
        for (var near : List.of("pv11-compact", "pv11-compact-preview", "PV11_COMPACT", "pv11-compact-preview2")) {
            assertEquals("JULC0039", assertThrows(CompilerException.class, () -> OptimizationLevel.forProfileId(near))
                    .diagnostics().getFirst().code());
        }
        var level = OptimizationLevel.PV11_COMPACT;
        assertTrue(level.pv11CompactRulesEnabled() && level.pv11SafeRulesEnabled() && level.baselineOptimizerEnabled());
        assertFalse(level.pv11CostedRulesEnabled(), "O9 is not one of its rules");
        for (var historical : HistoricalLevels.LEVELS) assertFalse(historical.pv11CompactRulesEnabled(), historical.name());
        assertEquals(Set.of(OptimizationLevel.values()).size(), HistoricalLevels.LEVELS.size() + 1);
    }

    @Test
    void itsRulesAreSwitchedAtThisLevelOnly() {
        for (var rule : CompactPhase.LEVEL_RULES) {
            CompilationContext.resolve(options(OptimizationLevel.PV11_COMPACT).disableOptimizationRule(rule));
            for (var level : HistoricalLevels.LEVELS) {
                var error = assertThrows(CompilerException.class,
                        () -> CompilationContext.resolve(options(level).disableOptimizationRule(rule)));
                assertEquals("JULC0043", error.diagnostics().getFirst().code(), level + " " + rule);
            }
        }
        assertEquals("JULC0043", assertThrows(CompilerException.class, () -> CompilationContext.resolve(
                options(OptimizationLevel.PV11_COMPACT).disableOptimizationRule("pv11.o99.unknown"))).diagnostics().getFirst().code());
    }

    /** I7, D1: with its rules off, the level gives PV11_SAFE's bytes, report, diagnostics and source map. */
    @Test
    void withNoRuleTheLevelIsPv11Safe() {
        for (var entry : Adr060Corpus.entries()) {
            for (boolean maps : List.of(false, true)) {
                var safe = compile(entry, OptimizationLevel.PV11_SAFE, maps);
                var off = compile(entry, OptimizationLevel.PV11_COMPACT, maps);
                var label = entry.id() + " maps " + maps;
                assertArrayEquals(flat(safe.program()), flat(off.program()), label);
                assertEquals(safe.optimizationReport().appliedRules(), off.optimizationReport().appliedRules(), label);
                assertEquals(OptimizationLevel.PV11_COMPACT, off.optimizationReport().level(), label);
                assertEquals(safe.diagnostics(), off.diagnostics(), label);
                assertEquals(safe.params(), off.params(), label);
                assertNull(safe.compactReport(), label);
                assertEquals(maps, off.compactReport() == null, label);
                if (maps) assertEquals(safe.sourceMap().toIndexed(safe.program().term()),
                        off.sourceMap().toIndexed(off.program().term()), label);
                else assertEquals(flat(safe.program()).length, off.compactReport().safe().flatBytes(), label);
            }
        }
    }

    /** I6: a source-map build is PV11_SAFE's whole, with every rule on. */
    @Test
    void aSourceMapBuildIsPv11Safes() {
        for (var entry : Adr060Corpus.entries()) {
            var safe = compile(entry, options(OptimizationLevel.PV11_SAFE).setSourceMapEnabled(true));
            var compact = compile(entry, options(OptimizationLevel.PV11_COMPACT).setSourceMapEnabled(true));
            assertArrayEquals(flat(safe.program()), flat(compact.program()), entry.id());
            assertEquals(safe.sourceMap().toIndexed(safe.program().term()),
                    compact.sourceMap().toIndexed(compact.program().term()), entry.id());
            assertNull(compact.compactReport(), entry.id());
        }
    }

    /** The debug metadata's program and positions are PV11_SAFE's; only the recorded level names the option. */
    @Test
    void aDebugBuildIsPv11Safes() {
        var safe = compiler(options(OptimizationLevel.PV11_SAFE).setSourceMapEnabled(true)).compileForDebug(VALIDATOR);
        var compact = compiler(options(OptimizationLevel.PV11_COMPACT).setSourceMapEnabled(true)).compileForDebug(VALIDATOR);
        assertEquals(safe.compileResult().program(), compact.compileResult().program());
        assertNull(compact.compileResult().compactReport());
    }

    @Test
    void theResultIsDeterministicAndNeverLarger() {
        for (var entry : Adr060Corpus.entries()) {
            var one = compile(entry, options(OptimizationLevel.PV11_COMPACT));
            var other = compile(entry, options(OptimizationLevel.PV11_COMPACT));
            assertArrayEquals(flat(one.program()), flat(other.program()), entry.id());
            assertEquals(one.compactReport(), other.compactReport(), entry.id());
            var report = one.compactReport();
            int size = flat(one.program()).length;
            assertTrue(size <= report.safe().flatBytes(), entry.id());
            assertEquals(report.emitted() == CompactReport.Emitted.COMPACT ? report.compact().flatBytes()
                    : report.safe().flatBytes(), size, entry.id());
        }
    }

    // --- I6: every public route ---

    /** How a route's result is chosen at the level. */
    private enum Route {
        /** A validator: I6's fork for D3 in the backend, then the choice of the compact phase. */
        FORK,
        /** Two programs, in the backend, with no datum or redeemer to fork on. */
        CHOICE,
        /** Source maps or debugging: PV11_SAFE's program, with no compact report. */
        SAFE_ONLY,
        /** Its PV11_SAFE result does not come from the optimizer, so it has none of this level either. */
        EXEMPT,
        /** Compiles nothing to UPLC. */
        NONE
    }

    /**
     * Every public method, by signature, of the three classes that producers compile through; one with a new signature,
     * an overload included, must be classified (ADR-079 M4a). What is below them ({@code JavacCompilation},
     * {@code ValidatorAssembly} and {@code PirBackend}, which chooses) is the compiler's own.
     */
    private static final Map<String, Route> ROUTES = new LinkedHashMap<>();

    static {
        for (var route : List.of("compile(File)", "compile(Path)", "compile(Path, List)", "compile(String)", "compile(String, List)",
                "compileContract(Path)", "compileContract(Path, List)", "compileContract(String)", "compileContract(String, List)",
                "compileContractWithDetails(String)", "compileContractWithDetails(String, List)", "compileWithDetails(String)",
                "compileWithDetails(String, List)", "compileWithSiblings(Path)")) {
            ROUTES.put("JulcCompiler." + route, Route.FORK);
        }
        ROUTES.put("JulcCompiler.compileForDebug(String)", Route.SAFE_ONLY);
        ROUTES.put("JulcCompiler.compileForDebug(String, List)", Route.SAFE_ONLY);
        ROUTES.put("JulcCompiler.compileMethod(String, String)", Route.CHOICE);
        ROUTES.put("JulcCompiler.compileMethod(String, String, List)", Route.CHOICE);
        ROUTES.put("JulcCompiler.compilePirToProgram(PirTerm)", Route.EXEMPT);
        ROUTES.put("JulcCompiler.subsetDiagnostics(String, List)", Route.NONE);
        ROUTES.put("CompilerBackend.compile(FrontendProgram, CompilerOptions)", Route.FORK);
        ROUTES.put("CompilerBackend.compile(ValidatorProgram, CompilerOptions)", Route.FORK);
        ROUTES.put("CompilerBackend.compile(FunctionProgram, CompilerOptions)", Route.CHOICE);
        ROUTES.put("CompilerBackend.capabilities(CompilerOptions)", Route.NONE);
        ROUTES.put("BoundaryPrograms.check(PirType, Map, CompilerOptions)", Route.CHOICE);
    }

    private static String signature(Class<?> type, Method method) {
        var parameters = new StringJoiner(", ", "(", ")");
        for (var parameter : method.getParameterTypes()) parameters.add(parameter.getSimpleName());
        return type.getSimpleName() + "." + method.getName() + parameters;
    }

    @Test
    void everyPublicRouteIsClassified() {
        var found = new TreeSet<String>();
        for (var type : List.of(JulcCompiler.class, CompilerBackend.class, BoundaryPrograms.class)) {
            for (Method method : type.getDeclaredMethods()) {
                if (Modifier.isPublic(method.getModifiers()) && !method.isSynthetic()) found.add(signature(type, method));
            }
        }
        assertEquals(new TreeSet<>(ROUTES.keySet()), found);
    }

    @Test
    void everyRouteChooses(@TempDir Path dir) throws Exception {
        Path file = Files.writeString(dir.resolve("Sample.java"), VALIDATOR);
        var compiler = compiler(options(OptimizationLevel.PV11_COMPACT));
        var results = new LinkedHashMap<String, CompileResult>();
        results.put("compile", compiler.compile(VALIDATOR));
        results.put("compile+libs", compiler.compile(VALIDATOR, List.of()));
        results.put("compile path", compiler.compile(file));
        results.put("compile path+libs", compiler.compile(file, List.of()));
        results.put("compile file", compiler.compile(file.toFile()));
        results.put("compileWithSiblings", compiler.compileWithSiblings(file));
        results.put("compileWithDetails", compiler.compileWithDetails(VALIDATOR));
        results.put("compileWithDetails+libs", compiler.compileWithDetails(VALIDATOR, List.of()));
        results.put("compileContract", compiler.compileContract(VALIDATOR).compileResult());
        results.put("compileContract+libs", compiler.compileContract(VALIDATOR, List.of()).compileResult());
        results.put("compileContract path", compiler.compileContract(file).compileResult());
        results.put("compileContractWithDetails", compiler.compileContractWithDetails(VALIDATOR).compileResult());
        var bytes = flat(compiler.compile(VALIDATOR).program());
        results.forEach((route, result) -> {
            assertNotNull(result.compactReport(), route);
            assertNull(result.compactReport().ineligible(), route);
            assertArrayEquals(bytes, flat(result.program()), route);
            if (result.uplcTerm() != null) assertEquals(result.program().term(), result.uplcTerm(), route);
        });
        assertNotNull(compiler.compileMethod(METHOD, "twice").compactReport());

        var backend = new CompilerBackend();
        assertNotNull(backend.compile(function(), options(OptimizationLevel.PV11_COMPACT)).compactReport());
        for (var purpose : FrontendProgram.Purpose.values()) {
            assertNotNull(backend.compile(frontend(purpose), options(OptimizationLevel.PV11_COMPACT)).compactReport(), purpose.name());
            assertNull(backend.compile(frontend(purpose), options(OptimizationLevel.PV11_SAFE)).compactReport(), purpose.name());
        }
        var validator = backend.compile(validator(), options(OptimizationLevel.PV11_COMPACT));
        assertNotNull(validator.backend().compactReport());
        assertNull(backend.compile(validator(), options(OptimizationLevel.PV11_SAFE)).backend().compactReport());
        assertNotNull(BoundaryPrograms.check(INT, Map.of(), options(OptimizationLevel.PV11_COMPACT)));
    }

    /** The exempt route gives what it gives at PV11_SAFE, rules on. */
    @Test
    void compilingPirDirectlyIsExempt() {
        PirTerm term = new PirTerm.Let("x", new PirTerm.Lam("y", INT, new PirTerm.Var("y", INT)),
                new PirTerm.App(new PirTerm.Var("x", INT), new PirTerm.Const(Constant.integer(1))));
        assertEquals(compiler(options(OptimizationLevel.PV11_SAFE)).compilePirToProgram(term),
                compiler(options(OptimizationLevel.PV11_COMPACT)).compilePirToProgram(term));
    }

    /** With no rule, the generic backend's routes give PV11_SAFE's bytes too. */
    @Test
    void theGenericBackendWithNoRuleIsPv11Safe() {
        var backend = new CompilerBackend();
        for (var purpose : FrontendProgram.Purpose.values()) {
            assertArrayEquals(flat(backend.compile(frontend(purpose), options(OptimizationLevel.PV11_SAFE)).program()),
                    flat(backend.compile(frontend(purpose), off()).program()), purpose.name());
        }
        assertArrayEquals(flat(backend.compile(validator(), options(OptimizationLevel.PV11_SAFE)).program()),
                flat(backend.compile(validator(), off()).program()));
        assertArrayEquals(flat(backend.compile(function(), options(OptimizationLevel.PV11_SAFE)).program()),
                flat(backend.compile(function(), off()).program()));
        assertArrayEquals(flat(BoundaryPrograms.check(INT, Map.of(), options(OptimizationLevel.PV11_SAFE))),
                flat(BoundaryPrograms.check(INT, Map.of(), off())));
    }

    // --- I6: one compilation, and what it returns ---

    /** A caller's own context holds after a compilation what it holds at every other level, rejected or not. */
    @Test
    void theCallersContextIsFilledAsAtAnyLevel() {
        for (var source : List.of(VALIDATOR, VALIDATOR.replace("redeemer.value()", "redeemer.missing()"))) {
            var contexts = new ArrayList<CompilationContext>();
            for (var options : List.of(options(OptimizationLevel.PV11_SAFE), off())) {
                var context = CompilationContext.resolve(options);
                context.recordOptimizationRule("recorded.before");
                try {
                    JavacCompilation.validator(JavacFrontend.Unit.of(source), List.of(), StdlibRegistry.defaultRegistry(), context, false);
                } catch (CompilerException rejected) {
                    assertFalse(source.equals(VALIDATOR), rejected.getMessage());
                }
                contexts.add(context);
            }
            assertEquals(contexts.get(0).diagnostics(), contexts.get(1).diagnostics());
            assertEquals(contexts.get(0).optimizationReport().appliedRules(), contexts.get(1).optimizationReport().appliedRules());
            assertEquals("recorded.before", contexts.get(1).optimizationReport().appliedRules().getFirst());
            assertEquals(contexts.get(0).javacProvenance().outcome(), contexts.get(1).javacProvenance().outcome());
            assertEquals(source.equals(VALIDATOR), contexts.get(1).compactReport() != null);
        }
    }

    /**
     * A caller's lookup runs as often as at PV11_SAFE, on the caller's context: whatever it counts, logs, throws, sets or
     * remembers, both of the results that I6 compares are of the one lowering it took part in.
     */
    @Test
    void aLookupIsAskedOnce() {
        for (var level : List.of(OptimizationLevel.PV11_SAFE, OptimizationLevel.PV11_COMPACT)) {
            var asked = new ArrayList<CompilationContext>();
            StdlibLookup standard = StdlibRegistry.defaultRegistry();
            StdlibLookup curious = new StdlibLookup() {
                @Override
                public Optional<PirTerm> lookup(String type, String method, List<PirTerm> args) {
                    return standard.lookup(type, method, args);
                }

                @Override
                public Optional<PirTerm> lookup(String type, String method, List<PirTerm> args, List<PirType> types) {
                    return standard.lookup(type, method, args, types);
                }

                @Override
                public Optional<PirTerm> lookup(CompilationContext context, String type, String method, List<PirTerm> args,
                                                List<PirType> types) {
                    asked.add(context);
                    // A different term each time: fails, and is longer, the first time, and is accepted the second.
                    return Optional.of(asked.size() > 1 ? new PirTerm.Const(Constant.integer(1)) : new PirTerm.Trace(
                            new PirTerm.Const(Constant.string("asked for the first time")), new PirTerm.Const(Constant.integer(0))));
                }
            };
            var source = """
                    import org.julclang.ledger.*;
                    import org.julclang.stdlib.Builtins;
                    import org.julclang.stdlib.annotation.*;
                    @MintingValidator
                    class Curious {
                        @Entrypoint
                        static boolean validate(byte[] redeemer, ScriptContext ctx) {
                            return Builtins.lengthOfByteString(redeemer) == 1;
                        }
                    }
                    """;
            var context = CompilationContext.resolve(options(level));
            var result = JavacCompilation.validator(JavacFrontend.Unit.of(source), List.of(), curious, context, false);
            assertEquals(1, asked.size(), level.name());
            assertSame(context, asked.getFirst());
            assertTrue(result.program().term().toString().contains("asked for the first time"), level.name());
        }
    }

    /** Each compilation says everything once. */
    @Test
    void aVerboseCompilationLogsWhatPv11SafeLogs() {
        assertEquals(log(OptimizationLevel.PV11_SAFE).stream().filter(line -> !line.contains("Optimization level")).toList(),
                log(OptimizationLevel.PV11_COMPACT).stream().filter(line -> !line.contains("Optimization level")).toList());
    }

    /** The phase does nothing for a caller whose level has no rules, and nothing in a source-map build. */
    @Test
    void thePhaseAsksWhetherItsRulesApply() {
        var program = Program.plutusV3(Term.force(Term.delay(Term.const_(Constant.unit()))));
        for (var options : List.of(options(OptimizationLevel.PV11_SAFE), options(OptimizationLevel.NONE),
                options(OptimizationLevel.PV11_COMPACT).setSourceMapEnabled(true))) {
            var context = CompilationContext.resolve(options);
            assertSame(program, CompactPhase.run(program, context));
            assertNull(context.compactReport());
        }
    }

    private static List<String> log(OptimizationLevel level) {
        var lines = new ArrayList<String>();
        compiler(CompactPhase.LEVEL_RULES.stream().reduce(options(level), (options, rule) -> level.pv11CompactRulesEnabled()
                ? options.disableOptimizationRule(rule) : options, (a, b) -> a).setVerbose(true).setLogger(lines::add)).compile(VALIDATOR);
        return lines;
    }

    /** The phase runs on what PirBackend made, and its report has one step per rule walk that changed the program. */
    @Test
    void aReportSumsUpWhatItsStepsSay() {
        for (var entry : Adr060Corpus.entries()) {
            var report = compile(entry, options(OptimizationLevel.PV11_COMPACT)).compactReport();
            // D3 is a lowering, chosen by I6's fork, not a walk of the program: its step comes first, its sites the checks it
            // replaced in the PIR program, and the report then has the size without it and its own (D11).
            boolean d3 = !report.steps().isEmpty() && report.steps().getFirst().rule().equals(CompactPhase.BOUNDARY_FUNCTIONS_RULE);
            assertEquals(d3, report.withoutD3() != null, entry.id());
            if (d3) assertEquals(report.compact(), report.withD3(), entry.id());
            if (!d3 && report.withD3() != null) assertTrue(report.withD3().flatBytes() >= Math.min(report.safe().flatBytes(),
                    report.compact().flatBytes()), entry.id() + ": a D3 candidate that lost was not smaller");
            for (var step : report.steps()) {
                assertTrue(CompactPhase.LEVEL_RULES.contains(step.rule()), step.rule());
                if (step.rule().equals(CompactPhase.BOUNDARY_FUNCTIONS_RULE)) {
                    assertTrue(d3 && step == report.steps().getFirst() && !step.sites().isEmpty(), entry.id() + " " + step);
                    assertEquals(step.sites().stream().sorted().distinct().toList(), step.sites(), entry.id() + " " + step);
                    continue;
                }
                assertFalse(step.sites().isEmpty(), entry.id() + " " + step);
                assertEquals(step.sites().stream().sorted().toList(), step.sites(), entry.id() + " " + step);
            }
            if (report.steps().isEmpty()) assertEquals(report.safe(), report.compact(), entry.id());
            else assertEquals(report.steps().getLast().flatBytes(), report.compact().flatBytes(), entry.id());
        }
    }

    // --- Programs ---

    private static CompilerOptions options(OptimizationLevel level) {
        return new CompilerOptions().setOptimizationLevel(level);
    }

    /** The compact level with each of its rules disabled. */
    private static CompilerOptions off() {
        var options = options(OptimizationLevel.PV11_COMPACT);
        CompactPhase.LEVEL_RULES.forEach(options::disableOptimizationRule);
        return options;
    }

    private static JulcCompiler compiler(CompilerOptions options) {
        return new JulcCompiler(StdlibRegistry.defaultRegistry(), options);
    }

    private static CompileResult compile(Adr060Corpus.Entry entry, OptimizationLevel level, boolean maps) {
        var options = level.pv11CompactRulesEnabled() ? off() : options(level);
        return compile(entry, options.setSourceMapEnabled(maps));
    }

    private static CompileResult compile(Adr060Corpus.Entry entry, CompilerOptions options) {
        var compiler = compiler(options);
        return entry.validator() ? compiler.compile(entry.source()) : compiler.compileMethod(entry.source(), entry.method());
    }

    private static byte[] flat(Program program) {
        return UplcFlatEncoder.encodeProgram(program);
    }

    private static PirTerm yes() {
        return new PirTerm.Const(Constant.bool(true));
    }

    private static FrontendProgram frontend(FrontendProgram.Purpose purpose) {
        var handler = new PirTerm.Lam("redeemer", INT, new PirTerm.Lam("context", DATA, yes()));
        PirType type = new PirType.FunType(INT, new PirType.FunType(DATA, BOOL));
        PirTerm term = handler;
        if (purpose == FrontendProgram.Purpose.SPEND) {
            term = new PirTerm.Lam("datum", INT, handler);
            type = new PirType.FunType(INT, type);
        } else if (purpose == FrontendProgram.Purpose.FUNCTION) {
            term = new PirTerm.Const(Constant.integer(1));
            type = INT;
        }
        return new FrontendProgram(term, type, CompilerTarget.PLUTUS_V3_PV11,
                new FrontendProgram.Entrypoint("example", purpose, "julc-strict-v1"), Map.of());
    }

    private static FunctionProgram function() {
        return new FunctionProgram(BackendContract.REVISION_2, Set.of(), CompilerTarget.PLUTUS_V3_PV11, Map.of(), List.of(),
                new LinkedHashMap<>(), "example", new PirTerm.Const(Constant.integer(1)), INT);
    }

    private static ValidatorProgram validator() {
        var handler = new PirTerm.Lam("redeemer", INT, new PirTerm.Lam("context", DATA, yes()));
        return new ValidatorProgram(BackendContract.REVISION_2, Set.of(), "test.compact", CompilerTarget.PLUTUS_V3_PV11,
                BackendContract.STRICT_BOUNDARY_V1, Map.of(), List.of(), new LinkedHashMap<>(), List.of(), List.of(ValidatorProgram.Handler.of(
                ContractSchema.Purpose.MINT, "handler", handler,
                new PirType.FunType(INT, new PirType.FunType(DATA, BOOL)))));
    }
}

package org.julclang.decompiler;

import org.julclang.core.Program;
import org.julclang.core.text.UplcPrinter;
import org.julclang.decompiler.codegen.JavaCodeGenerator;
import org.julclang.decompiler.hir.HirTerm;
import org.julclang.decompiler.input.ScriptAnalyzer;
import org.julclang.decompiler.input.SharedRootBindings;
import org.julclang.decompiler.input.ScriptLoader;
import org.julclang.decompiler.input.UnsupportedScriptException;
import org.julclang.decompiler.lift.UplcLifter;
import org.julclang.decompiler.naming.NameAssigner;
import org.julclang.decompiler.typing.TypeInferenceEngine;

/**
 * Main facade for the JuLC decompiler.
 * <p>
 * Takes UPLC scripts in various formats and produces readable output at
 * multiple quality levels: disassembly, structured HIR, typed HIR, or full Java source.
 */
public final class JulcDecompiler {

    private JulcDecompiler() {}

    /**
     * Decompile a CBOR hex string with the given options.
     *
     * @param cborHex the hex-encoded script (double-CBOR, single-CBOR, or raw FLAT)
     * @param options decompilation options
     * @return the decompilation result
     * @throws UnsupportedScriptException at the levels above disassembly, for a script the decompiler cannot read as a
     *         validator: one whose shared root bindings would exceed their bound if substituted back (ADR-079 D9)
     */
    public static DecompileResult decompile(String cborHex, DecompileOptions options) {
        // Phase 1: Load and analyze
        Program program = ScriptLoader.fromHex(cborHex);
        String uplcText = UplcPrinter.print(program);
        ScriptAnalyzer.ScriptStats stats = stats(program);

        if (options.outputLevel() == DecompileOptions.OutputLevel.DISASSEMBLY) {
            return new DecompileResult(program, uplcText, stats);
        }

        // ADR-076, ADR-079 D9: a JuLC script may bind shared closed values at its root; read it as it was before that
        // sharing. This throws UnsupportedScriptException where substituting them back would exceed its bound.
        Program analysed = SharedRootBindings.inline(program);

        // Phase 2: Lift to HIR
        HirTerm hir = lift(analysed);

        if (options.outputLevel() == DecompileOptions.OutputLevel.STRUCTURED) {
            return new DecompileResult(program, uplcText, stats, hir, null);
        }

        // Phase 3: Type inference and naming
        hir = TypeInferenceEngine.infer(hir, stats);
        hir = NameAssigner.assignNames(hir, stats);

        if (options.outputLevel() == DecompileOptions.OutputLevel.TYPED) {
            return new DecompileResult(program, uplcText, stats, hir, null);
        }

        // Phase 4: Java code generation
        String javaSource = JavaCodeGenerator.generate(hir, stats);
        return new DecompileResult(program, uplcText, stats, hir, javaSource);
    }

    /**
     * The statistics of the script as deployed, {@code program}, with the arity of the script with its shared root
     * bindings substituted back: those bindings sit before the validator's own lambdas. The arity is computed without
     * substituting, so the disassembly also of a script that the later levels refuse shows the validator's.
     */
    private static ScriptAnalyzer.ScriptStats stats(Program program) {
        var stats = ScriptAnalyzer.analyze(program);
        int arity;
        try {
            // The script as it was before the sharing: its arity is read as from any script, whatever stands at its root.
            var inlined = SharedRootBindings.inline(program);
            arity = inlined == program ? stats.estimatedArity() : ScriptAnalyzer.estimatedArity(inlined);
        } catch (UnsupportedScriptException e) {
            arity = SharedRootBindings.estimatedArity(program);
        }
        return arity == stats.estimatedArity() ? stats : stats.withEstimatedArity(arity);
    }

    /** {@link UplcLifter#lift}, which recurses on the term: a term too deep for the stack is a script it does not support. */
    private static HirTerm lift(Program analysed) {
        try {
            return UplcLifter.lift(analysed.term());
        } catch (StackOverflowError e) {
            throw new UnsupportedScriptException("The script is nested too deeply for the decompiler; its disassembly is available.");
        }
    }

    /**
     * Decompile with default options (full Java output).
     */
    public static DecompileResult decompile(String cborHex) {
        return decompile(cborHex, DecompileOptions.defaults());
    }

    /**
     * Quick disassembly — UPLC text + statistics only.
     */
    public static DecompileResult disassemble(String cborHex) {
        return decompile(cborHex, DecompileOptions.disassembly());
    }

    /**
     * Decompile from a pre-parsed Program.
     *
     * @throws UnsupportedScriptException as {@link #decompile(String, DecompileOptions)} does
     */
    public static DecompileResult decompile(Program program, DecompileOptions options) {
        String uplcText = UplcPrinter.print(program);
        ScriptAnalyzer.ScriptStats stats = stats(program);

        if (options.outputLevel() == DecompileOptions.OutputLevel.DISASSEMBLY) {
            return new DecompileResult(program, uplcText, stats);
        }

        // ADR-076, ADR-079 D9: a JuLC script may bind shared closed values at its root; read it as it was before that
        // sharing. This throws UnsupportedScriptException where substituting them back would exceed its bound.
        Program analysed = SharedRootBindings.inline(program);

        HirTerm hir = lift(analysed);

        if (options.outputLevel() == DecompileOptions.OutputLevel.STRUCTURED) {
            return new DecompileResult(program, uplcText, stats, hir, null);
        }

        hir = TypeInferenceEngine.infer(hir, stats);
        hir = NameAssigner.assignNames(hir, stats);

        if (options.outputLevel() == DecompileOptions.OutputLevel.TYPED) {
            return new DecompileResult(program, uplcText, stats, hir, null);
        }

        String javaSource = JavaCodeGenerator.generate(hir, stats);
        return new DecompileResult(program, uplcText, stats, hir, javaSource);
    }
}

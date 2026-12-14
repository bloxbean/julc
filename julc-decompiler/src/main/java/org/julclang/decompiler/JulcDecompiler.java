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
     *         validator: one whose shared root bindings would exceed their bound if substituted back (ADR-079 D9), or
     *         one nested too deeply for a pass that recurses on it
     */
    public static DecompileResult decompile(String cborHex, DecompileOptions options) {
        // Phase 1: Load and analyze
        Program program = ScriptLoader.fromHex(cborHex);
        String uplcText = UplcPrinter.print(program);
        Peeled peeled = Peeled.of(program);
        ScriptAnalyzer.ScriptStats stats = stats(program, peeled);

        if (options.outputLevel() == DecompileOptions.OutputLevel.DISASSEMBLY) {
            return new DecompileResult(program, uplcText, stats);
        }

        return above(program, peeled, uplcText, stats, options);
    }

    /**
     * The levels above disassembly. Their passes recurse on the term and on what is lifted from it, so a script nested
     * too deeply for the stack is one the decompiler does not support, at whichever pass the stack ends: no level lets
     * a {@link StackOverflowError} out.
     */
    private static DecompileResult above(Program program, Peeled peeled, String uplcText, ScriptAnalyzer.ScriptStats stats,
                                         DecompileOptions options) {
        // ADR-076, ADR-079 D9: a JuLC script may bind shared closed values at its root; it is read as it was before that
        // sharing, and refused where substituting them back would exceed its bound.
        if (peeled.refusal() != null) throw peeled.refusal();
        Program analysed = peeled.inlined();
        try {
            // Phase 2: Lift to HIR
            HirTerm hir = UplcLifter.lift(analysed.term());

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
        } catch (StackOverflowError e) {
            throw new UnsupportedScriptException("The script is nested too deeply for the decompiler; its disassembly is available.");
        }
    }

    /**
     * {@code program} with its shared root bindings substituted back ({@link SharedRootBindings#inline}), or why it is
     * refused: computed once for a script, for its statistics and for the levels above disassembly.
     */
    private record Peeled(Program inlined, UnsupportedScriptException refusal) {
        static Peeled of(Program program) {
            try {
                return new Peeled(SharedRootBindings.inline(program), null);
            } catch (UnsupportedScriptException refusal) {
                return new Peeled(null, refusal);
            }
        }
    }

    /**
     * The statistics of the script as deployed, {@code program}, with the arity of the script with its shared root
     * bindings substituted back: those bindings sit before the validator's own lambdas. The arity is that of the very
     * term the later levels lift, {@code peeled}'s, peeled as often as substitution leaves a binding at the root. Where
     * the script is refused, the arity is computed without substituting, so the disassembly also of such a script shows
     * the validator's.
     */
    private static ScriptAnalyzer.ScriptStats stats(Program program, Peeled peeled) {
        var stats = ScriptAnalyzer.analyze(program);
        // The script as it was before the sharing: its arity is read as from any script, whatever stands at its root.
        int arity = peeled.refusal() != null ? SharedRootBindings.estimatedArity(program)
                : peeled.inlined() == program ? stats.estimatedArity() : ScriptAnalyzer.estimatedArity(peeled.inlined());
        return arity == stats.estimatedArity() ? stats : stats.withEstimatedArity(arity);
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
        Peeled peeled = Peeled.of(program);
        ScriptAnalyzer.ScriptStats stats = stats(program, peeled);

        if (options.outputLevel() == DecompileOptions.OutputLevel.DISASSEMBLY) {
            return new DecompileResult(program, uplcText, stats);
        }

        return above(program, peeled, uplcText, stats, options);
    }
}

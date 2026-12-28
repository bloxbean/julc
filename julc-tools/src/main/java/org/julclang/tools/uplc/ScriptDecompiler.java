package org.julclang.tools.uplc;

import org.julclang.core.text.UplcParseException;
import org.julclang.decompiler.DecompileOptions;
import org.julclang.decompiler.JulcDecompiler;
import org.julclang.decompiler.input.UnsupportedScriptException;
import org.julclang.tools.model.UplcModels.DecompileRequest;
import org.julclang.tools.model.UplcModels.DecompileResponse;
import org.julclang.tools.service.ServiceResult;

/**
 * The decompile operation of {@link UplcToolsService}, in a class of its own because it is the only one that needs
 * the decompiler. The VM-only WebAssembly image loads {@code UplcToolsService} with no decompiler on its class path,
 * and the JVM resolves the types of a class's catch clauses when it links the class: with them here, that class
 * names no decompiler type, and this one is loaded only when a script is decompiled.
 */
final class ScriptDecompiler {
    private ScriptDecompiler() {}

    static ServiceResult<DecompileResponse> decompile(DecompileRequest req) {
        try {
            var decoded = ScriptDecoder.decode(req.script());
            var result = JulcDecompiler.decompile(decoded.program(), DecompileOptions.defaults());
            return ServiceResult.ok(new DecompileResponse(true, null, result.javaSource(), result.stats().summary()));
        } catch (IllegalArgumentException | UplcParseException | UnsupportedScriptException e) {
            // A script the decompiler declines says why, and that its disassembly is available.
            return ServiceResult.ok(new DecompileResponse(false, e.getMessage(), null, null));
        } catch (StackOverflowError e) {
            return ServiceResult.ok(new DecompileResponse(false,
                    "The script is nested too deeply to decompile here", null, null));
        } catch (Exception e) {
            return ServiceResult.failed(500, new DecompileResponse(false, "Decompilation failed", null, null), e);
        }
    }
}

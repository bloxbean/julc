package org.julclang.decompiler.input;

/**
 * Thrown when the decompiler cannot read a script as a validator, so that it shows nothing it has not read: no structure,
 * no types and no signature. The script may still be valid; its disassembly ({@code JulcDecompiler.disassemble}) is
 * available.
 */
public class UnsupportedScriptException extends RuntimeException {

    public UnsupportedScriptException(String message) {
        super(message);
    }
}

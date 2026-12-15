package org.julclang.clientlib;

import com.bloxbean.cardano.client.plutus.spec.PlutusV3Script;
import com.bloxbean.cardano.client.plutus.spec.PlutusV4Script;
import org.julclang.core.Program;
import org.julclang.core.flat.FlatDecodingException;
import org.julclang.core.flat.FlatReader;
import org.julclang.core.flat.UplcFlatDecoder;
import org.julclang.vm.ProgramValidator;
import org.julclang.core.flat.UplcFlatEncoder;
import org.julclang.vm.LedgerEvaluationTarget;
import org.julclang.vm.PlutusLanguage;
import org.julclang.vm.ProtocolFeatureRegistry;

import co.nstant.in.cbor.CborBuilder;
import co.nstant.in.cbor.CborDecoder;
import co.nstant.in.cbor.CborEncoder;
import co.nstant.in.cbor.model.ByteString;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.HexFormat;

/**
 * Adapter for converting plutus-java {@link Program} to
 * cardano-client-lib {@link PlutusV3Script}.
 * <p>
 * Performs FLAT encoding + double-CBOR-wrapping as required by the Cardano ledger.
 */
public final class JulcScriptAdapter {

    private JulcScriptAdapter() {}

    /**
     * Convert a compiled Program to a PlutusV3Script suitable for on-chain use.
     * <p>
     * The conversion pipeline:
     * <ol>
     *   <li>FLAT-encode the Program to bytes</li>
     *   <li>CBOR-wrap the FLAT bytes (inner wrapping: {@code CBOR_ByteString(FLAT_bytes)})</li>
     *   <li>CBOR-wrap again (outer wrapping: {@code CBOR_ByteString(inner_CBOR)})</li>
     * </ol>
     * <p>
     * The double-CBOR wrapping is required because cardano-client-lib's {@code serializeAsDataItem()}
     * CBOR-decodes {@code cborHex} to get a ByteString DataItem, whose payload is placed directly
     * in the transaction witness set. The Cardano ledger expects that payload to be valid CBOR
     * ({@code plutus_v3_script = bytes .cbor bytes}), so the payload must itself be a CBOR-encoded
     * bytestring containing the raw FLAT bytes.
     */
    public static PlutusV3Script fromProgram(Program program) {
        return PlutusV3Script.builder().cborHex(doubleCbor(program)).build();
    }

    /** Wrap an explicitly selected V4 script. A UPLC version alone does not determine the ledger language. */
    public static PlutusV4Script toPlutusV4Script(Program program) {
        // The no-argument constructor initializes the CCL text-envelope type.
        var script = new PlutusV4Script();
        script.setCborHex(doubleCbor(program));
        return script;
    }

    private static String doubleCbor(Program program) {
        // 1. FLAT-encode the program
        byte[] flatBytes = UplcFlatEncoder.encodeProgram(program);

        // 2. Inner CBOR wrap: encode flatBytes as a CBOR bytestring
        byte[] innerCbor = cborWrapBytes(flatBytes);

        // 3. Outer CBOR wrap: encode innerCbor as a CBOR bytestring
        //    cardano-client-lib's serializeAsDataItem() will CBOR-decode this to get
        //    a ByteString whose payload is the inner CBOR bytes
        byte[] outerCbor = cborWrapBytes(innerCbor);

        return bytesToHex(outerCbor);
    }

    /**
     * Convert a double-CBOR-wrapped hex string back to a Program.
     * <p>
     * This is the reverse of {@link #fromProgram(Program)}:
     * hex → outer CBOR unwrap → inner CBOR unwrap → FLAT decode → Program.
     *
     * @param doubleCborHex the double-CBOR-wrapped FLAT-encoded program as hex
     * @return the decoded Program
     */
    public static Program toProgram(String doubleCborHex) {
        return toProgram(doubleCborHex, null);
    }

    /**
     * Decode a script using the deserialization limits selected by its ledger
     * language and protocol version.
     */
    public static Program toProgram(
            String doubleCborHex, LedgerEvaluationTarget target) {
        byte[] outerBytes = HexFormat.of().parseHex(doubleCborHex);
        // The outer item is cardano-client-lib's transport wrapper and must be
        // a single CBOR bytestring. The inner item is the ledger
        // SerialisedScript. Its wrapper shape is checked for every path because
        // cborg's decodeBytes accepts only an untagged, definite-length byte
        // string. Independently, the no-target tooling path and Plutus V1/V2
        // preserve their historical tolerance for trailing bytes, while V3 and V4
        // reject any remainder at phase 1.
        byte[] innerBytes = cborUnwrapBytes(outerBytes, false);
        boolean allowScriptRemainder = target == null
                || target.ledgerLanguage() == PlutusLanguage.PLUTUS_V1
                || target.ledgerLanguage() == PlutusLanguage.PLUTUS_V2;
        byte[] flatBytes = cborUnwrapSerialisedScript(
                innerBytes, allowScriptRemainder);
        if (target == null) {
            // Compatibility/tooling path: callers without ledger context keep
            // the historical unrestricted decoder.
            return UplcFlatDecoder.decodeProgram(flatBytes);
        }
        var profile = ProtocolFeatureRegistry.resolve(target);
        var reader = new FlatReader(flatBytes);
        var program = new UplcFlatDecoder(reader, profile.decodeLimits().toFlatDecodeLimits()).readProgram();
        if (reader.hasMore()) throw new FlatDecodingException("Trailing bits in FLAT program");
        ProgramValidator.validateDecoded(program, profile);
        return program;
    }

    /**
     * Get the script hash of a compiled program.
     */
    public static String scriptHash(Program program) {
        var script = fromProgram(program);
        try {
            return bytesToHex(script.getScriptHash());
        } catch (Exception e) {
            throw new RuntimeException("Failed to compute script hash", e);
        }
    }

    private static byte[] cborUnwrapBytes(byte[] cborData, boolean allowRemainder) {
        try {
            var stream = new ByteArrayInputStream(cborData);
            var item = new CborDecoder(stream).decodeNext();
            if (!(item instanceof ByteString bytes)) {
                throw new RuntimeException("CBOR script wrapper is not a bytestring");
            }
            if (!allowRemainder && stream.available() != 0) {
                throw new RuntimeException(
                        "CBOR script wrapper has " + stream.available() + " trailing byte(s)");
            }
            return bytes.getBytes();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("CBOR unwrapping failed", e);
        }
    }

    /**
     * Decode the ledger's inner {@code SerialisedScript} exactly like cborg's
     * {@code decodeBytes}: only raw headers {@code 0x40..0x5b} are accepted.
     * This deliberately accepts non-canonical definite-length encodings while
     * rejecting tags, indefinite-length byte strings, and reserved headers
     * before cbor-java can normalize them.
     */
    private static byte[] cborUnwrapSerialisedScript(
            byte[] cborData, boolean allowRemainder) {
        if (cborData.length == 0) {
            throw invalidSerialisedScriptWrapper();
        }

        int initialByte = Byte.toUnsignedInt(cborData[0]);
        if (initialByte < 0x40 || initialByte > 0x5b) {
            throw invalidSerialisedScriptWrapper();
        }

        // cbor-java still validates the declared length and payload. The raw
        // header check above only preserves information it would otherwise
        // discard while decoding tags or joining indefinite chunks.
        return cborUnwrapBytes(cborData, allowRemainder);
    }

    private static RuntimeException invalidSerialisedScriptWrapper() {
        return new RuntimeException(
                "CBOR SerialisedScript must be an untagged definite-length bytestring");
    }

    private static byte[] cborWrapBytes(byte[] data) {
        try {
            var baos = new ByteArrayOutputStream();
            new CborEncoder(baos).encode(new CborBuilder()
                    .add(data)
                    .build());
            return baos.toByteArray();
        } catch (Exception e) {
            throw new RuntimeException("CBOR encoding failed", e);
        }
    }

    private static String bytesToHex(byte[] bytes) {
        var sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b & 0xff));
        }
        return sb.toString();
    }
}

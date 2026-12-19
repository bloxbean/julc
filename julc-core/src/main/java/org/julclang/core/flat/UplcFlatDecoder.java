package org.julclang.core.flat;

import org.julclang.core.*;
import org.julclang.core.cbor.PlutusDataCborDecoder;
import org.julclang.core.recursion.Trampoline;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * Decodes UPLC {@link Program}s and {@link Term}s from FLAT binary format.
 */
public final class UplcFlatDecoder {

    private final FlatReader reader;
    private final FlatDecodeLimits limits;
    private final Function<byte[], PlutusData> dataDecoder;

    public UplcFlatDecoder(FlatReader reader) {
        this(reader, FlatDecodeLimits.UNBOUNDED);
    }

    public UplcFlatDecoder(FlatReader reader, FlatDecodeLimits limits) {
        this(reader, limits, PlutusDataCborDecoder::decodeFirst);
    }

    /**
     * Decodes with another reader for the CBOR bytes of {@code data} constants. A caller that accepts only some
     * encodings, such as {@code vm.applyParams}, which needs canonical bytes and a reader that uses no Java stack
     * for deep values, passes its own; every other caller keeps {@link PlutusDataCborDecoder#decodeFirst(byte[])}.
     */
    public UplcFlatDecoder(FlatReader reader, FlatDecodeLimits limits, Function<byte[], PlutusData> dataDecoder) {
        this.reader = reader;
        this.limits = java.util.Objects.requireNonNull(limits, "limits");
        this.dataDecoder = java.util.Objects.requireNonNull(dataDecoder, "dataDecoder");
    }

    /**
     * Decode a complete program from FLAT bytes.
     */
    public static Program decodeProgram(byte[] data) {
        return decodeProgram(data, FlatDecodeLimits.UNBOUNDED);
    }

    /** Decode with protocol-selected ledger limits. */
    public static Program decodeProgram(byte[] data, FlatDecodeLimits limits) {
        var decoder = new UplcFlatDecoder(new FlatReader(data), limits);
        return decoder.readProgram();
    }

    /**
     * Decode a program: version triple + term + filler.
     */
    public Program readProgram() {
        int major = readVersionNumber();
        int minor = readVersionNumber();
        int patch = readVersionNumber();
        Term term = readTerm();
        reader.filler();
        return new Program(major, minor, patch, term);
    }

    private int readVersionNumber() {
        BigInteger number = reader.natural();
        if (number.bitLength() > 31) {
            throw new FlatDecodingException("Program version number exceeds 31 bits: " + number.bitLength() + " bits");
        }
        return number.intValue();
    }

    /**
     * Decode a UPLC term.
     * <p>
     * The pending work is kept on the heap ({@link Trampoline}), so a deep term needs no more Java stack than a shallow
     * one (issue #327, ADR-074). Bits are read in the same order, and the limits and errors are the same.
     */
    public Term readTerm() {
        return term().run();
    }

    private Trampoline<Term> term() {
        return Trampoline.defer(() -> {
            int tag = reader.bits8(4);
            return switch (tag) {
                case 0 -> { // Var
                    long idx = reader.word64();
                    if (idx < 0 || idx > Integer.MAX_VALUE)
                        throw new FlatDecodingException("Variable index exceeds the supported range");
                    yield Trampoline.done(new Term.Var(new NamedDeBruijn("i" + idx, (int) idx)));
                }
                case 1 -> term().map(Term.Delay::new); // Delay
                case 2 -> term().map(body -> new Term.Lam("i0", body)); // LamAbs
                case 3 -> term().then(function -> term().map(argument -> new Term.Apply(function, argument))); // Apply
                case 4 -> Trampoline.done(new Term.Const(readConstant())); // Const
                case 5 -> term().map(Term.Force::new); // Force
                case 6 -> Trampoline.done(new Term.Error()); // Error
                case 7 -> { // Builtin
                    int code = reader.bits8(7);
                    yield Trampoline.done(new Term.Builtin(DefaultFun.fromFlatCode(code)));
                }
                case 8 -> { // Constr
                    long constrTag = reader.word64();
                    yield termList(limits.maxConstructorFields(), new ArrayList<>())
                            .map(fields -> new Term.Constr(constrTag, fields));
                }
                case 9 -> term().then(scrutinee -> termList(Integer.MAX_VALUE, new ArrayList<>()) // Case
                        .map(branches -> new Term.Case(scrutinee, branches)));
                default -> throw new FlatDecodingException("Unknown Term tag: " + tag);
            };
        });
    }

    /** The rest of a FLAT list of terms, appended to {@code terms}. */
    private Trampoline<List<Term>> termList(int maximumSize, List<Term> terms) {
        return Trampoline.defer(() -> {
            if (!reader.listHasNext()) return Trampoline.done(terms);
            if (terms.size() >= maximumSize) {
                throw new FlatDecodingException(
                        "Constr has more than " + maximumSize + " fields");
            }
            return term().then(term -> {
                terms.add(term);
                return termList(maximumSize, terms);
            });
        });
    }

    /**
     * Decode a constant: type tag list + value.
     */
    public Constant readConstant() {
        var typeTags = readTypeTagList();
        int[] pos = {0};
        DefaultUni type = readUniType(typeTags, pos);
        if (pos[0] != typeTags.size()) {
            throw new FlatDecodingException(
                    "Constant type header has trailing tags: "
                            + (typeTags.size() - pos[0]));
        }
        return readConstantValueForType(type);
    }

    /**
     * Read the type tag list.
     * Format: (1-bit element-present + 4-bit type code)*, 0-bit end.
     */
    private List<Integer> readTypeTagList() {
        var tags = new ArrayList<Integer>();
        while (reader.bit()) {  // true = element present
            if (tags.size() >= limits.maxConstantTypeNodes()) {
                throw new FlatDecodingException(
                        "Constant type header exceeds "
                                + limits.maxConstantTypeNodes() + " nodes");
            }
            int tag = reader.bits8(4);
            tags.add(tag);
        }
        // false = end of list
        return tags;
    }

    /**
     * Recursively read a DefaultUni type from the tag list.
     * Handles compound types (Apply) via recursion.
     */
    private DefaultUni readUniType(List<Integer> tags, int[] pos) {
        if (pos[0] >= tags.size()) {
            throw new FlatDecodingException("Type tag list exhausted");
        }
        int tag = tags.get(pos[0]++);
        return switch (tag) {
            case 0 -> DefaultUni.INTEGER;
            case 1 -> DefaultUni.BYTESTRING;
            case 2 -> DefaultUni.STRING;
            case 3 -> DefaultUni.UNIT;
            case 4 -> DefaultUni.BOOL;
            case 5 -> new DefaultUni.ProtoList();
            case 6 -> new DefaultUni.ProtoPair();
            case 7 -> {
                // Apply: recursively read function and argument types
                DefaultUni f = readUniType(tags, pos);
                DefaultUni arg = readUniType(tags, pos);
                yield new DefaultUni.Apply(f, arg);
            }
            case 8 -> DefaultUni.DATA;
            case 9 -> DefaultUni.BLS12_381_G1;
            case 10 -> DefaultUni.BLS12_381_G2;
            case 11 -> DefaultUni.BLS12_381_ML;
            case 12 -> new DefaultUni.ProtoArray();
            case 13 -> new DefaultUni.ProtoValue();
            default -> throw new FlatDecodingException("Unknown type tag: " + tag);
        };
    }

    /**
     * Read a constant value given a known DefaultUni type.
     * Handles compound types (lists, pairs) via recursion.
     */
    private Constant readConstantValueForType(DefaultUni type) {
        return switch (type) {
            case DefaultUni.Integer _ -> new Constant.IntegerConst(reader.integer());
            case DefaultUni.ByteString _ -> new Constant.ByteStringConst(reader.byteString());
            case DefaultUni.String _ -> new Constant.StringConst(reader.utf8String());
            case DefaultUni.Unit _ -> new Constant.UnitConst();
            case DefaultUni.Bool _ -> new Constant.BoolConst(reader.bit());
            case DefaultUni.Data _ -> new Constant.DataConst(readData());
            case DefaultUni.Bls12_381_G1_Element _ -> new Constant.Bls12_381_G1Element(reader.byteString());
            case DefaultUni.Bls12_381_G2_Element _ -> new Constant.Bls12_381_G2Element(reader.byteString());
            case DefaultUni.Bls12_381_MlResult _ -> new Constant.Bls12_381_MlResult(reader.byteString());
            case DefaultUni.Apply a -> {
                if (a.f() instanceof DefaultUni.ProtoArray) {
                    // Array: read elements using elem type (same encoding as List)
                    DefaultUni elemType = a.arg();
                    var elements = new ArrayList<Constant>();
                    while (reader.listHasNext()) {
                        elements.add(readConstantValueForType(elemType));
                    }
                    yield new Constant.ArrayConst(elemType, elements);
                } else if (a.f() instanceof DefaultUni.ProtoList) {
                    // List: read elements using elem type
                    DefaultUni elemType = a.arg();
                    var elements = new ArrayList<Constant>();
                    while (reader.listHasNext()) {
                        elements.add(readConstantValueForType(elemType));
                    }
                    yield new Constant.ListConst(elemType, elements);
                } else if (a.f() instanceof DefaultUni.Apply inner
                           && inner.f() instanceof DefaultUni.ProtoPair) {
                    // Pair: read first and second values
                    DefaultUni firstType = inner.arg();
                    DefaultUni secondType = a.arg();
                    Constant first = readConstantValueForType(firstType);
                    Constant second = readConstantValueForType(secondType);
                    yield new Constant.PairConst(first, second);
                } else {
                    throw new FlatDecodingException("Unsupported compound type: " + a);
                }
            }
            case DefaultUni.ProtoValue _ -> {
                var entries = new ArrayList<Constant.ValueConst.ValueEntry>();
                while (reader.listHasNext()) {
                    byte[] policyId = reader.byteString();
                    var tokens = new ArrayList<Constant.ValueConst.TokenEntry>();
                    while (reader.listHasNext()) {
                        byte[] tokenName = reader.byteString();
                        java.math.BigInteger quantity = reader.integer();
                        tokens.add(new Constant.ValueConst.TokenEntry(tokenName, quantity));
                    }
                    entries.add(new Constant.ValueConst.ValueEntry(policyId, tokens));
                }
                yield new Constant.ValueConst(entries);
            }
            case DefaultUni.ProtoList _ -> throw new FlatDecodingException("Bare ProtoList in value position");
            case DefaultUni.ProtoPair _ -> throw new FlatDecodingException("Bare ProtoPair in value position");
            case DefaultUni.ProtoArray _ -> throw new FlatDecodingException("Bare ProtoArray in value position");
        };
    }

    /**
     * Decode PlutusData from FLAT format.
     * <p>
     * Per the Plutus spec, Data constants are stored as CBOR-encoded bytestrings
     * in FLAT format. Bytes after the first CBOR item are ignored, as in Plutus
     * (see {@link PlutusDataCborDecoder#decodeFirst(byte[])}).
     */
    public PlutusData readData() {
        byte[] cborBytes = reader.byteString();
        return dataDecoder.apply(cborBytes);
    }
}

package org.julclang.compiler.uplc.compact;

import org.julclang.core.Constant;
import org.julclang.core.DefaultUni;
import org.julclang.core.PlutusData;

import java.util.ArrayDeque;
import java.util.IdentityHashMap;
import java.util.List;

/**
 * How high a program's constants are, how large their types, and how large they all are written out. What encodes, decodes
 * or reads a constant recurses through it and through its type, a pair that is asked for its type builds it, and a part that
 * stands in several places is written out in each. So a program is measured here before anything else looks at its
 * constants, and one that is beyond the limits is neither rewritten nor encoded (ADR-079 I9, I11).
 * <p>
 * The recursion here is no deeper than the limits, a shared part is looked at once, and no sum goes on past its limit.
 */
final class ConstantShape {

    /**
     * The nesting of a {@code Data} constant, at most. Plutus has no such limit: JuLC's CBOR codec recurses on the Java
     * stack, and whether a program is eligible must not depend on how much of it is left.
     */
    static final int MAX_DATA_DEPTH = 64;
    /** The height of any other constant, and the nodes of its type: Plutus decodes no type of as many. */
    private static final int MAX_HEIGHT = 64;
    private static final int MAX_TYPE_NODES = 256;
    /** What a program's constants are written out: their parts, and the bytes in them. No transaction holds as much. */
    static final int MAX_SIZE = 4_000_000;

    private static final String DATA_TOO_DEEP = "a Data constant nested deeper than " + MAX_DATA_DEPTH;
    private static final String TOO_DEEP = "a constant nested too deeply";
    private static final String TOO_LARGE = "its constants are too large";

    /** The height, the size written out, and the nodes of the type written out, if it has one. */
    private record Shape(int height, long size, int type) {
    }

    private static final class Beyond extends RuntimeException {
        Beyond(String limit) {
            super(limit, null, false, false);
        }
    }

    /** By identity: what was measured. */
    private final IdentityHashMap<Object, Shape> known = new IdentityHashMap<>();

    /** Which limit the constants that were added are beyond, or null. */
    private String beyond;
    /** What they are written out, each in each place it was added for. */
    private long size;

    /**
     * Adds a constant of the program, once for each place it stands in, since it is written there with its type. False if what
     * was added is beyond a limit: nothing more needs to be read then.
     */
    boolean add(Constant constant) {
        try {
            var shape = of(constant, 1);
            size = sum(size, shape.size() + shape.type());
        } catch (Beyond limit) {
            beyond = limit.getMessage();
        }
        return beyond == null;
    }

    String beyond() {
        return beyond;
    }

    private static long sum(long size, long more) {
        if (size + more > MAX_SIZE) throw new Beyond(TOO_LARGE);
        return size + more;
    }

    private Shape of(Constant constant, int depth) {
        var found = known.get(constant);
        if (found != null) return found;
        if (depth > MAX_HEIGHT) throw new Beyond(TOO_DEEP);
        found = switch (constant) {
            case Constant.PairConst(var first, var second) -> {
                var one = of(first, depth + 1);
                var other = of(second, depth + 1);
                yield new Shape(1 + Math.max(one.height(), other.height()), sum(1 + one.size(), other.size()), 3 + one.type() + other.type());
            }
            case Constant.ListConst list -> parts(list.values(), list.elemType(), depth);
            case Constant.ArrayConst array -> parts(array.values(), array.elemType(), depth);
            case Constant.DataConst(var data) -> new Shape(1, 1 + of(data, 1).size(), 1);
            case Constant.ValueConst value -> new Shape(1, value(value), 1);
            case Constant.IntegerConst(var value) -> leaf(value.bitLength() / 8);
            case Constant.ByteStringConst bytes -> leaf(bytes.size());
            // UTF-8 takes three bytes for a char, at most.
            case Constant.StringConst(var text) -> leaf(3L * text.length());
            case Constant.Bls12_381_G1Element element -> leaf(element.value().length);
            case Constant.Bls12_381_G2Element element -> leaf(element.value().length);
            case Constant.Bls12_381_MlResult element -> leaf(element.value().length);
            case Constant.UnitConst _, Constant.BoolConst _ -> leaf(0);
        };
        if (found.height() > MAX_HEIGHT || found.type() > MAX_TYPE_NODES) throw new Beyond(TOO_DEEP);
        known.put(constant, found);
        return found;
    }

    private static Shape leaf(long bytes) {
        return new Shape(1, sum(1, bytes), 1);
    }

    private Shape parts(List<Constant> values, DefaultUni element, int depth) {
        int height = 0;
        long size = 1;
        for (var value : values) {
            var part = of(value, depth + 1);
            height = Math.max(height, part.height());
            size = sum(size, part.size());
        }
        return new Shape(height + 1, size, 2 + nodes(element));
    }

    private long value(Constant.ValueConst value) {
        long size = 1;
        for (var entry : value.entries()) {
            // A table of tokens may stand under many policies.
            var tokens = known.get(entry.tokens());
            if (tokens == null) {
                long inside = 0;
                for (var token : entry.tokens()) inside = sum(inside, 1 + token.tokenName().length + token.quantity().bitLength() / 8);
                tokens = new Shape(1, inside, 1);
                known.put(entry.tokens(), tokens);
            }
            size = sum(size, 1 + entry.policyId().length + tokens.size());
        }
        return size;
    }

    private Shape of(PlutusData data, int depth) {
        var found = known.get(data);
        if (found != null) return found;
        if (depth > MAX_DATA_DEPTH) throw new Beyond(DATA_TOO_DEEP);
        int height = 0;
        long size = 1;
        switch (data) {
            case PlutusData.ConstrData constr -> {
                size = sum(size, constr.constructorTag().bitLength() / 8);
                for (var field : constr.fields()) {
                    var part = of(field, depth + 1);
                    height = Math.max(height, part.height());
                    size = sum(size, part.size());
                }
            }
            case PlutusData.ListData list -> {
                for (var item : list.items()) {
                    var part = of(item, depth + 1);
                    height = Math.max(height, part.height());
                    size = sum(size, part.size());
                }
            }
            case PlutusData.MapData map -> {
                for (var entry : map.entries()) {
                    var key = of(entry.key(), depth + 1);
                    var value = of(entry.value(), depth + 1);
                    height = Math.max(height, Math.max(key.height(), value.height()));
                    size = sum(size, key.size() + value.size());
                }
            }
            case PlutusData.IntData(var value) -> size = sum(size, value.bitLength() / 8);
            case PlutusData.BytesData leaf -> size = sum(size, leaf.size());
        }
        found = new Shape(height + 1, size, 0);
        if (found.height() > MAX_DATA_DEPTH) throw new Beyond(DATA_TOO_DEEP);
        known.put(data, found);
        return found;
    }

    /** The nodes of {@code type} written out, or one more than {@link #MAX_TYPE_NODES}. */
    private static int nodes(DefaultUni type) {
        int nodes = 0;
        var pending = new ArrayDeque<DefaultUni>();
        pending.push(type);
        while (!pending.isEmpty() && nodes <= MAX_TYPE_NODES) {
            nodes++;
            if (pending.pop() instanceof DefaultUni.Apply(var function, var argument)) {
                pending.push(function);
                pending.push(argument);
            }
        }
        return nodes;
    }
}

package org.julclang.vm;

/** Haskell {@code DefaultFunSemanticsVariant} selected by language and protocol. */
public enum BuiltinSemanticsVariant {
    A,
    B,
    C,
    D,
    E,
    F,
    G;

    /** Variants D through G apply the Cardano ByteString and fixed-width argument checks. */
    public boolean usesCardanoBounds() {
        return this == D || this == E || this == F || this == G;
    }

    /** Plutus Default.Builtins.ensurableInteger applies only to D and E. */
    public boolean usesBoundedIntegers() {
        return this == D || this == E;
    }

    /** Variants D through G cost selected Text arguments by UTF-8 byte length. */
    public boolean usesUtf8StringCosting() {
        return this == D || this == E || this == F || this == G;
    }
}

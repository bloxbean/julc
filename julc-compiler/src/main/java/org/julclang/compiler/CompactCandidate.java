package org.julclang.compiler;

/** Which of the two complete results of ADR-079 I6 a compilation builds. */
public enum CompactCandidate {
    /** The result the caller gets: the only one of its compilation, or the smaller of two that differ only in UPLC. */
    CHOSEN,
    /** {@code PV11_SAFE}'s result, with no rule of ADR-079. */
    SAFE,
    /** The result of the rules of ADR-079, whatever its size. */
    COMPACT
}

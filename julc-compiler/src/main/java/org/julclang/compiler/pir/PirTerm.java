package org.julclang.compiler.pir;

import org.julclang.core.Constant;
import org.julclang.core.DefaultFun;

import java.util.List;
import java.util.Objects;

/**
 * PIR (Plutus Intermediate Representation) term AST.
 * A typed lambda calculus between Java and UPLC.
 */
public sealed interface PirTerm {

    record Var(String name, PirType type) implements PirTerm {}
    record Let(String name, PirTerm value, PirTerm body) implements PirTerm {
        /** Structural, as a record's, but compared without recursion (issue #327). */
        @Override public boolean equals(Object other) { return other instanceof PirTerm term && PirTermEquality.equal(this, term); }
    }
    record LetRec(List<Binding> bindings, PirTerm body) implements PirTerm {
        public LetRec { bindings = List.copyOf(bindings); }
        /** Structural, as a record's, but compared without recursion (issue #327). */
        @Override public boolean equals(Object other) { return other instanceof PirTerm term && PirTermEquality.equal(this, term); }
    }
    record Lam(String param, PirType paramType, PirTerm body) implements PirTerm {
        /** Structural, as a record's, but compared without recursion (issue #327). */
        @Override public boolean equals(Object other) { return other instanceof PirTerm term && PirTermEquality.equal(this, term); }
    }
    record App(PirTerm function, PirTerm argument) implements PirTerm {
        /** Structural, as a record's, but compared without recursion (issue #327). */
        @Override public boolean equals(Object other) { return other instanceof PirTerm term && PirTermEquality.equal(this, term); }
    }
    record Const(Constant value) implements PirTerm {}
    record Builtin(DefaultFun fun) implements PirTerm {}
    record IfThenElse(PirTerm cond, PirTerm thenBranch, PirTerm elseBranch) implements PirTerm {
        /** Structural, as a record's, but compared without recursion (issue #327). */
        @Override public boolean equals(Object other) { return other instanceof PirTerm term && PirTermEquality.equal(this, term); }
    }
    /**
     * Select one branch by a native, non-negative integer scrutinee (PV11 {@code Case} on
     * Integer). Branch {@code i} runs for scrutinee value {@code i}; any other value fails at
     * the selection point without evaluating a branch. Generator-local: created during
     * DataMatch lowering for dense constructor-tag dispatch (ADR-041 O5) and never present in
     * PIR before UPLC lowering.
     */
    record IntegerCase(PirTerm scrutinee, List<PirTerm> branches) implements PirTerm {
        public IntegerCase {
            Objects.requireNonNull(scrutinee, "scrutinee");
            branches = List.copyOf(branches);
            if (branches.size() < 2) {
                throw new IllegalArgumentException("IntegerCase requires at least two branches");
            }
        }
        /** Structural, as a record's, but compared without recursion (issue #327). */
        @Override public boolean equals(Object other) { return other instanceof PirTerm term && PirTermEquality.equal(this, term); }
    }
    /** Match a proven native pair once; bind raw first/second fields without decoding them. */
    record PairMatch(PirTerm scrutinee, PirType.PairType pairType, String firstName,
                     String secondName, PirTerm body) implements PirTerm {
        public PairMatch {
            Objects.requireNonNull(scrutinee, "scrutinee");
            Objects.requireNonNull(pairType, "pairType");
            Objects.requireNonNull(body, "body");
            if (firstName == null || firstName.isBlank() || secondName == null
                    || secondName.isBlank() || firstName.equals(secondName)) {
                throw new IllegalArgumentException("PairMatch requires distinct field binders");
            }
        }
        /** Structural, as a record's, but compared without recursion (issue #327). */
        @Override public boolean equals(Object other) { return other instanceof PirTerm term && PirTermEquality.equal(this, term); }
    }
    /**
     * Match a native List<Data>, binding its raw head and tail only in consBranch.
     * The scrutinee is evaluated once; only the selected branch runs. No element
     * decoding is implicit: partial decoders must remain explicit in consBranch.
     * Producers must prove the List<Data> representation: for-each, and ADR-079 D3's boundary
     * checks, whose scrutinee is the second component of {@code unConstrData} or a tail that a
     * list case bound.
     * Native pairs, arrays and Data-wrapped lists are not this representation.
     */
    record ListMatch(PirTerm scrutinee, String headName, String tailName,
                     PirTerm nilBranch, PirTerm consBranch) implements PirTerm {
        public ListMatch {
            java.util.Objects.requireNonNull(scrutinee, "scrutinee");
            java.util.Objects.requireNonNull(nilBranch, "nilBranch");
            java.util.Objects.requireNonNull(consBranch, "consBranch");
            if (headName == null || headName.isBlank() || tailName == null
                    || tailName.isBlank() || headName.equals(tailName)) {
                throw new IllegalArgumentException("ListMatch requires distinct head/tail binders");
            }
        }
        /** Structural, as a record's, but compared without recursion (issue #327). */
        @Override public boolean equals(Object other) { return other instanceof PirTerm term && PirTermEquality.equal(this, term); }
    }
    record DataConstr(int tag, PirType dataType, List<PirTerm> fields) implements PirTerm {
        public DataConstr { fields = List.copyOf(fields); }
        /** Structural, as a record's, but compared without recursion (issue #327). */
        @Override public boolean equals(Object other) { return other instanceof PirTerm term && PirTermEquality.equal(this, term); }
    }
    record DataMatch(PirTerm scrutinee, List<MatchBranch> branches) implements PirTerm {
        public DataMatch { branches = List.copyOf(branches); }
        /** Structural, as a record's, but compared without recursion (issue #327). */
        @Override public boolean equals(Object other) { return other instanceof PirTerm term && PirTermEquality.equal(this, term); }
    }
    record Error(PirType type) implements PirTerm {}
    record Trace(PirTerm message, PirTerm body) implements PirTerm {
        /** Structural, as a record's, but compared without recursion (issue #327). */
        @Override public boolean equals(Object other) { return other instanceof PirTerm term && PirTermEquality.equal(this, term); }
    }

    record Binding(String name, PirTerm value) {}
    record MatchBranch(String constructorName, List<String> bindings, List<PirType> bindingTypes, PirTerm body, String patternVar) {
        public MatchBranch { bindings = List.copyOf(bindings); bindingTypes = List.copyOf(bindingTypes); }
        /** Backward-compatible constructor (no pattern var) */
        public MatchBranch(String constructorName, List<String> bindings, List<PirType> bindingTypes, PirTerm body) {
            this(constructorName, bindings, bindingTypes, body, null);
        }
        /** Backward-compatible constructor (no type info, no pattern var — fields treated as Data) */
        public MatchBranch(String constructorName, List<String> bindings, PirTerm body) {
            this(constructorName, bindings, bindings.stream().map(_ -> (PirType) new PirType.DataType()).toList(), body, null);
        }
    }
}

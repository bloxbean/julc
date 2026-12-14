# Applied V3 comparisons

These synthetic benchmarks isolate predicates. They omit ledger validity, fees, signatures
over actual transactions and protocol-specific rules that real validators require.
Do not deploy them. See ADR-081.

Run from the repository root with JDK 25.

```sh
./gradlew :julc-compiler:test --tests '*PairedValidatorTest' \
  :julc-compiler:pairCaseTest --tests '*PairedValidatorTest'
python3 julc-compiler/src/test/resources/size/paired/verify.py
```

Only the optional byte verification uses Aiken. It builds the locked project with
v1.1.23+8949565, stdlib v3.1.0 and silent tracing in a temporary directory. The
hex files contain raw FLAT after removing the blueprint CBOR byte-string wrapper.
The Java test applies identical parameters and uses the PV11 cost profile. The
ordinary test and the alternate backend task are both dependencies of check.

The 131 input cases cover mint amount and token name, recipient totals, all signer
subsets, deadlines, escrow actions, voter types and purposes, recursive trees to
depth eight with malformed shapes, and two reserve predicates. The original
swap and liquidity sources exceed the 105% target and have explicit byte ceilings.
A single passing scenario never establishes equivalence for other inputs.

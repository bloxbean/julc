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

## Reserve reads

The shared versions preserve the full output filter, uniqueness check, lookup order,
key semantics and positive-reserve checks. Separate methods allow the two ADA
reads and the two asset reads to share code. Comparing each BigInteger directly
to zero avoids materializing its sign. Both scripts still inspect later outputs.
The tests also cover unrelated prefixes and suffixes, separated duplicates, invalid
reserves, a malformed tail and a 41-output transaction.

| Applied FLAT | Original | Shared | Aiken |
| --- | ---: | ---: | ---: |
| Swap | 850 | 648 | 680 |
| Liquidity | 824 | 623 | 649 |

The shared versions are explicit source choices. A count-and-select loop was
smaller than the original but raised total memory across accepted scenarios by
about 10–12% with the long case included. Keep the filter for this workload.

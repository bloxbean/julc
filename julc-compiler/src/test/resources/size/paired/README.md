# Applied V3 comparisons

These synthetic benchmarks isolate predicates. They omit ledger validity, fees, signatures
over actual transactions and protocol-specific rules that real validators require.
Do not deploy them. See ADR-081.

Run from the repository root with JDK 25.

```sh
./gradlew :julc-compiler:test --tests '*PairedValidatorTest' \
  :julc-compiler:pairCaseTest --tests '*PairedValidatorTest'
./gradlew :julc-compiler:referenceBenchmark
python3 julc-compiler/src/test/resources/size/paired/verify.py
```

Only the optional byte verification uses Aiken. It builds the locked project with
v1.1.23+8949565, stdlib v3.1.0 and silent tracing in a temporary directory. The
hex files contain raw FLAT after removing the blueprint CBOR byte-string wrapper.
The Java test applies identical parameters and uses the PV11 cost profile. The
ordinary test and the alternate backend task are both dependencies of check.

Default tests check JuLC outcomes, failure behavior, budgets and local applied
byte ceilings. Only referenceBenchmark loads the external programs for these
pairs, checks their decisions and applies the relative size target. When a
correctness fix requires more bytes, replay all three backends and review the
source change, old and new sizes, negative cases and accepting budgets before
updating a ceiling.

Five controls now dispatch explicitly on purpose. Their applied JuLC ceilings
increased for this source change. Earlier measurements of the controls cannot
be attributed to a compiler improvement.

| Workload | Before | With dispatcher |
| --- | ---: | ---: |
| Mint | 302 | 320 |
| Transfer | 331 | 350 |
| Multisig | 287 | 305 |
| Vesting | 275 | 294 |
| Escrow | 319 | 337 |

Tests include wrong-purpose contexts with otherwise sufficient inputs,
malformed signers and extra escrow fields. The original 131 input cases cover mint amount and token name, recipient totals, all signer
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

## Two CIP-113 probes

The Aiken FLAT programs come from [cardano-foundation/cip113-programmable-tokens](https://github.com/cardano-foundation/cip113-programmable-tokens/tree/e510f0dbdf9f38db95cf7767b842f4607f493b8a/src/programmable-tokens-onchain-aiken/validators)
under the accompanying Apache 2.0 license. To verify them, pass a checkout of
that commit as the first argument to verify.py. The Java fixtures are benchmark
ports. They do not cover the complete programmable token protocol.

The issuance scan visits every policy and token. A valid own entry contributes
one, an invalid own entry contributes two, and foreign entries contribute zero.
All contributions are nonnegative. Exactly one therefore requires exactly one
valid own token and no invalid own entries. The seed input is still required.
Using a single first-policy lookup would lose duplicate entries in host data.
The comparison includes duplicate keys, empty maps and a foreign policy.
This is a source-level option for ledger-shaped data. It makes no general claim
about decoder failure order on malformed nested maps. With a non-byte policy
key mapping to an empty token map alongside a valid entry, neither JuLC port
examines the malformed key and both accept. The upstream script rejects.
This shape is outside ledger inputs.

The base spending script accepts an already validated Credential parameter
as the upstream script does. Only canonical parameters are in scope. Do not
use this as an automatic replacement for a raw Data parameter with on-chain
decoding. Apply and verify the intended credential before deployment.

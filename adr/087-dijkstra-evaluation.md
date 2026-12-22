# ADR-087 — Explicit PV12 evaluation in the Java VM

Proposed for #386, #387, #388 and #389. Extends ADR-030 with a separate experimental target.

## Context and goals

The existing registry stops at PV11. A Dijkstra transaction can run older scripts too.
We need an explicit evaluator target for V1 through V4. This work leaves the PV11
compiler target, optimizations, generated scripts and public-network defaults unchanged.

## Decision and invariants

[Node 11.3.0](https://github.com/IntersectMBO/cardano-node/releases/tag/11.3.0) uses
[ledger 3fba3781](https://github.com/IntersectMBO/cardano-ledger/blob/3fba378154ad704ad9988594c4bc4427b65a6d5b/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxInfo.hs#L497-L515)
and Plutus 1.73.0.0. Its PV12 context translation rejects nonempty starting
account balance intervals (parent key 27) for Plutus V1–V3 with
`StartingAccountBalanceIntervalsNotSupported`. Preserve V4 support for that field.
[The ledger test](https://github.com/IntersectMBO/cardano-ledger/blob/3fba378154ad704ad9988594c4bc4427b65a6d5b/eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/UtxosSpec.hs#L247-L275)
uses a registered account whose balance satisfies the interval. The error is
about the requested Plutus language, independent of the actual balance.

The previous reference was [Musashi W51](https://github.com/input-output-hk/ouroboros-leios/releases/tag/rc-2026w51).
Its [flake lock](https://github.com/input-output-hk/ouroboros-leios/blob/rc-2026w51/flake.lock#L596-L602)
selects node `644be620`, whose [Cabal project](https://github.com/IntersectMBO/cardano-node/blob/644be6202a64dda12d2d622b90a712af0aeccc6d/cabal.project#L194-L204)
pins ledger `8261c3ff482d0c081d332144a2f8d90ddda480d1`. PV12 alone cannot
distinguish this decoder from earlier development networks.

The published x86_64 Linux release archive has SHA-256
`bb5831f5ba0356a8104417ee7984c8a630b96dc921eb48eb72ac86aa27b4eba4`.
Its `bin/cardano-node` contains GHC package IDs for cardano-ledger-binary
1.10.2.0, cardano-ledger-dijkstra 0.6.0.0 and plutus-core, plutus-ledger-api
and plutus-tx 1.73.0.0. The [1.71.0.0 comment](https://github.com/IntersectMBO/cardano-node/blob/644be6202a64dda12d2d622b90a712af0aeccc6d/cabal.project#L83-L95)
describes a GHC compatibility constraint. The release archive omits Cabal's
`plan.json`. Recheck the linked versions without running the node with
`tar -xOf cardano-node-leios-x86_64-linux.tar.gz bin/cardano-node | strings | grep -Eo '(plutus-core|plutus-ledger-api|plutus-tx|cardano-ledger-binary|cardano-ledger-dijkstra)-[0-9.]+' | sort -u`.

The [official corpus](../julc-vm-java/src/test/resources/conformance-pv12/README.md)
uses Plutus 1.73.0.0. All 369 V4 coefficients in the historical Musashi
fixture match the [W51 genesis](https://github.com/input-output-hk/ouroboros-leios/blob/rc-2026w51/testnet/config/dijkstra-genesis.json#L24).
Use network-supplied prices for estimates.

Keep ADR-030's pin and tests through PV11. An explicit PV12
profile selects F for V1/V2 and G for V3/V4. Each configured vector belongs to a language
and protocol major. Preserve the original V1 and V2 parameter order, then append batch 7
in ParamName order. V3 and V4 share a layout and retain separate configurations.
Cost vector length cannot select a target. The W49 prototype and the development table
can have different parameter counts. Preserve the existing padding and warning contract.
Reject later protocol majors and V4 before PV12.

At decoding, apply the target's feature and remainder rules. At evaluation, require
an available program version, full scope checking at PV12 and both PV12 and UPLC 1.2.0
for matching Data.Constr. Keep raw CEK results visible to tools. The ledger adapter owns
the unit result rule for V3/V4. Backends without these rules must decline PV12.

## Alternatives and risks

Aliasing V4 to V3 loses target identity and risks charging the wrong vector. Enabling
features from the maximum FLAT tag could admit later programs before the fork.
A short vector may put a builtin outside a realistic budget. Do not infer a new
coefficient or claim parity from a successful parse.

## Milestones and verification

1. Extend julc-core, julc-vm and the client script decoder. Test both activation boundaries.
2. Extend julc-vm-java with scope, Data case, batch 7, costing and profile-specific budgets.
   Exercise configured and default models, stepping and old profiles. Guard other providers.
3. Qualify per-body contexts and transaction estimation in julc-cardano-client-lib (#388).
4. Compare independent pinned Haskell results and budgets (#389) before release.

The compiler and tools only need exhaustive enum handling for an evaluation target.
Independent node-generated argument and budget coverage and the final hard fork
parameters remain open. This ADR makes no release parity claim.

## Estimation contract

For PV12 use the ordered protocol parameter vectors keyed by PlutusV1 through
PlutusV4. The evaluator requires a vector for each language it runs. A change of
protocol version discards the previous provider.

Collect available scripts across each PV12 batch according to
[`getDijkstraScriptsProvided`](https://github.com/IntersectMBO/cardano-ledger/blob/8261c3ff482d0c081d332144a2f8d90ddda480d1/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/UTxO.hs#L212-L235).
A parent or child can use a witness or an output reference script from any
member, including a later sibling without redeemers. Include the parent's
collateral return even when the output will never be created. Restrict supplier
lookups to hashes advertised by spending or reference inputs of the batch and
verify the returned script hash. A body-local search misses shared scripts.
Using every UTxO passed by the caller would admit unrelated scripts.
Within one PV12 evaluation call, reuse the first successfully verified and
decoded script for each ledger hash. The hash covers the language and the
batch uses one protocol version. A later call resolves its own scripts,
including fresh supplier lookups. Keep contexts, datum and redeemer lookup,
VM execution, results and budgets separate for each member and redeemer.

W51 [`decodeBytes`](https://github.com/IntersectMBO/cardano-ledger/blob/8261c3ff482d0c081d332144a2f8d90ddda480d1/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs#L358-L362)
and [`decodeByteArray`](https://github.com/IntersectMBO/cardano-ledger/blob/8261c3ff482d0c081d332144a2f8d90ddda480d1/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs#L1383-L1385)
require definite byte strings for the tag-24 reference payload, Plutus
bytes and native key hashes, including nested native scripts. Apply these
checks to regular outputs and the parent's collateral return even when
a member has no redeemers. Preserve legal indefinite containers, original
body and native script bytes, and the separate inner SerialisedScript check.
Do not use the older W49 chunk exception for W51.

Build a Plutus view for each executing member. Only a
[top-level guarding redeemer](https://github.com/IntersectMBO/cardano-ledger/blob/8261c3ff482d0c081d332144a2f8d90ddda480d1/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxInfo.hs#L790-L851)
also requires every child's V4 view. A witness-only sibling with a Byron
output can supply a child guard, but its translation error must propagate
when a parent guard needs that view. In the
[batch summary](https://github.com/IntersectMBO/cardano-ledger/blob/8261c3ff482d0c081d332144a2f8d90ddda480d1/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxInfo.hs#L863-L913),
fold children in order, then the parent. The
[last vote for each voter and action wins](https://github.com/IntersectMBO/cardano-ledger/blob/8261c3ff482d0c081d332144a2f8d90ddda480d1/eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Procedures.hs#L440-L443).
Sum withdrawals, direct deposits and donations. Separate positive mints
from negative burns before summing, intersect validity intervals and keep
the first available current treasury amount.

Use `JulcScriptAdapter.toPlutusV4Script(program)` to choose a V4 witness explicitly.
Use `JulcTransactionEvaluator.evaluateDijkstra(bytes, inputs)` for a complete batch.
Supply the UTxO view before the batch. The returned `BodyEstimate` carries the
hash of the original body, a zero-based child index (empty for the parent), and
the CCL result with purpose, index and ExUnits. Children precede the parent.
The ordinary `evaluateTx` API supports standalone V4 and rejects key 23 before
checking the parent's redeemers. Estimation uses the transaction maximum.
Callers still need ledger validation, including declared budgets.

Tested with CCL 0.8.0-pre8 and a local build of bloxbean/cardano-client-lib#774
at 2ac804b1. To repeat against that local build, publish the CCL modules first.

```sh
./gradlew -PcardanoClientLibVersion=0.8.0-pre9-dijkstra-writer-SNAPSHOT \
  :julc-cardano-client-lib:test :julc-vm:test :julc-vm-java:test
```

The guard layout checks in LedgerParityTest use hand-constructed expected data.
The constant-unit budget checks use a synthetic all-ones vector. Both are regression
checks. Independent node-generated V4 arguments and per-body ExUnits remain a
release requirement under #389.

## Ledger argument preparation

`JulcTransactionEvaluator.dijkstraArguments` in `julc-cardano-client-lib` accepts
the original batch bytes, resolved inputs, slot configuration and a map from
lowercase script hash to language. It shares the estimator’s member walk and
V1–V4 argument encoders. It returns one vector per redeemer with the original
body ID, optional child index, purpose, pointer index and hash. Incomplete
translation fails the call before the consumer executes any script.

This API lets a ledger reuse the encoders with its own batch-wide witness
resolution. The ledger must independently verify every pointer and hash, select
the matching protocol cost model and enforce the declared per-redeemer budget
and result type. An estimate uses the transaction maximum and cannot establish
that a declared budget suffices. No compiler stages or VM defaults change.
Test all four minting argument shapes, repeated guard pointers in siblings,
missing languages and guard datum failures. Independent differential vectors
remain a release requirement.

### Optional governance parameters

[Both V3 and V4](https://github.com/IntersectMBO/cardano-ledger/blob/3fba378154ad704ad9988594c4bc4427b65a6d5b/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxInfo.hs#L578-L582)
use the ledger's `ToPlutusData` for parameter changes. Omit absent keys.
For `maxPledgeLeverage` (38) and `perasBootstrapRound` (53), preserve the
[inner StrictMaybe](https://github.com/IntersectMBO/cardano-ledger/blob/3fba378154ad704ad9988594c4bc4427b65a6d5b/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/ToPlutusData.hs#L60-L62).
A supplied value becomes `Constr 0 [value]` and an explicit clear becomes
`Constr 1 []`. Apply this only at the top level of the update. Nested cost
model keys identify languages.

## Pointer addresses

The W49 Imp replay in bloxbean/yano#239 exposed 19 V1–V3 argument differences.
Translate a pointer address to `StakingPtr slot txIndex certIndex` before
building any transaction context. Apply the ledger's Word32 and Word16 bounds
before narrowing. An out-of-range component normalizes the entire tuple to
zero. Plutus V4 reports `PointerPresentInOutput` during context collection.
This changes the address conversion shared by the estimator and the argument
API. Compiler output and the VM remain unchanged.

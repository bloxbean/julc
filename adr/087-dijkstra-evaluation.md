# ADR-087 — Explicit PV12 evaluation in the Java VM

Proposed for #386, #387, #388 and #389. Extends ADR-030 with a separate experimental target.

## Context and goals

The existing registry stops at PV11. A Dijkstra transaction can run older scripts too.
We need an explicit evaluator target for V1 through V4. This work leaves the PV11
compiler target, optimizations, generated scripts and public-network defaults unchanged.

## Decision and invariants

Use [Plutus 59be1926](https://github.com/IntersectMBO/plutus/tree/59be1926a1d216e2e95fb64a74029624ada9d97e)
as the development reference. Keep ADR-030's pin and tests through PV11. An explicit PV12
profile selects F for V1/V2 and G for V3/V4. Each configured vector belongs to a language
and protocol major. Preserve the original V1 and V2 parameter order, then append batch 7
in ParamName order. V3 and V4 share a layout and retain separate configurations.
Cost vector length cannot select a target. The w49 prototype and the development table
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
The release node pin, independent estimator coverage and applicability of the development
vectors to the final hard fork remain open. This ADR makes no release parity claim.

## Estimation contract

For PV12 use the ordered protocol parameter vectors keyed by PlutusV1 through
PlutusV4. The evaluator requires a vector for each language it runs. A change of
protocol version discards the previous provider.

Collect available scripts across each PV12 batch according to
[`getDijkstraScriptsProvided`](https://github.com/IntersectMBO/cardano-ledger/blob/7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/UTxO.hs#L212-L235).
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

At PV12 the ledger accepts chunked byte strings for the tag-24 reference
payload, Plutus bytes and native key hashes. See the pinned
[`decodeBytes`](https://github.com/IntersectMBO/cardano-ledger/blob/7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs#L359-L364)
and [`decodeByteArray`](https://github.com/IntersectMBO/cardano-ledger/blob/7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs#L1388-L1394).
Keep definite lengths through PV11. Hash the language byte followed by the
joined Plutus payload or the original encoded native script. Preserve original
body bytes for transaction IDs. The inner Plutus SerialisedScript decoder
still requires a definite byte string.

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

## Pointer addresses

The W49 Imp replay in bloxbean/yano#239 exposed 19 V1–V3 argument differences.
Translate a pointer address to `StakingPtr slot txIndex certIndex` before
building any transaction context. Apply the ledger's Word32 and Word16 bounds
before narrowing. An out-of-range component normalizes the entire tuple to
zero. Plutus V4 reports `PointerPresentInOutput` during context collection.
This changes the address conversion shared by the estimator and the argument
API. Compiler output and the VM remain unchanged.

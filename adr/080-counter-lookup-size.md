# ADR-080 – Opt-in source patterns for smaller validators

Proposed · [#356](https://github.com/bloxbean/julc/issues/356) · follows the opt-in profile in [#357](https://github.com/bloxbean/julc/pull/357)

## Context and current behavior

The historical PlainCounter fixture is a poor parity gate. Its Aiken version hashes
the serialised seed and consumes a typed spending datum. Its Java version hashes
the transaction id and two index bytes and reads the resolved input's inline datum.
Keep that benchmark. A second pair uses the latter token derivation, requires the
script payment credential on spend and checks the supplied State at the boundary.

The compact profile still emits separate searches for different views of a Value.
A while loop carrying a cursor and a result can pack and unpack both as Data each
iteration. The mint and spend handlers also scan the same kind of input list.

## Goals and non-goals

Measure each source change against the aligned pair, targeting at most 105% of the
Aiken FLAT length. Offer useful shared operations to other validators. This is one
case study. No automatic loop transformation, new target, default change, general
equivalence claim, or change to any existing method's implementation.

## Decision and invariants

Use a separate on-chain library, CompactLookupLib. Adding even unused methods
to ValuesLib changed the control's NONE script from 22,798 to 22,994 bytes and
its source-map output as well. Those paths retain unused bindings. Preserve
existing classes unchanged and keep the new source out of their import graph. Adoption is a source
change. Keep each step independently measurable.

1. Establish the paired benchmark, including a fixed pre-change JuLC reference.
   Keep checks, handler selection and argument representation unchanged thereafter.
2. Share a policy search and a first-match quantity search across token and ADA
   reads. Missing keys give zero. ADA uses two empty keys wherever they occur.
   Decode only the first matching policy and the first matching quantity.
3. Check every quantity of a token map against the requested integer. An empty
   map satisfies the universal check. A mismatch must not mask a later decode
   failure. This is no proof that a mint or burn occurred.
4. Use one full input search for seed membership and own-input retrieval. Last
   match wins, as in findOwnInput. No match gives an empty Optional. Keep the
   spending purpose check and the caller's required unwrap.

Keep the holder loop. It must count every matching output. Keep strict boundaries,
trace order and failure behavior in the Java pair. Use no assumption of canonical
maps to simplify a search. Reject budget exhaustion as evidence of a rejection.

## Alternatives

Changing ValuesLib.assetOf or findOwnInput in place would change scripts at
historical profiles (ADR-052). An automatic native loop representation would
require proving the checks performed by packing and decoding for every edge
(ADR-079 D2 and D4). Early return after a mismatch changes failure behavior.
Native Value conversion changes the admissible map shapes. None is used here.

## Affected modules and compatibility

The julc-compiler tests compile Java through the normal frontend, PIR and UPLC
pipelines. julc-stdlib supplies the new library. julc-cli lists it for discovery. No changes to the lowering
pipeline, ledger data, VM or profile switches. New source has a new script hash.
Existing callers keep their methods. Keep the historical tests and byte pins.
Recursive searches use JVM call stack off-chain, so measure on-chain and test
the JVM separately. These are experimental operations.

## Milestones and verification

One draft per numbered step. For each, run the counter at PV11_SAFE and compact,
check deterministic raw FLAT, evaluate decoded programs with the pinned PV11
costs and compare outcomes on Java, Truffle and Scalus. Check JuLC failure text
where the VM does not print rewritten terms. Compare Java and Truffle costs.
Require no CPU or memory increase on accepting scenarios against the fixed safe
reference. Report the incremental cost trade-offs separately, including rejects.
Test helpers directly with empty, malformed, duplicate and out-of-order data
where applicable. Recheck old levels and downstream integration before release.

## Risks and open questions

This sample cannot prove all contexts equivalent. The Aiken standard library can
stop earlier and report different errors. Complete builtin failure logs require
the separate Haskell node gate. Does the same approach benefit the other matched
contracts and generated sources? Which helpers merit a stable public API after
measurements on those contracts? Is host recursion acceptable for their inputs?

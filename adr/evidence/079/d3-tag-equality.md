# Proposed amendment to ADR-079 D3 for review with #357

## Context and current behavior

The safe compiler compares a constructor tag with each declared tag by equality. An unknown tag
returns false. The usual wrapper rejects false, but a caller of the generic backend can use the
result in a different way. The proposed dense integer case in revision 11 can fail at dispatch.
Guarding that case with two ordering comparisons also has a counterexample (CX-R45).
The Java VM can receive an artificial Data tag of 2^262143 from a host. Comparing that tag with
zero by lessThanEqualsInteger fails the operand limit. Equality still works. Ledger CBOR cannot
carry this input. This is a compiler equivalence problem even when a normal wrapper rejects both.

## Goals, scope and invariants

Shrink repeated boundary checks while preserving the safe result on all Data, including host
values. Preserve the first failure, traces, field order, arity, tags, primitive validations and
the distinction between false and an evaluation failure. Leave casts, shared decoders, source
maps, the default level and the wire representation alone. No general budget guarantee is implied.

## Proposed decision and alternatives

Keep the existing equality tests for every sum, Bool and Optional. Replace only the type
dispatcher with functions for eligible roots and read constructor fields with list case.
Retain headList on a missing field for the original failure and log. Keep the entire dispatcher
on mutually recursive roots or duplicate tags. Compare the final encoded candidates and keep
the original on a tie, growth or ineligibility. Do not use the I4 exception.

An unchecked integer case changes failure behavior. A range guard introduces a new operand
limit. Excluding host inputs would weaken the invariant. Omitting checks on unused fields
changes the accepted input language. All four alternatives are rejected.

## Affected modules, compatibility and risks

The compiler changes strict entry checks in PIR and candidate selection in the backend for
PV11_COMPACT. The e2e tests compare ledger logs. Existing deployed scripts are unchanged.
Recompilation with this opt-in level may change hashes and execution budgets. Equality chains
can be larger than a case on wide types. The size comparison cannot bound CPU or memory.

## Milestones and verification

1. Isolate both candidates and run the independent reference tests before changing emission.
2. Introduce per-type functions with equality dispatch. Compare outcomes, failure text and logs
   for both compiler routes, including guard contexts, malformed tags and short fields.
3. Measure the size corpus and the matched counter, exercise the budget matrix, then require
   independent review and ledger replay before promotion.

## Open questions

Can a smaller tag dispatch preserve totality without new limits on any supported evaluator?
Can the accepting budget bound be strengthened beyond the measured fixtures?

## Follow-up proposal for #356 — return a matched sum's field result

Currently the function form tests (tag matches AND fields valid) OR remaining variants.
Use a conditional at each equality, returning the field check on a match. A match fixes
the tag of an already decoded pair. Eligibility excludes duplicate tags throughout the
root, so if fields return false all remaining comparisons must also be false. Only pure
projections and total integer equalities on that pair are skipped. A failing field still
fails in place. Unknown tags still reach false. No positional cases or ordering guards.

This change is confined to the D3 candidate in compiler PIR. Keep the existing fallback,
including for duplicates, and the final size comparison. Smaller candidates can now win
on additional scripts, with the hash and cost implications above. Exercise a guard that
accepts false for an overlong matched constructor but observes failures on missing and
ill-typed fields. Rerun the boundary oracle, size corpus, ledger log and budget checks.
The open question about budgets on unmeasured workloads remains.

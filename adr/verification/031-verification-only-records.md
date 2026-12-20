# ADR-031 — Verification-only record roots for inline data

Proposed, 2026-12-15. Extends the [stable DSL](029-milestone-e6-stable-verification-dsl-public-api.md).

## Context and goals

An explicit multi-validator may accept raw Data and decode a record from the resolved
own input. The compiler registry contains the record, but projecting only the datum,
redeemer and parameters excludes it. A builder cannot express the owner's signature
requirement using a decoder for that record. We need a typed view of the actual inline
datum while retaining the exact spending script and its raw public datum.

## Decision and invariants

1. Both DSL commands accept repeatable `--include-type` arguments. Each names a record
   by its exact compiler identity. Close dependencies in deterministic order. Reject
   unknown, ambiguous and duplicate selections. Only the parent selects these roots.
2. Generate typed inline and own-input helpers using the existing schema-1 strict decode,
   option and ledger operations. Missing inputs, missing inline data, wrong constructor,
   wrong arity and malformed fields cannot satisfy a positive existential decode.
   The ledger helper selects the first matching reference. For a different lookup
   order, require unique references explicitly or use a matching property.
3. Reuse the blueprint module's compiler-to-CIP-57 conversion in memory. Validate the
   original interface against its original definitions and check the added record graph
   separately. Reject collisions or inconsistent definitions. Keep the on-disk blueprint,
   compiler, UPLC, parameter list and ledger representation unchanged.
4. Bind the projected graph through the existing schema digest, parent validation and
   certificate. Check the selected bytes and script hash from the observational compile
   again at generation, including the full blueprint digest. Record sorted root IDs
   independently of the closure hash, since a child can also be an explicit root.
   Record the observational compiler target, optimizer and optional cost profile.
   Read the expected deployment bytes before the build can overwrite any outputs.
   Support `--expected-cbor` for external deployment candidates.
   Never equate an unapplied script with an applied deployment.

## Alternatives and compatibility

Automatic projection of every helper makes unrelated types part of every public hash.
A user-provided schema or handwritten Lean decoder loses compiler provenance. Changing
the datum parameter or wrapping the validator changes the subject. The default selection
and canonical DSL v1 stay compatible. This is a new way to select existing types, with
no new node semantics. Arbitrary casts, temporal proofs, ledger validity and solver
completion are outside scope.

## Milestones, risks and validation

- In julc-verification, test root selection, closure, canonical hashes, generated Java
  and post-worker validation against the same projection.
- In julc-blueprint and julc-cli, reuse the schema converter, preserve raw Data, test
  namespace collisions and drift of the selected script, and generate a Lean workspace.
- Exercise compiled multi-purpose fixtures and a downstream project. Check missing
  selection, malformed data, altered artifacts and original release byte identity.
  Record the actual backend outcome separately from workspace generation.

Generated-name collisions and drift between the blueprint and renderer are the main
risks. Reject ambiguous names. A future decision can consider additional root kinds
and deployment-specific parameter application after separate evidence.

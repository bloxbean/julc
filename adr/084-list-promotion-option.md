# ADR-084 — Independent list-to-array promotion

Proposed for #356. Amends the selection rules of ADR-043, ADR-052, ADR-079 and ADR-083.

## Context and goals

COSTED is SAFE with one additional PIR pass, O9. It cannot be selected alongside
COMPACT. Let callers request this pass on either level with one boolean and retain
the ability to reproduce the old outputs. Changing the pass or promoting any
ADR-082 experiment is outside this decision.

## Decision and invariants

- Remove COSTED and its build identifiers. Default to SAFE with promotion off.
  Expose CompilerOptions.setListToArrayPromotion(boolean), listToArrayPromotion
  in Gradle and MCP, -Ajulc.listToArrayPromotion=true in javac and
  --list-to-array-promotion in the CLI.
- Accept true only with SAFE or COMPACT. Reject incompatible levels and malformed
  values. Preserve the target, capability, builtin and provenance checks of ADR-043.
  A disabled O9 rule still takes precedence.
- Snapshot the option in the compilation context and preserve it on each boundary
  fork. Run O9 in its existing PIR position. Compact compares eligible candidates
  against SAFE with the same flag. Source maps skip compact rewrites and preserve
  the requested PIR pass. The flag never enables direct recursion.
- Keep all existing bytes with promotion off. SAFE with promotion on must reproduce
  the old COSTED lowering. Preserve values, acceptance, branch and failure order,
  traces and data encoding. The only additional failure text allowed under O9
  is the documented IndexArray substitution for an invalid promoted index.
- Record the option alongside the base profile even when no site qualifies.
  Applied rules describe actual rewrites. No numeric cost model is required.

## Alternatives, compatibility and risks

A second compact profile duplicates an independent choice. Enabling O9 by default
would impose a conversion proportional to the full list length even on some paths
that never index. An implicit costed alias could hide the new flag in build settings.
Preview callers must migrate to SAFE plus the option. Recheck hashes, addresses
and execution budgets before using rebuilt scripts. Keep the historical evidence
and use the original column names when reading it.

## Stages, modules and verification milestones

1. Change compiler configuration, context, rule gating, reports and corpus recording.
   Replay the frozen compiler, differential and ledger tables without changing them.
2. Wire CLI, MCP, Gradle task inputs and annotation processing. Check defaults,
   malformed settings, cache invalidation and explicit settings.
3. Exercise all four combinations in JVM differential tests and on the VM,
   including invalid indexes, empty loops, traces and boundary decoding.
   Check byte determinism, sizes, budgets, decompilation and opt-out controls.

## Open questions

Any automatic profitability decision needs separate evidence on path-dependent
costs. No new protocol target or guarantee about runtime budgets is introduced.

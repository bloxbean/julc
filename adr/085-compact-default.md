# ADR-085 — Default to COMPACT in preview builds

Proposed for #356. Amends default selection in ADR-052, ADR-079 D1 and M7,
ADR-083 and ADR-084. The existing optimizer and its profile IDs stay unchanged.

## Context and goals

An omitted level currently selects SAFE. The maintainer requested that ordinary
preview builds receive the reviewed script-size optimizations without configuring
each tool. The JuLC replay on #405 reduced aggregate unapplied FLAT size from
61,457 to 49,054 bytes across 64 scripts. All 771 evaluated scenarios preserved
their decisions. Eight other sources did not compile on either version. This
sample establishes neither universal savings nor production readiness.

## Decision and invariants

- Choose COMPACT (pv11-compact-preview1) whenever a caller omits the level.
  Java, the CLI, Gradle, annotation processing and MCP must agree. Keep explicit
  settings and pins exact, including SAFE (pv11-safe). Reject invalid selectors.
- An implicit build must match explicit COMPACT in bytes and provenance. Retain
  SAFE on a tie, when candidates are ineligible and for source maps. Compilation
  errors remain errors. Keep all explicit profiles and frozen evidence intact.
- No pass changes. Preserve argument decoding, evaluation order, failure paths,
  traces, representation and acceptance under ADR-079. List promotion stays off
  by default. Direct recursion and all other experiments require explicit opt-in.
- Propose advancing the default change to this preview instead of waiting for
  an opt-in release as planned by M7. Review that exception explicitly before
  merging. The Blaster suite pins baseline for proof-tool compatibility. Check
  its artifact lock unchanged and keep the outstanding compact proof work
  separate. This change does not claim a compact proof or waive the semantic
  and budget gates.

## Compatibility, alternatives and risks

Recompilation without an explicit level can change script hashes, addresses,
blueprints and budgets. Even a smaller script can cost more on some paths.
Pin safe for the previous default and retain original artifacts and toolchains.
Existing deployed scripts do not change. Keeping SAFE as default delays
automatic size savings. Changing SAFE itself breaks pinned configurations.
Tool-specific defaults would make deployment depend on the build interface.

## Affected modules, milestones and verification

1. Change the shared compiler defaults. Check profile IDs, implicit versus
   explicit compilation, source maps and opt-out across compiler entry points.
2. Test CLI and Gradle artifacts and javac and MCP reporting. Document migration.
3. Run JVM differential, VM, decompiler, verification and regression tests.
   Distinguish historical profile checks from checks of the current default.

## Open questions

When can Blaster cover compact artifacts within its preprocessing budget?
Should a future preview change the compact rule set? That needs a new ID and
a separate review.

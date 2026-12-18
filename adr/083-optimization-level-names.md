# ADR-083 — Separate optimization level names from profile IDs

Status: Proposed. Amends the public naming conventions of ADR-052 and ADR-079 D1.
The experiment gate in ADR-082 remains in force.

## Context and goals

The compiler supports one target, Plutus V3 PV11. Today a user chooses an optimizer by
naming the protocol a second time. The compact preview number also appears in build
configuration. A user choosing a policy needs a short name, while a developer comparing
script hashes needs to identify the exact build. Keep these decisions separate.

## Decision

Offer two primary choices. SAFE is the default. COMPACT starts with SAFE and opts into
the size rules. The other levels remain available for explicit use.

| Java level | Build setting | Current profile ID |
| --- | --- | --- |
| SAFE | safe | pv11-safe |
| COMPACT | compact | pv11-compact-preview1 |
| COSTED | costed | pv11-costed |
| BASELINE | baseline | baseline |
| NONE | none | none |

Java uses the enum directly. The CLI, MCP, annotation processor and Gradle plugin use
the same case-sensitive setting. They also accept the exact ID of a currently available
profile as a pin. An unavailable pin is an error, even when the policy has a successor.
The exact profile lookup stays separate from resolving build settings.

Record the target, resolved profile ID and compiler version from the compilation result
when comparing builds. Retain the full configuration, including experiments and rule
overrides, for reproduction. A level name alone cannot identify the generated script.
There is no change to serialization or artifact formats.

## Invariants and non-goals

- Resolve the target independently and reject unsupported targets. No PV12 target is added.
- For each existing profile, preserve rule selection, order, eligibility checks, cost
  dependencies, source maps, fallback, script bytes, execution and failures.
- Neither primary choice enables direct recursion. Promotion requires separate review,
  JVM and VM differential evidence and a new compact profile ID under ADR-079.
- COSTED remains a separate opt-in. No optimizer or lowering change is in scope.

## Compatibility, alternatives and risks

Rename the preview Java constants directly. Recompile clients after replacing PV11_SAFE,
PV11_COMPACT and PV11_COSTED with SAFE, COMPACT and COSTED. Keeping duplicate Java names
would complicate enum lookup and switches. Using only short names in evidence would
obscure changes between compact previews. Frozen test data keeps its historical keys.
Callers persisting enum names must migrate them. A policy can evolve and recompiling
can change hashes, addresses and budgets. Pin the compiler and retain original scripts.

## Affected modules, milestones and verification

1. Rename levels and migrate compiler, benchmark, decompiler, differential and ledger
   test callers. Check existing byte fixtures without regenerating them.
2. Resolve settings in the compiler configuration shared by Gradle, javac, CLI and MCP.
   Verify all settings against exact profiles, defaults, invalid names and unknown pins.
3. Exercise frontend builds, compact fallback, regression replay and JVM differentials.
   Check that compiler reports and tool output still identify the resolved profile.

## Open questions

A second compiler target will need an explicit mapping from supported target and
level pairs to profiles before that target can be enabled. Whether to promote direct
recursion depends on the independent ADR-082 review.

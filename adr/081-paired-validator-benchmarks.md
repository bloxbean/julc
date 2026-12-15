# ADR-081 — Paired validator benchmarks for #356

Proposed. The existing size corpus measures JuLC against itself. Counter comparisons
cover one workflow. A smaller script with different decisions is a different contract.

## Goal and scope

Compare applied FLAT size and script execution for common V3 workloads under the
same parameters and serialized inputs. Track the one-sided target of at most 105%
of Aiken's bytes. Smaller scripts also meet the target. Do not generalize from these
controlled examples to production contracts, deployment costs or language rankings.

## Decision and invariants

Keep source pairs, locked Aiken inputs and frozen reference programs in compiler
test resources. Run JuLC decisions, local byte ceilings and execution checks in the ordinary
Java test and alternate VM check. Run external decisions and the 105% target
separately with the optional referenceBenchmark task. Review ceiling updates
against the changed predicate and per-path costs first.
Apply parameters before encoding. Require an explicit expected decision on each
side, a unit result for acceptance and consistent JuLC failure logs. Never count
budget exhaustion as rejection. Bound compact bytes per workload and compare
accepting costs to safe on each input. Track the original pool scripts as controls
even if they miss the size target. Retain failure and duplicate cases.

A source optimization is a separately named candidate. It must check the same
predicate over the stated input domain. Maintain distinct reports for the compiler
change, the source change and any change to parameter assumptions. Pin the original
source comparison alongside any faster candidate.

## Alternatives, impact and risks

Averaging ratios can hide a large regression. Live downloads in CI add variability.
External ports with changed business rules need a separate reconciliation process.
Synthetic contexts deliberately isolate predicates and may be impossible transactions.
Finite cases can miss disagreements. The compiler tests exercise frontend, lowering,
encoding and VM execution. No public API, deployed script or default changes here.

## Milestones, verification and open questions

1. Check the nine controls, rebuild Aiken and verify its bytes, exercise three VMs.
2. Compare opt-in pool and token implementations, including late and invalid entries.
3. Revisit thresholds after cost model changes. Which independently reviewed real
   validators should be added once their wire formats and rules agree?

# JuLC compact experiments, 15 December 2026

These historical results predate the review fixes to the benchmark fixtures.
They describe the original inputs only. They cannot validate the revised
transfer, proxy or purpose guards.

* [matrix.tsv](matrix.tsv) gives the raw FLAT hash, length, cases and counts
  of cost increases against ordinary compact for each of 37 variants on
  7d98be0e. Mask bits 1, 2 and 4 enable direct recursion, projection
  preference and loop input. The 37 zero-mask artifacts matched b628a03d.
* [paths.tsv](paths.tsv) joins the two Java VM PV11 cost exports by variant
  and scenario. Ordinary is mask 0. Cumulative is mask 7 at b71ccd4a.
  Selected is mask 7 at 7d98be0e. Each length is repeated for all inputs
  of its variant. Count it once per variant. These are raw program sizes,
  distinct from the applied sizes in the paired tests.

All eight configurations matched decisions, traces and Java failure text
on 539 cases (181 accepting). Between cumulative and selected, aggregate
size fell by another 48 bytes and both costs rose on 65 cases including
19 accepting ones. These inputs have no frequency weights. The two original
pool controls discussed in ADR-082 are outside this set. The tables are
measurement records, not a replay suite. Use the checked-in compiler tests
for reproducible counterexamples and rerun measurements on any changed source.

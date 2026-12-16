# Reviews of ADR-079, 2026-11-30 and 2026-12-01

## r1

Three independent reviews: FB = Claude (Fable), soundness; CL = a second Claude agent, claims and evidence; CX = Codex, senior review. All three asked for changes. Reproduced = run on the Java VM at PV11 or by
the differential harness by the author before revising.

| Finding | What | r2 |
|---|---|---|
| FB1, CL1, CX1 [P0] | D4 loses `mkCons`'s check of identity-encoded variables | Reproduced. D4 leaves the decision |
| FB2 [P1] | D4's proof misses break, branch and join packs | D4 constraint |
| CX2 [P0] | Dropping `equalsByteString v v` accepts 65,537-byte strings | Reproduced. D3 keeps it; V3, V6 |
| CX3 [P0] | A representation fact is not a round-trip theorem (`String` limit, pair universes) | Reproduced. D2 and D4 constraints |
| CX4 [P0] | Re-running the existing fold turns a rejection into an acceptance | Reproduced. D10 runs no existing pass; related finding |
| FB3, CX10 [P1] | D6's literals and branch counts; shifting under floated binders; open terms | Reproduced (`case` out of range). D6 rewritten; definitions are for closed terms |
| FB4, CL5 [P1] | D2 underspecified (parameters, polymorphic builtins, pairs, products) | D2 leaves the decision, with these as requirements |
| FB5, CL6 [P1] | D4: where it decides; the tuple escapes; packers and unpackers differ | Confirmed by the harness (`difftest-D4-hybrid.txt`). D4 constraints |
| CL2, CX5 [P1] | Fail-fast breaks sparse tags; testkits use the check as a value | Reproduced (`boundary-fuzz.txt`, control). `False` stays; guards only |
| CX6 [P1] | r1 stated the wrong check order | I8 states today's; related finding |
| CX7 [P1] | Failure text and location | I4 lists the two changes; V3 checks locations |
| CX8 [P1] | `constrData` folds on bad tags | Reproduced. D9 range |
| CX9 [P1] | D5b can raise a failing run's budget | Reproduced. I5 |
| CX11 [P1] | D7's key ignores forces | Reproduced. D7; mutant |
| CX12 [P1], FB7, CX13 [P1] | O16/O17 interaction; bounds are dynamic | I5, D5 (no forced builtin inlined), D10, V8 |
| CX14 [P1] | Fixed-budget acceptance | I5, Q3 |
| CX15 [P1], FB9 | D8 and D4 break loop provenance; D3 shapes undefined | D8 leaves the decision; D3 rewritten |
| CX16 [P1], FB8 | Termination; I6 against enabling steps; I11 | D10 rounds; I6 per artifact; I11 |
| CX17, FB11, CL20, CL21 | V1, V2, V5 | Rewritten |
| CX18 | Universal three-VM equality cannot hold | V11 |
| CX19, CL10 | Size and report units | I6, D11 |
| CX20 | Frozen tables iterate the levels; D2 had no switch; O16 reads names | D1, I9; D2 leaves |
| CX21 | Decompiler and D9 | D9, M5 |
| FB6, CL24 | "leads", "trivial", "unit", D6's `error` row | Definitions |
| FB10, CL3, CL4, CL7, CL8, CL9, CL15 to CL17, CX22 | Numbers and prototypes did not match the text | All re-measured on prototypes that do; `sizes.tsv` |
| FB12 | Tools at the new level | D1 |
| FB13, CL18, CL19, CL26 to CL28, CL30 | Wording and references | Corrected |
| CL11 | Aiken's failures are decode errors | F6 and evidence |
| CL12 to CL14, CL31, CX23 | Evidence not disclosed or not read | F5, README; M0 classifies |
| CL22, CL23 | Invariants without tests; unjudgeable exits | Each invariant names its verification; M0 to M6 rewritten |
| CL25 | Coverage of the issue | Coverage table |
| CL29 | Tools that take the level | D1 |

## r2, same day, same reviewers

All three asked for changes again: FB14 to FB19, CL32 to CL40, CX24 to CX42. Each reviewer recorded the r1 findings as resolved or said which were not; those are carried by the new findings. Codex and the claims
reviewer ran their own probes and wider fuzzers; the claims reviewer's found no mismatch in r2's rules.

| Finding | What | r3 |
|---|---|---|
| CX24 [P0] | Duplicate tags through `BoundaryPrograms.check`: a nested `Case` fails where today's check recovers | Reproduced (`boundary-fuzz.txt`, control). D3 leaves `check`, and keeps the old checker for duplicate tags |
| CX25 [P1] | I6 picks a smaller script that exhausts an old budget | I5, Q3 before M3, M5 |
| CX26, FB15, CL32 [P1] | Shared checks: placement, cost in loops, a crash in the prototype | D3 covers datum and redeemer roots only |
| CX27 [P1] | D7's representative raises the bound to five steps | Reproduced, fixed: the leading occurrence itself, three steps |
| CX28 [P1] | Check order differs in the generic backend | I8, V3 on both routes |
| CX29 [P1] | A failing `Case` loses its source location | Source-map builds are `PV11_SAFE`'s (I6) |
| CX30 [P1] | The measuring code cut tags to 32 bits | Reproduced, fixed, mutant, re-measured |
| CX31 [P1] | The measuring code compared constants by display text | Reproduced, fixed, mutant, re-measured; D7 says so |
| CX32 [P1] | Closed is not enough: unavailable builtins, ill-typed list constants | Closed **and legal**; D9 checks every element |
| CX33 [P1] | The existing totality table is wrong at PV11, in 31 bytes | Reproduced. I3 uses no table; related finding |
| CX34 [P1], CL36 | V1, V2, V5 observations | Rewritten; I1 defines the observation |
| CX36 [P1] | Dependent root bindings in the decompiler | D9, M5 |
| CX37 [P1] | The composition that ships is not re-verified; unread differences | M6, M0 |
| FB14 [P1] | Stale use counts let D5b duplicate an effect | D5, mutant, directed test |
| CX35 | D5b against O17 | D5's last paragraph |
| CX38, CX39, CX40, CX41, CX42 | Frozen-test instructions; I6's unit; prototype wider than the text; I11; CBOR | V9, D1; I6; prototype fixed and re-measured; I11, V7; Compatibility |
| FB16, FB17, FB18, FB19 | Aliases; force/delay; `constrData` reason; tags in V2 | Definitions; D6; D9; V2 |
| CL33 to CL35, CL37 to CL40 | Evidence narrower or wider than said | Prototype, fuzzers and text aligned; `sizes.tsv` has the missing columns |

## r3 (`bbc4fe7d`, PR #357), same reviewers

FB and CL: **approve** (no open P0 or P1). CX: **changes requested**.

| Finding | What | r4 |
|---|---|---|
| CX43 [P0] | D6 can make an undecodable script decodable | r4 claimed it reproduced, wrongly: its prototype decoded without limits. Reproduced in r5. Eligible program: the encoding must decode, under limits, to the same term |
| CX44 [P1] | D3 can end O17's sharing in another handler's loop | I5: the sharing of `PV11_SAFE` is kept. Codex's run |
| CX45 [P1], CL41, FB20 | I6's fork is after one D3 transformation, and misses routes | I6 |
| CX46 [P1] | Constants equal as FLAT bytes, unequal in the VM | Reproduced. Eligible program; mutant |
| CX47 [P1], FB21 | Composition can exceed M5's budget gate | M6, one cost gate |
| CX48 [P1] | The result oracle cannot tell some results apart | Fixed, with a self-test; I1 |
| CX49 | Scalus prints terms in messages | I4 |
| CX50 | The D3 prototype leaks its mode into shared checks | Fixed. The corpus total and the boundary fuzz are unchanged |
| CX51, FB22, CL43 | D5c's counts; the unused walk | D5: five walks. Fixed in the prototype |
| CX52 | Size conditions left in the fuzzed copy | Removed; rerun |
| CX53 | Decompiler expansion | D9 |
| CX54 | Q3's subset | Q3 |
| FB18 | `constrData`'s reason | V11 checks every limit the rules rely on |
| CL42, CL44 | Counts, labels | Corrected |

CX25 (a budget that fits exactly) stays the maintainer's Q3. CX23's classification stays M0's.

## r4 (`c8cfdf22`), Codex

**Changes requested.** CX44, CX46, CX47, CX49, CX50, CX53 and CX54 resolved; CX43, CX45, CX48, CX51 and CX52 in part.

| Finding | What | r5 |
|---|---|---|
| CX55 [P0] | A BLS literal passes JuLC's decoder and not the ledger's | Directed test and mutant. Eligible program: an allowlist |
| CX56 [P0] | D5 lost "and `V` is trivial" | An editing mistake of r4. Restored; directed test and mutant |
| CX57 [P1] | D3 can make O17 share a value it did not | I5: exactly `PV11_SAFE`'s values. Codex's run |
| CX58 [P1] | `compilePirToProgram` bypasses the optimizer | I6: exempt |
| CX59 [P1] | The decompiler would show no parameters | D9: it refuses |
| CX43, CX48, CX51, CX52 (rest) | Limits in the prototype, display text in the oracle, the unused walk, a size condition left | Corrected and rerun; every size unchanged |

## r5 (`4ae2bc2b`), Codex

**Changes requested,** no P0. All earlier findings resolved in the design's text.

| Finding | What | r6 |
|---|---|---|
| CX60 [P1] | D3's nil branch `error` fails without the ledger log of `headList []` | Confirmed in the Plutus source (`Default/Builtins.hs`, `Builtin/Result.hs`, the CEK machine); no JuLC VM shows it. The branch keeps the failing `headList`. I1, I4, D3, V3, V11, Q5. Costs 6,553 bytes after all rules |
| CX61 [P2] | A Value literal that Plutus rejects passes the prototype's eligibility | Definitions; prototype; four directed programs; a mutant |
| CX62 [P2] | Arrays compared by display text | Every constant compared structurally; self-tests |
| CX63 [P2] | Trace lists joined as text in probes | Each message with its length; self-test |
| CX64 [P2] | The variant without size conditions shared 6 values | 64 |
| CX65 [P3] | V6's count | "All of F5's" |

A form of CX60's fix with one shared thunk per root was measured and not chosen: 704,644 after D3, which is smaller, and 587,846 after all rules, which is larger.

## r6 (`2e61ecd0`), all three

**Approve**: Fable, the claims reviewer and Codex. No open P0 or P1. CX60 to CX65 resolved, CX63's self-test excepted.

| Finding | What | r7 |
|---|---|---|
| FB23 [P2] | "`trace` is the only builtin that logs on success" is unstated | Definitions; D7; M0 pins it |
| FB24 [P2], FB25 [P3] | Why V2, which cannot see failure logs, is enough; budget | I1, V2, V11 |
| CL45 [P2] | The prototype's O17 difference is generalized from one example | Measured by the reviewer: 18 programs, +27 bytes. I5 |
| CL46 [P2] | "The same ledger log" was read and not run | D3, PR |
| CL47 [P2] | Two of the ten mutants are caught by random programs too | F5 |
| CL48 [P2] | Figures without a file | `sizes.tsv`, four study columns |
| CL49 [P3] | Counts of changed forms only, labels, stale lines | F4, F5, README, related findings |
| CX63 (rest) [P2] | The self-test passes with the defect | The pair in the right order |
| CX66 [P2] | An empty list of an ill-kinded type passes the prototype's eligibility | Definitions; prototype; four directed programs; a mutant |

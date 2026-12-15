# ADR-079: Whole-program script size reduction

**Status:** Proposed (2026-12-01), r12. Design only: no compiler, test or build file changes in this PR.
**Date:** 2026-11-30
**Risk class:** correctness-sensitive, **high** as a programme. Each rule states its own class.
**Issue:** [#356](https://github.com/bloxbean/julc/issues/356)
**Measured at:** `b782bf4c` (`v0.1.0-pre22`), Liberica JDK 25.0.4. Evidence: [`adr/evidence/079`](evidence/079/README.md).
**Relates to:** [#151](https://github.com/bloxbean/julc/issues/151); [ADR-076](076-shared-bindings-script-size.md) (O16, O17, and
two of its rejected alternatives); [ADR-052](052-pre17-profile-freeze-and-release-regressions.md) (freeze);
[ADR-032](032-target-aware-pv11-optimization-catalog.md) (catalog); ADR-[034](034-typed-list-case-lowering.md),
[041](041-integer-case-dispatch.md), [042](042-value-conversion-sharing.md), [044](044-projection-sharing.md) (lowering rules);
ADR-[058](058-playground-java-source-debugger.md), [060](060-generated-binder-namespace.md), [074](074-stack-safe-term-walks.md),
[078](078-name-independent-script-bytes.md) (debugging, names, stack, rename gate);
ADR-[062](062-jvm-uplc-semantic-consistency-programme.md), [063](063-differential-jvm-uplc-test-harness.md) (JVM alignment);
[verification ADR-015](verification/015-strict-on-chain-data-boundaries.md) (strict boundaries).

## Summary

- **Proposed:** an opt-in level with five rules, each provable from terms alone: boundary checkers as functions (D3), single-use inlining (D5),
  conditional simplification (D6), leading units (D7), shared closed constants (D9).
- **Measured on 133 validators:** 733,114 → 587,068 bytes (**−19.9%**), every program smaller. `PlainCounter` 2,749 → 2,120, against Aiken's
  1,769 (1.55× → 1.20×), and cheaper on all 12 of its transactions.
- **Not proposed:** native loop state (D4) and the representation proofs it needs (D2, D8). They are the largest remaining saving. Review and the
  harness showed that the obvious design turns rejections into acceptances. Each gets its own ADR, under the constraints recorded here.
- **Existing levels do not change by one byte.**

## Context

### Corpus

133 validators: 67 JOUST examples and 19 JOUST ports of the Cardano Foundation templates (as JOUST generates them), 43 `julc-examples`, 3 CIP-113
validators, and `PlainCounter` (#325). JOUST's are 91.5% of the bytes. Sizes are `UplcFlatEncoder.encodeProgram(...).length`, with source maps
off (the default, `CompilerOptions.java:21`) and no parameters applied.

| Level | Total | `PlainCounter` |
|---|---:|---:|
| `NONE` | 4,472,452 | 22,573 |
| `BASELINE` | 1,086,795 | 4,765 |
| `PV11_SAFE`, O16 and O17 off | 888,557 | 3,862 |
| `PV11_SAFE` | **733,114** | **2,749** |
| `PV11_COSTED` | 733,017 | 2,749 |
| Aiken counter (v1.1.23) | | 1,769 |

### F1. Where the bytes are

- **Loop state.** A loop with two or more accumulators packs them into a list of `Data`, and unpacks and decodes them in the condition, the
  body and after the loop (`Carried.value`, `Carried.unpacked`).
- **Boundary checkers.** Each checked root has one dispatcher over integer type ids (338 in the corpus). Every nested check passes an id and walks a
  chain of `equalsInteger`. Verification ADR-015 asked for "validation functions once per nominal type".
- **Single-use bindings.** 22,766 computations and 4,147 values are bound and read exactly once. The optimizer inlines only variables, constants and builtins.
- **Booleans:** `case (case c F T) A B`, `case c F T`, and conditions over literals.
- **Field walks.** O15 shares whole projections and the field list, not the tails between them.
- **Closed constants.** 18,693 integer constants, and `mkNilData ()` 7,393 times.

### F2. What the proposed rules save

Prototypes of the rules below were run over the corpus, and every result re-encoded (`Strict.java.txt`, `proto-D3.patch.txt`, `sizes.tsv`).

| Step, cumulative | Bytes | Step | Total | `PlainCounter` |
|---|---:|---:|---:|---:|
| `PV11_SAFE` | 733,114 | | | 2,749 |
| D3 boundary checkers | 705,441 | −27,673 | −3.8% | 2,585 |
| D5a, D5c single-use functions, thunks, variables | 671,659 | −33,782 | −8.4% | 2,426 |
| D5b single-use, next evaluated | 650,115 | −21,544 | −11.3% | 2,332 |
| D6 conditionals and errors | 627,518 | −22,597 | −14.4% | 2,234 |
| D7 leading units | 608,334 | −19,184 | −17.0% | 2,211 |
| D9 closed constants | 587,068 | −21,266 | **−19.9%** | **2,120** |

- **These are the prototypes' figures, before D7's four-step condition (r8).** The implementation gives 681,897 after D5, 658,190 after D6 and 638,000 after D7 (−12.97%, `adr/evidence/079/sizes-m3.tsv` in #364); the condition gives up about 1.0% of the corpus.
- Per program: −7.0% to −47.6%. Medians: `julc-examples` −24.1%, JOUST −19.7%, JOUST templates −19.1%. No step grows any program. The largest script goes from 13,143 to 10,815.
- Without D3: 616,456 (−15.9%). No root in the corpus is mutually recursive or has duplicate tags, so D3's fallbacks are measured on nothing.
- **What this is not.** Apart from `PlainCounter`, the optimized corpus programs were re-encoded and checked to be closed, but **not evaluated**. V10 evaluates them.

### F3. Cost

`CounterBenchmarkTest`'s 12 transactions, on the prototypes. All have the outcome and traces they have today, and all cost less CPU and memory.

| CPU | Today | Proposed | Aiken |
|---|---:|---:|---:|
| mint Create | 65,663,291 | 57,582,553 | 46,720,866 |
| mint Burn | 21,727,311 | 19,016,008 | 10,457,021 |
| spend Increment | 69,605,587 | 63,161,155 | 53,519,371 |
| spend Reset | 72,612,468 | 65,875,703 | 56,429,656 |
| spend Close | 56,241,694 | 49,574,709 | 44,451,841 |
| rejected: Create minting 2 | 56,335,088 | 48,596,930 | 16,641,326 |
| rejected: Close without burn | 46,108,896 | 40,231,640 | 33,099,559 |

D9 is the one step that costs some runs more than the step before it: Close, 49,482,924 → 49,574,709. CPU was measured for this contract only.

### F4. What was tried and failed

Two unpublished drafts proposed more, and three independent reviews rejected both. These results decide the scope. Unless marked as read from the code, each was run on the Java VM
(`review-probes.txt`), by the harness or by a fuzzer.

- **Native loop state (D4).** r1 carried a variable bare where its type's encoding is the identity. But packing with `mkCons` rejects an element that
  is not `Data`, and `constr` does not.
  - Carrying every variable bare, 22 pinned divergences, in which the script fails today and Java returns a value, become agreements
    (`difftest-r1-D4-raw.txt`). **The round trip is observable.** Agreeing with Java is welcome, but not as a side effect of a size rule (Q2).
  - Encoding each variable as today, and keeping the list where the encoding checks nothing, removes all 22. One property test then fails: for a nested loop, the code that packs and the code
    that unpacks decide separately, and differ (`difftest-D4-hybrid.txt`).
  - A tuple also leaves the loop as the value of a `void` method's last statement, and passes through join functions and `if` results (read from the code).
  - A loop-carried `String` over 65,536 bytes fails today at `decodeUtf8`, and not when carried bare.
- **PV11 operand limits.** At PV11 `EqualsByteString` and `DecodeUtf8` reject operands over 65,536 bytes, and `LessThanInteger`, `AddInteger` and others reject integers of 2^262143 and above.
  - A checker's `equalsByteString v v` is therefore **not** redundant: without it, a boundary that rejects a 65,537-byte string accepts it. r1 dropped it.
  - The **existing** constant fold and purity analysis do not know these limits or the builtins' own (`sliceByteString` takes `Int64` indices). A compact phase that re-runs them after inlining
    turns a rejection into an acceptance. This is why D10 runs none of them. They are wrong today too: see the related findings.
- **Fail-fast checkers.** A failed alternative of a sum with sparse tags means "try the next". r1 made it fail, rejecting every constructor but the first.
- **Leading units (D7).** The first prototype lifted a unit above the binder it reads, and the differential harness caught it. Its key ignored forces, merging
  `force headList` with an over-forced `headList`, and compared constants by display text, merging different strings.
- **Checkers in loops and shared checkers (D3).** A checked cast's checker is bound once around the program. Functions bound around each cast instead cost 278,860,066 CPU against 130,025,766 in a loop over a 33-alternative sum
  (Codex's run, not in this folder). A sum with duplicate tags, which the generic backend's public API admits, recovers from a failed first alternative, and a nested `Case` does not.
- **A failure without its log (D3).** r1 to r5 put `error` in a field read's nil branch. Plutus's `headList []` writes "Expected a non-empty list but got an empty one" to the log before it fails (`Builtins.hs`, `Result.hs`, the CEK machine, at `f92b7d7d`; read), and `error` writes nothing. JuLC's Java VM writes neither, so none of these tests could have found it: Codex found it by reading.
- **Stale use counts (D5).** One walk that substitutes and reads counts taken before it can duplicate a trace.
- **Undecodable scripts (D6).** A dead branch with a 1,025-field `constr` makes a script the ledger cannot decode. Dropping the branch made one it can. So does dropping a branch with a BLS literal, which JuLC's decoder accepts and Plutus's does not. A string constant with a lone surrogate changes when it is encoded. An empty list of an ill-kinded type passes JuLC's decoder too. (Run in the UPLC fuzzer; that Plutus rejects them is read.)
- **Sharing across handlers (D3).** O17 counts repeated forced builtins over the whole script. Fewer of them in one handler's checker can end their sharing in another's loop: 101,966,828 to 105,966,828 CPU over 128 elements. More fixpoints in a checker can start sharing one, which every handler pays for: 474,916 to 522,916 CPU on a branch that checks nothing (both Codex's runs).

### F5. Evidence for the rules as now written

None of this approves an implementation. It shows that the rules' text can be tested, and that the tests find errors.

- **Differential harness** (`:julc-difftest:test`, D3, D5, D6, D7 and D9 in the compiler): 2,264 of 2,265 executed tests pass. The exception is the frozen byte table
  (`Adr068SwitchCorpusOnJavacTest`): 282 differences, at the two levels where the rules ran; the 60 that its message lists are bytes. The deep-program tests were excluded, since the prototype is quadratic. The harness runs methods, so it does not reach D3.
- **UPLC fuzz.** 40,000 programs for each of eight rule sets, with no size condition: random, effectful, some ill-typed, with recursion, `constr` and `case`, `constrData`, pairs, strings and operand limits, and 24 directed programs, the reviewers' counterexamples among them. No difference in outcome, traces or result, where constants are compared structurally, constructors by tag and fields,
  and functions and thunks by use, to depth 3; and no ineligible program changed. 28 mutants are all caught, nine only by the directed programs, so V5 must catch those with random ones. The mutant that drops D9's element check drops eligibility with it, which alone makes the check redundant.
- **Boundary fuzz.** 184,521 pairs of a random type and a `Data` value, three quarters mutated, 112,613 of them through the two entry forms D3 changes: no difference in the answer. Of the 63,735 pairs these two forms reject, 62,115 fail with the same text, 6,695 of them a short list's `headList`, and 1,620 are undeclared dense tags, I4's exception. Nor with duplicate tags (183,555, of which 1,440 dense tags). The controls differ: r1's D3 on 3,252, r2's on 4 of the duplicate-tag pairs.
- **Compiler suite**, on r1's prototype only: 4,933 of 5,717 tests pass. 765 failures compare frozen tables that include bytes, and say nothing either way. The other 19 are byte pins, size
  pins and structural checks by their messages. One of them, `LibraryTieOrderFixturesTest.evaluationsMatchPre21`, compares evaluations, whose results include unapplied functions; it was **not**
  resolved. M0 classifies every one by observation, and all 282 of the harness's.

### F6. Aiken

- `aiken uplc shrink` v1.1.23 cannot read JuLC's PV11 output: 108 programs stop at `Case` ("not yet implemented", `shrinker.rs:1320`), and 25 fail to decode, where the message survives in 16 and names
  a PV11 builtin it does not know.
- On `BASELINE` output, which has no `Case`, it optimizes 108 programs, 726,788 → 595,964 (−18.0%). `PV11_SAFE`, which is JuLC's lowering and passes, gives 482,660 for the same programs. So
  these passes are not a shortcut. Which of them account for the 18%, and what the output does at run time, was not measured.
- The issue pins a later, unreleased commit (`b298f3fe`). Building an adapter from it was not permitted in this environment.
- **Templates.** The Cardano Foundation templates exist in Aiken and as `julc-examples` ports, with **different checks**. Over 22 pairs: Aiken 27,378, JuLC today 28,123, proposed 21,444. This is
  context and not a benchmark.
- The issue's 8 KB against 15 KB case could **not** be reproduced: its sources are not public (Q4).

## Goals

- Smaller scripts for ordinary Java and for generated contracts, with no change in what they do.
- Rules proven, switchable, tested and reviewed one by one.
- Differential alignment with the JVM at least as good after every milestone as before it.

## Non-goals

- **Changing what a script accepts, returns or traces**, in either direction, whatever it saves.
- **Weakening the strict boundary**, or assuming that ledger data is well formed.
- **Removing traces.** An opt-in silent build would be a separate ADR.
- **JOUST's generated code**, which is most of the corpus and can shrink in its own repository.
- **Aiken's optimizer** as a dependency.

## Definitions

- **Eligible program.** The `PV11_SAFE` result, when the **ledger's** deserializer accepts it. JuLC's decoder alone is not that. The result is eligible if all hold, and nothing is rewritten otherwise:
  - it is closed, and `UplcTargetValidator` accepts it;
  - its FLAT encoding decodes under the target's limits (32 nodes in a constant's type, 1,024 fields in a `constr`) to the same term and equal constants;
  - every constant, at any depth and in its type too, is in an **allowlist**: integer, byte string, string, unit, Boolean, `Data`, and lists, pairs, arrays and Values of these. BLS elements are not: Plutus has no literals of them (ADR-033 D9). A type that is added to the language is not on the list until it is added here;
  - a Value in it is one Plutus decodes and JuLC's decoder does not check: in normal form (keys strictly ascending, no empty entry, no zero quantity), keys of at most 32 bytes, quantities in signed 128 bits;
  - its type is well-kinded, whatever it contains: an empty list whose element type is a bare `list` is not a constant;
  - its constants are within limits of JuLC's own, which the ledger does not have: `Data` nested at most 64 deep, a constant at most 64 high, a type of at most 256 nodes, and a size of at most 4,000,000 for all constants, counting their parts, payload bytes and type nodes. They are measured before anything recurses through a constant, so that eligibility depends on neither the stack nor unbounded time (I9, I11). A program beyond them keeps `PV11_SAFE`'s bytes, and its report gives no sizes.

  Eligibility is per candidate: each candidate I6 compares is checked, D3's on its optimizer output before the rules run on it. An ineligible `PV11_SAFE` result is emitted whatever the others are. The output that is chosen passes the same check. M0 pins each limit and the allowlist against the Plutus source, and the node gate runs a rejected example of each.
- **Builtin, with its forces.** `force^n (builtin b)`, or an **alias**: a variable whose binder is a `let` whose value is `force^m (builtin b)`, under further forces, which add up. Aliases are resolved by declaration. A `lam` parameter is never one. Below, "builtin" includes aliases, and `trace` stays excluded through them.
- **Trivial term:** a variable, constant, `lam` or `delay`; a builtin forced at most its type arity; a builtin forced exactly its type arity and applied to fewer trivial arguments than its value arity; a `constr` of trivial fields. Evaluating one succeeds, with no effect.
- **Logging builtin:** one that can write to the log when it **succeeds**. `trace` is the only one at `f92b7d7d` (read: every other `emit` in `Default/Builtins.hs`, `Bitwise.hs` and `Crypto/Utils.hs` is followed by a failure). D7's and D9's omissions rest on this, so M0 pins the list against the Plutus source as it pins the operand limits, and a builtin that is added is logging until it is on it.
- **`t` leads `B`** (ADR-042's rule, on UPLC): `B` is `t`; or `B` is an application and `t` leads its function, or its function is trivial and `t` leads its argument, or `B` is `[(\y. C) A]` with `A` trivial and `t` leads
  `C`; or `B` is `force C`, or a `case` on `C`, and `t` leads `C`; or `B` is a `constr`, `t` leads a field and the fields before it are trivial. Nothing leads a `lam`, a `delay` or a branch.
- **Effectful step:** every saturated builtin call, `trace`, `error`, and any step that gets stuck. No table of total builtins is trusted: JuLC's own is wrong at PV11 (related findings).
- **Proven Boolean**, on UPLC, from the term alone: a Boolean constant; a saturated, exactly forced builtin of `BooleanProof.returnsBoolean`; a two-branch `case` whose branches both are; a `let` whose body is.

## Invariants

- **I1. Same observations.** For every program and every `Data` input, well formed or not, with an unbounded budget: the compact program and the `PV11_SAFE` program both return, both fail or both diverge, with the same
  traces: everything in the ledger's log, which is what `trace` writes **and what a failing builtin writes** (Plutus logs `headList`'s reason before it fails). JuLC's Java and Truffle VMs do not produce the second kind (related findings), so a step that can fail is never replaced by one that fails differently. A failing builtin's log line depends only on the builtin and its arguments (the CEK does not log the cause), so the same final failing step gives the same line. `error`, `case` and the machine's own failures write nothing. A line can be lost to an exhausted budget, which is outside this invariant. A constant result is the same constant. A function, `delay` or `constr` result is compared by applying, forcing and matching it, in every way and to any depth. This ADR defines that observation, since ADR-063 has none; a test bounds the depth, compares constants structurally and constructors by tag and fields, and first shows that it tells known-different results apart. *(V2, V4, V5)*
- **I2. No acceptance change in either direction** with an unbounded budget. Gated apart from I1. *(V3, V4, V10)*
- **I3. Same effects in the same order.** The compact run performs the effectful steps of the `PV11_SAFE` run, in order, except that D7 omits a repetition of a call that already succeeded with the same arguments, D9 performs its three folded constructions at compile time, and D3 replaces
  a checker's steps under I8. *(V2)*
- **I4. Failure text** of the Java and Truffle VMs is unchanged. Unknown tags return false wherever the safe checker returns false. A VM that prints terms in its messages, as Scalus does, prints the rewritten ones. Source-map builds are `PV11_SAFE`'s, so every reported location is today's. *(V3)*
- **I5. Budget**, against the same program at `PV11_SAFE`, per evaluation and not per occurrence in the text. *(V8)*
  - D5a and D5c save three steps each time the binding is evaluated and cost nothing. D5b saves three where `V` succeeds. Where `V` fails or diverges, the trivial steps before `x` are now paid first: a number fixed by the term.
  - D6 never adds a step.
  - For each unit it binds, D7 adds three steps each time the scope is evaluated and no other occurrence is reached, and none otherwise: each further occurrence that is reached saves at least three (D7's four-step condition). Two units bound at one scope add six. In a loop body that is per iteration. The bound needs the value bound to be a copy of the **leading occurrence itself**.
  - D9 adds `2 + v + k(1 − v)` steps to a run that reads a value of `v` steps `k` times: at most three for each shared constant, function or thunk, once per run.
  - D3 runs at most once per root and per run. It adds three steps for each shared non-recursive checker and a fixed number for each recursive one, and removes an id, a chain and an equality per check. It does not change another handler's cost: O17 (and O16) share in D3's program **exactly** the values they share in `PV11_SAFE`'s that still occur: none less, whatever is left of its count, and none more, since a new root binding is paid by every handler. The guarantee is at O17's output, before D9, which may share at the root what occurs twice. The prototype does not do this. Codex measured both directions on programs of its own. On the corpus 18 programs differ from the rule (nine gain `ifThenElse`, nine lose a value), and the claims reviewer's corrected totals are 705,465 after D3 and 587,095 after all rules: 27 bytes, at most nine in a program.
  - **So an accepting run can cost more** with D3, D7 or D9, and a transaction that fits the limits exactly could stop fitting. Codex's probe: a D9 that takes a script from 227 to 127 bytes takes one path from 265,177 to 313,177 CPU. D5 and D6 never raise an accepting run. The maintainer accepted this on 2026-12-01 (Q3), with the cost gate below.
- **I6. Size, per artifact.** A compilation attributes its sources and lowers its method bodies **once**: a caller's lookup is asked as often as at `PV11_SAFE`. The compiler returns the **complete** result whose FLAT encoding is the smallest of the candidates, `PV11_SAFE`'s on a tie or if no other is eligible. *(V8)*
  - Candidates that differ only in rules applied to the finished program (D5, D6, D7, D9) share that one lowering: `PirBackend` applies the rules to `PV11_SAFE`'s program and chooses. Diagnostics, parameters, PIR, provenance and the optimizer's report are common to both. The compact report records both sizes and the compact candidate's steps, whichever is emitted.
  - A rule that lowers differently (D3) adds a candidate. It forks below the frontend, where the entry points are still untransformed: in `JavacCompilation` before `strictEntrypoint` embeds a record root's checker, and before the wrapper in `CompilerBackend` and `ValidatorCompiler`. A fork at the wrapper would already hold D3's record checker. Each candidate has its own rule report, log and binder provenance, and only the chosen one's reach the caller. No candidate re-runs attribution, the lowering of bodies or a lookup. The candidates are `PV11_SAFE`, the rules without D3, and the rules with D3; a tie goes to the earlier.
  - Everything else (`compileMethod`, library exports, `BoundaryPrograms`, functions) has no D3, and chooses in `PirBackend`, between the optimizer's result with and without the compact phase.
  - A route whose `PV11_SAFE` result does not come from the optimizer is exempt, and gives at this level what it gives today. `JulcCompiler.compilePirToProgram` is one. M0 lists every public route and pins its class: `CHOICE` (chooses in `PirBackend`), `EXEMPT`, or `NONE` (compiles nothing). M4a adds the routes D3 forks and the safe-only ones (source maps, debugging).
  - A source-map build at the level has `PV11_SAFE`'s program, source map and debug positions. Reports name the requested level.
- **I7. `NONE`, `BASELINE`, `PV11_SAFE`, `PV11_COSTED`** keep their bytes, budgets, reports and diagnostics, with and without source maps. The list of known levels in the unknown-level diagnostic is the one exception. *(V9)*
- **I8. Strict boundary.** `strict-data-v1` accepts and rejects exactly the same `Data`, operand limits included. D3 changes what is inside a check and **never where it runs**. Today's order differs by entry point, and each stays:
  a Java validator with two record roots checks the redeemer's first, and after its static initializers; the generic backend's `ValidatorCompiler` checks the datum's first. *(V3)*
- **I9. Determinism.** No new rule reads a name, a hash order or a clock. O16 still reads method binders, as ADR-076 says, and ADR-078's measured rename gate keeps passing. *(V7, V10)*
- **I10. Hygiene and provenance.** ADR-060 names. No rule here runs in a source-map build, so positions, locals and failure locations are `PV11_SAFE`'s. *(V7)*
- **I11. Stack and time.** Every walk is stack-safe, and the phase does a bounded number of linear walks. D9 shares at most 64 values. D3's type graph is walked once per root. *(V7)*
- **I12. Terms are the only evidence.** No declared type, cast, annotation or name is evidence of a runtime value. *(V6)*

## Decision

### D1. An opt-in level, `pv11-compact-preview1`

*Risk: low.*

ADR-052 requires new byte-changing optimizations "behind a separately named/versioned opt-in configuration with its own design decision", and ADR-062 P6 an opt-in release before a default.
- `OptimizationLevel.PV11_COMPACT`, ID `pv11-compact-preview1`: `PV11_SAFE` plus D3, D5, D6, D7 and D9. Not `PV11_COSTED`'s O9. A change of its output between releases takes a new number.
- Each rule has an ID and can be disabled at this level. With all of them disabled, the output is `PV11_SAFE`'s. At other levels these IDs are rejected as unknown IDs are today.
- Tools that take a level by ID accept it: the compiler API, annotation processor, Gradle plugin, CLI and its MCP tools. Others are listed at M0.
- `julc verify`, the Blaster fixtures and the decompiler refuse output of this level, or report what they do not recognize, until they are taught it. None guesses.
- Test tables that iterate `OptimizationLevel.values()` against frozen rows iterate the historical levels instead. No expected row is edited.
- Promotion to the default is a separate decision (Q1).

### D3. Boundary checkers are functions (`pv11.o18.boundary-functions`)

*Risk: high (security boundary). −3.8%.*

- **Scope: datum and redeemer roots only,** through `checkPrepared` (`ValidatorWrapper`) and `checkRecordComponents` (`StrictRecordEntrypoint`). Each runs at most once per root and per run. `check`, `checkShared` and `bindShared`, used by checked casts, library decoders, `BoundaryPrograms` and the testkits, keep today's form.
- **Shape.** Each type reachable from the root has one function from `Data` to `Bool`, bound children first, around the root's check. No ids, no dispatcher. A self-recursive type is a fixpoint.
  The root keeps today's dispatcher **whole** if any two of its types reach each other (a list, optional or map of a type that reaches it back counts, so most recursive types do), or if any sum in it has duplicate tags.
- **Bodies.**
  - Fields, in order, by one list `Case` each. The list is `unConstrData`'s second component, taken by the same checker, so it is a list by construction. Its nil branch is **today's failing read, `headList` of that list**, so a short list fails with the same text and, by the Plutus source, the same ledger log (read; V3 and V11 run it). `error` there would be 8,848 bytes smaller on the corpus after D3 (6,553 after all rules), and fails without the log.
  - Keep the tag equality chain for every sum in declaration order. Only the fields of the matched constructor are checked. No match returns false.
  - `Integer` keeps `unIData` and `equalsInteger v v`. [Plutus f92b7d7d](https://github.com/IntersectMBO/plutus/blob/f92b7d7d/plutus-core/plutus-core/src/PlutusCore/Default/Builtins.hs#L1196-L1206) takes plain Integer for equality in all variants. Ordering can take bounded CInteger. This source check leaves the V11 node gate in place.
  - `ByteString` and `String`: exactly today's steps, **equality included**.
  - `Bool`, `Optional`, `Unit`, lists and maps: keep today's tests, including equality on the tags for `Bool` and `Optional`.
  - `checkPrepared` and `checkRecordComponents` keep their decoded roots and bindings, as verification ADR-015 requires. Only the nested checks become calls.
- **A `False` stays `False`.** A generic caller may use that Boolean to continue or invert the result. An integer `Case` can fail instead on an unknown tag. A range guard can itself fail for a host tag of 2^262143, where equality succeeds (CX-R45). Keep even such host inputs in scope.

*Alternatives.* **Fail at once instead of `False`:** r1 did this and dropped the equalities. Both together would save 3,137 bytes on the corpus (measured on r3's form), and each was unsound as r1 had it. **Skip types the program never reads, or drop the operand-limit checks:** weakens the boundary.
**One dispatcher for the whole program:** keeps the ids and chains. **Merge the check with the decode:** a study of its own, since verification ADR-015 fixes the checked representation.

### D5. Single-use bindings are inlined (`pv11.o20.single-use-inline`)

*Risk: medium. −6.9% alone.*

For `[(\x. B) V]`, after ADR-076's passes:
- **D5a.** `V` is a `lam` or a `delay` and `x` occurs exactly once in `B`, anywhere: `x` becomes `V`. Each evaluation of `x` was one step and each evaluation of `V` is one step, however often it happens.
- **D5b.** `x` occurs exactly once in `B` and **leads** `B`: `x` becomes `V`, any term. The same steps run in the same order.
- **D5c.** `V` is a variable: every `x` becomes it. `V` is a constant or an unforced builtin, and `x` occurs once: `x` becomes it.
- **Unused.** `x` does not occur in `B` **and `V` is trivial**: the binding goes. Trivial, not `isPure`, which F4 shows is too wide. Anything else stays, since evaluating it can fail, trace or diverge.
- **Counts are exact where they are read.** Five walks, in this order, each over counts taken after the one before: D5a; D5c for variables; D5c for constants and builtins; D5b; unused bindings.

A partial application or a forced builtin is never moved to where it may run more often. In particular, O17's shared `force (builtin b)` is not inlined back except by D5b, where the one use that is left is the next thing evaluated and runs exactly as often as the binding did.

### D6. Conditionals and errors (`pv11.o21.case-simplify`)

*Risk: medium. −1.7% alone, −3.5% after D5.*

The rows on literals, proofs and nested `case`s need exactly two branches in every `case` they name, and `True`, `False`, `X`, `Y` are Boolean constants. Moving a binding out of a scrutinee or a function, and the rows on `error`, hold for any number of branches.

| Rule | Requires |
|---|---|
| `case True A B` → `B`; `case False A B` → `A` | nothing more |
| `case c False True` → `c` | `c` proven Boolean |
| `case (case c X Y) A B`, `X ≠ Y` → `case c A B` or `case c B A` | `c` proven Boolean |
| `case (case c X M) A B` → `case c A' (case M A B)`, and its mirror, where `A'` is the branch `X` selects and is `error` or a Boolean constant | `c` proven Boolean |
| `case [(\x. B) E] …` → `[(\x. case B …) E]`; `[[(\x. F) E] A]` → `[(\x. [F A]) E]` | the moved branches and argument are shifted under `x` |
| `[t (error)]`, `case (error) …`, `[(error) t]`, `force (error)` → `(error)` | in the first, `t` trivial |
| `force (delay M)` → `M` | nothing more |

The proof is needed. If `c` were a non-empty list, `case c False True` applies `False` to a head and a tail and fails, and `case c A B` applies `A`, which can succeed. `(force …)` of `ifThenElse` stays as it is: turning it into a `Case` is O2's decision and needs D2.

### D7. Leading units (`pv11.o22.leading-unit-sharing`)

*Risk: medium. −3.1% after D6 in the prototype, without the four-step condition; −2.8% (658,190 → 638,000) as implemented.*

ADR-044's theorem, for any **unit**: a builtin that is not a logging one (today `trace`), forced **exactly** its type arity and applied to exactly its value arity of variables, constants and units. Tails between two fields of a record are units (#356 B, #151 idea 3).

A unit `U` is bound once around a scope `S` (the program, a `lam`'s or `delay`'s body, a `case` branch, a `let`'s body) when:
- an occurrence of `U` leads `S`, and the value bound is a copy of **that** occurrence, its aliases included;
- there are at least two occurrences in `S`, and each is the same builtin, force count and arguments: constants equal in type and value, and variables with the same **declaration**. Never display text, index or name;
- no variable `U` reads is bound inside `S`;
- every occurrence but the leading one takes at least **four** steps of the machine, counted with every unit already bound read as its variable (an inner unit is decided before the unit that contains it), so that a path that reaches it saves at least the three steps the binding costs, and I5 holds exactly. Without this condition D7 saves 1.0% more on the corpus (−13.99% against −12.97% for D5 to D7), and a run can cost more than I5 allows. The maintainer chose the condition (2026-12-02);
- the bits it saves exceed the binding's.

The estimates of bits look at a number of nodes linear in the program, and a unit asked after that budget is used up is left. It runs once. Dominating but not leading is not enough: it would move a failure before a trace or another failure.

### D9. Closed constants are shared (`pv11.o24.closed-constant-sharing`)

*Risk: low for correctness, with a budget cost. −3.5% after D7.*

- **Fold,** where FLAT does not grow: `mkNilData ()` and `mkNilPairData ()`; and `constrData t fs` with `t` a constant in `0..2^31−1` and `fs` a constant `list data` whose every element is a `Data` constant. Outside that range the call stays, under a `delay` too: `constrData` fails on a tag that is not a `Word64`.
- **Share,** by ADR-076 D2's argument and with its closed-program check: closed constants, `lam`s, `delay`s, and builtins forced exactly their type arity, that occur twice or more, bound at the root. A saturated application is **not** shared: it would run on paths that never read it.
- It runs once and last. Try at most 64 proposals by saved bits. Each binding must shrink complete FLAT at acceptance. Later bindings can change indices and padding, so an earlier binding may have zero marginal saving in the final program. That answers the reason ADR-076 gave for rejecting CSE.
- The decompiler's `SharedRootBindings` learns these values in the same milestone. A shared `lam` can read an earlier shared constant, so it must substitute sequentially, without capture and with a bound: a chain in which each value reads the one before twice would double at every step, and stays bound instead. Where it reaches the bound the decompiler reports that it does not support the script. It never prints a signature from what it has not peeled: today's would show no parameters. The round trip includes a parameterized validator that reaches the bound, dependent bindings and parameterized validators, and compares applied results. As implemented: the bound weighs a literal by its bytes and limits the depth of the result too (the lifter recurses), a root binding that is a variable of an earlier one is peeled as its alias, and a refusal is the decompiler's `UnsupportedScriptException`; each binder D9 adds has a name of its own. D9 shares only closed values: a function that reads a builtin O17 bound at the root is open and stays. So a program in which O17 begins to share a builtin can lose D9's saving on the values that read it, a step of size, not a change of meaning: sequential guarded loops grow by about 30 bytes each to seven loops and by 179 at the eighth, where O17 shares `nullList` (still below `PV11_SAFE`, and linear after). Sharing such values beneath O17's bindings is a possible later rule, not part of D9.

### D10. Order and termination

```
PIR and generator     D3 only
existing fixpoint, O17, O16      unchanged
compact phase         { D5, D6 } rounds;  D7 once;  { D5, D6 } rounds;  D9 once
validation, I6's choice
```

- **No existing pass runs in the compact phase.** F4 shows why.
- **D7 is kept only if it pays.** If the program after D7 and the rounds after it is not smaller than before D7, the phase goes on from the program before D7. This changes bytes only.
- **Termination.** At most 12 rounds, and stop at a round that changes nothing. Within a round each rule is applied in one bottom-up walk, in the order of D5's walks, then D6. Order and round count are fixed, so the output is a function of the input; every rule is sound alone, so any cut-off is sound. A chain that needs more rounds is left as it is.
- **O16 and O17.** Their oracles and budgets hold at their own outputs, and at `PV11_SAFE`. At the compact level a method that O16 shares is read twice and stays bound where, without O16, D5 would have inlined it. So compact with O16 can cost more than compact without it: r1's prototype measured mint Create at 60,305,993 CPU against 58,574,181. Both are below today's. V8 keeps the matrix, with a loop.

### D11. Reports

A new report record beside the existing one, which keeps its constructor and contents: per rule, its sites in program order and FLAT size after it; node counts; the sizes of the candidates I6 compared (`PV11_SAFE`, the rules without D3 and, from M4b, the rules with D3); and which was emitted. A source-map build has no compact report.

## Directions that need their own ADR

The measured figures are upper bounds or study values, and not promises.

### D2. Representation facts

A lattice for integers, byte strings, lists, pairs and `Data`, proven from terms as `BooleanProof` proves booleans. The ADR must give, for each PIR form and each UPLC form, the fact and a line of proof. At least:
- **parameters.** `BooleanProof` makes every `lam` parameter `Unknown`, and every accumulator is one. Proving one is an induction over all calls of a function that does not escape, and parameter and result facts are assumed at the same time;
- **polymorphic builtins** (`headList`, `fstPair`, `mkCons`, `ifThenElse`, `chooseList`, …), which have no result of their own; `mkCons` is `list data` only over `Data`;
- **exact universes:** `pair(integer, list data)` and `pair(data, data)` are different facts; `mapData` rejects an empty `list(pair(integer, integer))`;
- **products,** for tuples through `if`, join functions and nested loops;
- an evaluator-backed property test that every claimed fact holds of the computed value, and the coverage on the corpus **before** any consumer is designed.

### D4. Native loop state

Study figures, alone: −2.6% with no proofs, keeping today's list where an encoding checks nothing (714,218); −10.3% with every variable bare, which is **unsound** (657,603). The ADR must:
- decide **per tuple family,** everything that packs or unpacks the same tuple, and not per `Carried`;
- require the proof at **every** pack: initial values, back edges, `break`, branch ends, joins, nested exits;
- treat eliminating a conversion as its own theorem, total and identity, operand limits included. `String`s stay encoded. Native values, arrays and BLS values keep today's diagnostics;
- keep `mkCons`'s check, or today's list, for a `Data`-typed variable that is not proven `Data`;
- keep the list where the tuple escapes;
- say where the choice is made, in which pass, what every other PIR pass does with the new nodes, and what happens to debug locals.

### D8. List traversal without the `nullList` guard

−0.8% if every list were proven (727,243 on today's output). ADR-034 keeps the guard "until a separate representation proof exists". It needs D2, and `Terms`' loop provenance, which expects the `IfThenElse`, needs a design.

### Others

| Direction | Why not here |
|---|---|
| Sharing functions between some handlers (#356 D) | ADR-076 rejected it. At most 18,075 bytes (3.1%) of duplicate lambdas are left. A handler that does not use one would pay for it |
| Single-use computations that do not lead | 29,923 bytes (5.1%) are left. Needs a theory of commuting effects |
| Native records that do not escape (#356 H) | Needs D2 and D4 first |
| Stdlib loops (#356 F), native Value operations | Change every program that imports them, at every level; D4 shrinks the same code for users too |
| Builtin currying, encode/decode cancellation, arithmetic rewriting, BLS compression, branch factoring (#356 G) | Not measured here. Cancellation needs D4's theorems. Each can be measured on this corpus when D3 to D9 are in |
| Pruning unread bindings before lowering (#356 G) | Not a size rule above `NONE`: the optimizer already drops those it proves pure. ADR-078 records the constraints |
| Reusing `generateDataMatch`'s field walk (#356 B) | Nested list `Case` changes which read fails on a short list. D7 gets the shared tails without that |

## Alternatives rejected for the programme

- **The rules in `PV11_SAFE` now,** as ADR-076 did. ADR-052 forbids it without a separate decision.
- **r1's scope,** with D2, D4 and D8 decided here. F4.
- **Assume the script context is well formed** and drop decodes of unread pattern fields (4,668 bytes are left). The testkit, the harness and `compileMethod` feed other data, and I2 has no exception.
- **Outline common sequences** such as `sndPair (unConstrData x)` (14,193 sites) into functions: smaller, and dearer on every use.
- **Aiken's shrinker as a back end.** F6.
- **`constr`/`case` for calls with many arguments,** as Aiken does: larger for fewer than seven arguments by the FLAT format (computed, not measured).
- **Re-run the existing optimizer after the new rules.** F4.
- **I6's fork at the source,** compiling a validator twice from its text (an earlier head of M0). A caller's lookup is then asked once per candidate and may answer differently, so the two candidates can lower differently. Two patches were each defeated by a new counterexample. The fork is below the frontend (I6), and only D3 needs it.

## Compatibility

- No change for anyone who does not choose the level. At the level, a contract's hash and address differ, so moving is a new deployment.
- CBOR headers depend on the length, so V8 measures the single- and double-wrapped sizes. Deployment transaction size and the network's live `maxTxSize` were not measured (V8 adds both).
- `strict-data-v1` keeps its name.
- From M4b an internal error in a candidate fails the compilation, so the level can fail where `PV11_SAFE` compiles. Ineligibility and size only fall back.

## Affected modules

`julc-compiler` (`OptimizationLevel`, `CompilationContext`, `StrictBoundaryGenerator`; `JavacCompilation`, `CompilerBackend` and `ValidatorCompiler` for I6's fork (M4a); O17's and O16's selection (I5), new UPLC passes, `PirBackend`, reports), `julc-decompiler`, `julc-difftest`, `julc-testkit` tests, `julc-cli` with its MCP tools,
`julc-gradle-plugin`, `julc-annotation-processor`, docs. No change in `julc-core`, `julc-vm*`, `julc-stdlib` or `julc-ledger-api` except a test-only recording hook (V2).

## Verification

Independent oracles, each shown to fail on a seeded error before it counts.

- **V1. Inverse oracle** (D5, D7, D9's sharing). Each rule records its sites, and what it discards: the operands of unused bindings and the copies it merges. Undoing the records gives the input, alpha-equal. D9's folds are checked apart, by evaluating both sides. Expanding **every** `let` is not used: it can diverge or explode.
- **V2. Effect oracle** (all). A test-only CEK hook records every effectful step, with an origin tag: boundary or other. Arguments that are constants are compared whole; functions and thunks are opaque, and I1's observation covers them. Outside boundary checks the sequences must be equal up to D7's and D9's exceptions, each matched to the
  recorded site. A unit first evaluated in a boundary check may be D7's first instance. Trace messages are always compared, and so is the **failing step itself**: builtin, forces and constant arguments. By I1 that fixes the ledger's failure line, which JuLC's Java and Truffle VMs do not show; V11 confirms the premise. Boundary steps are V3's.
- **V3. Boundary oracle** (D3), by someone other than its author, before its code: old checker, new checker, and a plain Java decoder written from verification ADR-015 **and the target's operand limits**. Both entry forms of D3, through the Java and the generic-backend routes. Random types (recursive, mutual, sparse and duplicate tags) and `Data`
  (well formed, and mutated in one place), including 65,536 and 65,537 bytes, integers at 2^262143, tags `−1`, `2^32`, `2^63`, `2^64`, `2^262143`, a caller that accepts false and rejects failure, short and long field lists. The positions and order of I8: two malformed roots with distinguishable failures, a record and a primitive root, a tracing and a failing static initializer. Every failing pair also runs on the Haskell evaluator with its **complete log** compared, old checker against new. Accepting CPU and memory of wide sums and of records whose later fields are unread.
- **V4. Differential harness,** at the new level too, at every milestone. No `DIVERGE` expectation changes. The generators gain what F4 showed missing: operand limits, values that contradict their declared type, shadowed binders between repeated reads, results that are functions (with I1's observation).
- **V5. UPLC fuzz** (D5, D6, D7, D9), every rule alone and all 2^4 combinations, size conditions off and on, O17 on and off. F5's generator, extended so that each of its mutants is caught by random programs and not only by a directed one. Function, thunk and constructor results are applied, forced and matched. An exhausted budget is inconclusive, unless the trace
  prefixes already differ, which is a failure.
- **V6. Mutation checks.** Every side condition in D3, D5, D6, D7 and D9 has a mutant that a named test kills. All of F5's and every defect in `review.md` are required entries.
- **V7. Scale and determinism.** The deep-program, small-stack and ADR-060 suites at the new level; scaling tests with a stated work bound for wide repeated constants, deep recursive schemas, long binding spines and deep floats; two compilations in two JVMs give the same bytes; ADR-058 locals unchanged.
- **V8. Corpus gate.** The programs, pinned in the repository or by commit: FLAT, CBOR and deployment-transaction size per program and per rule, node counts, compile time; CPU and memory per scenario where one exists, with the O16/O17 matrix, a hot loop, D3's wide sums, and a loop in one handler with a large checker in another, and a handler that checks nothing beside one with several recursive checkers. How many corpus programs were evaluated, accepting and rejecting, is reported. `CounterBenchmarkTest`
  gains a matched Aiken token name and datum check. At least four more matched Aiken pairs.
- **V9. Existing levels.** Every golden, frozen table and budget test passes **unmodified**. An edit to one in a rule's PR blocks it. One exception, in M0 only: a test that looks up frozen rows by iterating `OptimizationLevel.values()` iterates the historical levels instead, with no row changed.
- **V10. Downstream.** `julc-examples`, JOUST (with its rename gate), Elci and `julc-helloworld` build and pass at both levels, so every corpus program that has a test is evaluated. The CIP-113 programs have none and get one, or leave the corpus. DevKit runs for D3.
- **V11. Other VMs.** Java and Truffle agree on each compact program's outcome, traces and exact budget, and on Scalus within its documented PV11 divergences. The change from safe to compact is the one I5 allows for the rules that fired. The candidates go through the decoder, and through the generic backend's PIR literals. The Haskell-backed node gate (ADR-052) for accepting and rejecting runs, and for every operand limit that D3 and D9 rely on. It compares the **complete log**, builtin failures included, of safe against compact: for CX60's input (`Outer(Inner(x))` as `Constr 0 [Constr 0 []]`), for each builtin that can fail, and for a sample of V3's and V5's failing programs. This is the only oracle that sees those lines, and it checks the premise that V2 relies on, so M1 to M6 all run it.

## Implementation milestones

One rule, one PR, one independent review. A milestone that misses its exit stops and is reported.

| | Content | Entry | Exit |
|---|---|---|---|
| **M0** | D1 with no rules, D11, I6's choice in `PirBackend` (one lowering) with every public route classified, V1, V2, V5's and V4's generators, V8's corpus. Every failure in `compiler-suite-r1.txt` and every frozen-table difference classified by observation | this ADR accepted | output equals `PV11_SAFE` byte for byte at the new level; each oracle kills its seeded mutants; V9 |
| **M1** | D5 | M0 | V1, V2, V4 to V11 |
| **M2** | D6 | M1 | V2, V4 to V11 |
| **M3** | D7 | M2 | V1, V2, V4 to V11, and the cost gate below |
| **M4a** | I6's fork for D3, with both boundary forms equal | M3 | bytes, reports, diagnostics and logs identical to its entry head's at the level (D11's third size comes in M4b); a test-only seam that makes the fork's candidate differ and win, and lose, with a mutant that leaks the unchosen candidate's rules, log or provenance, which fails; V7 (two JVMs, ADR-060 names), V9, and compile time measured; a lookup asked once on every route, and a mutant that runs the frontend twice fails; each candidate lowers into its own sink for rules, logs, binder provenance and compact report, and only the chosen one's reach the caller; the phase returns its report with its program; routes classified by signature, with the ones D3 forks and the safe-only ones (source maps, debugging) marked |
| **M4b** | D3 | M4a, and V3 written and killing every earlier draft's defects | V2 to V4, V6 to V11, and the cost gate; three candidates as I6 says, the safe one built first and its O17 and O16 selection given to D3's (I5); an internal error in a candidate fails the compilation, and only ineligibility and size fall back; a review of the checker alone by a reviewer who did not work on it, with no open P0 or P1 |
| **M5** | D9 | M3 | V1, V2, V4 to V11; the decompiler round trip, and the cost gate |
| **M6** | Composition: every rule that landed, together | M1 to M5 (M4a and M4b) | **V1 to V11 on the exact combination that ships**, V3, the decompiler round trip and the cost gate included, before any preview release. If a rule is dropped, the remaining combination starts again: rules enable each other (Codex found a 19-byte program that D6 and D7 together make dearer, and neither alone) |
| **M7** | Promotion decision (Q1) | M6 in at least one preview release; Blaster fixtures refreshed | recorded decision |

**The cost gate.** On every pinned accepting workload in V8, including the payment loop, compare each named milestone and the full level against `PV11_SAFE` for both CPU and memory. Any increase excludes the rule. A milestone can cost more than its predecessor. Require a real compact emission on the CostGate fixture. Where O16 has identical output, one run covers both settings.

Separately exercise I5 on a short-circuit loop where the first square is always computed and the second is conditional. Gate the marginal cost of D7 against D5+D6 at three CEK steps per iteration for this single binding (48,000 CPU and 300 memory at the tested PV11 profile). Include empty, short, long and rejecting inputs. This stress probe can exceed safe on a long accepting run. It is evidence against a universal no-increase claim. Its bound does not relax the pinned V8 workloads.

**Scope of ADR-082.** For explicitly requested experiments only, the proposed ADR-082 amends I6 (at most eight compact trials per fork side), D10 (trial pass order) and D11 (winning trial steps only). Ordinary compact remains unchanged. Apply V1 where reversible, V2, V5, V6, V8 and V11 to the enabled combinations before considering promotion. Record costs relative to ordinary compact and the cumulative trial as well. A size-only selector remains experimental.

Separately: an ADR for D2, then one for D4, then D8.

**Targets to judge at M7, not promises:** 18% on the corpus; `PlainCounter` within 1.25× of the Aiken counter; no accepting corpus scenario dearer than at `PV11_SAFE`.

## Risks

| Risk | Answer |
|---|---|
| A rule accepts what is rejected today | I2 is its own gate; V2 to V5. The drafts' acceptance bugs were operand limits, `mkCons` checks, tags and forces, and each is a required mutant |
| An operand limit nobody thought of | Every builtin call counts as an effect (I3), so no rule relies on a table of total builtins; V11's node gate |
| The checker is the security boundary | Only guards; `False` stays; V3 first and independent |
| Rules interact | V5's combinations; every rule can be disabled in the field |
| The evidence is about prototypes | No code is ported from them. Every implementation passes its own gates |
| Corpus bias | 91.5% JOUST; V8 adds programs and matched pairs |
| The fork (M4a) shares mutable state between candidates, and compiles up to three back ends | Per-candidate sinks; a seam that makes a candidate differ and win or lose, and a mutant that leaks the unchosen one; V7 and V9 at M4a; compile time measured |
| People deploy preview output | The ID says preview and carries a number; `hash-stability.md` |

## Open questions for the maintainer

- **Q1. Rollout.** (a) The opt-in level first, promotion later; (b) straight into `PV11_SAFE` with a recorded exception to ADR-052; (c) a permanent separate level. *Lean: (a).*
- **Q2. F4's 22 divergences.** Carrying loop state bare would make JuLC agree with Java in all of them, and make those scripts accept. Keep rejecting, or decide it as a **correctness** change at every level in D4's ADR? *Lean: decide it there, after the harness can generate the opposite
  case, in which Java fails with `ClassCastException` and bare carriage would accept.*
- **Q3. Budget.** *Answered (maintainer, 2026-12-01): yes,* an accepting run may cost a few steps more, as I5 bounds them and with the cost gate. Refusing would have left D5 and D6 (−10.1%, 659,336).
- **Q4. The 8 KB against 15 KB sources.** Can the reporter share them?
- **Q5. Unknown constructor tags.** Resolved by retaining equality dispatch. I4 permits no tag-related change in failure text.
- **Q6. Does `adr/052` still bind?** ADR-076 changed `PV11_SAFE` after it. This ADR follows 052 and does not settle that.

## Coverage of issue #356

| Item | Here |
|---|---|
| §1 reproduce 8 KB/15 KB | Not possible without sources (Q4) |
| §1 raw FLAT; CBOR, transaction size, live `maxTxSize` | FLAT measured; the rest at M0 (V8) |
| §1 source maps off; levels; corpus of 30 to 50 | Yes; yes; 133 |
| §1 matched Aiken equivalents | One, nearly matched; four more at M0 |
| §1 protocol and cost model, trace settings | PV11 and `plutus-v3-pv11-costs-v1` in the VM; no source or option changes a trace |
| §1 per-pass profile, node counts, costs, compile time | Sizes per rule here; the rest at M0 (D11, V8) |
| §2 Aiken optimizer experiment | F6: released CLI, partial, with reasons. Pinned commit, run-time behaviour and per-pass attribution not done |
| §3 A, B, C, E | D5; D7; D9, closed terms only; D3. Open-term factoring, scoped placement, pruning checker branches and reusing decoded fields are not proposed |
| §3 D, F, G, H | Other directions; D2, D4, D8. The audit of transaction search, signatures and list operations, identity elimination and compile-time evaluation were not done |
| §4 size profile, rule IDs, reports, per-path cost | D1, D11, I5 |
| §5 regression benchmarks, VMs, decompiler, source maps | V8, V11, M5, I6 |
| §5 separate ADRs | D2, D4, D8 and the table of others |
| §5 goals | Targets at M7. Aspirations: 20–25% initially is just above what these rules give on the corpus; 30–40% for duplication-heavy large validators is not reached by any of its large ones (16.4% to 23.7% for the 25 above 10 KB) |

## Related findings (out of scope, to be filed)

- **The existing constant fold and purity analysis ignore PV11's limits,** at `BASELINE` and above, and can turn a failure into a success: filed as [#358](https://github.com/bloxbean/julc/issues/358), with a fix of its own. 25 builtins are affected, and an ordinary Java program with two 60,000-digit literals shows it. It needs the whole computation to be constant, so a redeemer
  cannot reach it. D10 does not rely on the fix.
- **JuLC's Java VM, and Truffle with it, does not log a builtin's failure,** as the ledger does (Truffle read only). Its trace list is shorter than the ledger's on a script that fails so. Not filed.
- **JuLC's FLAT decoder accepts Value literals that Plutus rejects** (33-byte keys, zero or over-wide quantities, unsorted or empty entries) and empty lists of an ill-kinded type, as it does BLS literals. Read, not filed.
- A Java validator's static initializers run before a record root's boundary check, and with two record roots the redeemer's check runs first. Verification ADR-015 asks that the guard reject "before any user-code trace". Read from the code, not run. To be decided separately.
- `BoundaryPrograms.check` and the PIR descriptors accept a sum with duplicate tags.
- A `void` method that ends in a loop with several accumulators returns the accumulator list.
- `CompilationContext.switchableOptimizationRules()` lists five rules and the compiler accepts seven, so `JULC0043` does not name O16 and O17.
- Two `julc-examples` validators at `49614db8` do not compile at pre22: `return` inside `while`.
- **JuLC's Java VM accepts `constrData 0 ([] : list integer)`,** which the ledger's unlifting rejects by the list's type; with an element it fails as the ledger does. D9 does not fold such a call. Found while implementing M5; not filed.
- **The CLI wrote `.uplc` text it cannot parse back** at `PV11_SAFE`: O17's binders start with `#`. Fixed with M5 (the text is written with printable names).
- **`ScriptLoader.fromHex` can run out of memory autodetecting CBOR** on raw FLAT hex. Not filed.

## Revision history

- **r1** (2026-11-30): initial draft, not published. Reviewed by Claude (Fable), a second Claude agent (claims and evidence) and Codex. All three: changes requested; 13, 31 and 23 findings ([dispositions](evidence/079/review.md)).
- **r2** (2026-11-30): not published. D2, D4 and D8 leave the decision and become directions with constraints. D3 keeps every step that can fail, keeps `False` and never moves. D6 needs a Boolean proof and literals, D7 compares forces, D9 shares no saturated application, D10 re-runs no existing pass.
  Same reviewers: changes requested; 6, 9 and 19 new findings.
- **r3** (2026-11-30): first published revision. D3 covers datum and redeemer roots only and keeps the old checker for duplicate tags. D5's counts are exact. D7 binds the leading occurrence and compares constants structurally. Closed **and legal** terms only. Every builtin call is an effect, so no totality table is trusted. I6 chooses between complete results, and source-map builds
  are `PV11_SAFE`'s. Q3 is asked before the rules it concerns. M6 re-verifies the composition that ships. Two defects in the measuring code (32-bit tags, textual constant keys) fixed, and everything re-measured; the fuzzers widened, with 23 mutants, all caught.
- **r4** (2026-11-30; responds to the reviews of `bbc4fe7d`). Fable and the claims reviewer approve; Codex asks for changes (CX43 to CX54). An eligible program must survive the decoder, and the output is checked too (CX43, CX46). D3 may not cost another handler its sharing (CX44). I6's fork is at the untransformed entry points, on every route, and the other artifacts choose in `PirBackend`
  (CX45, CL41, FB20). M6 repeats every exit on the shipping combination, and there is one cost gate (CX47, FB21). I1's observation is complete and the test's shows its teeth (CX48). I4 names the VMs (CX49). D5 is five walks (CX51, FB22, CL43). The decompiler's substitution is bounded (CX53). Q3 names what was measured (CX54). Prototype and fuzzer corrected (CX46, CX50 to CX52); every size is
  unchanged. Counts corrected (CL42).
- **r5** (2026-11-30; responds to Codex's review of `c8cfdf22`, changes requested, CX55 to CX59). Eligibility is the ledger's deserializer, with an allowlist of constants (CX55). D5's condition for unused bindings, **lost by an editing mistake in r4**, is back (CX56). D3 may not start sharing either (CX57). Routes that bypass the optimizer are exempt (CX58). The decompiler refuses at its bound (CX59).
  **Correction to r4:** it said CX43 was reproduced and fixed in the prototype. The prototype called the decoder without the ledger's limits, so the 1,025-field case was not covered. Prototype, oracle and fuzzer are corrected (limits, literals, structural constants, the unused walk, the last size condition) and everything rerun; every size is unchanged.
- **r6** (2026-12-01; responds to Codex's review of `4ae2bc2b`, changes requested, CX60 to CX65; all accepted). D3's nil branch keeps the failing `headList`, so a short list keeps its ledger log (CX60). That costs 6,553 bytes: **the total goes from −20.8% to −19.9%**. I4 and Q5 lose one exception, and I1 says what a trace is. V3 and V11 compare
  complete logs on the Haskell evaluator. Eligibility states what a Value literal must be (CX61). Fuzz oracle: arrays and Values structurally, and traces with their lengths (CX62, CX63). The variant without size conditions shares 64 values again (CX64). V6's count (CX65). Q3 answered by the maintainer. #358 filed. Sizes, scenarios, both fuzzers, the mutants and the harness rerun; the boundary fuzz's negative controls, the compiler suite and Aiken's runs are earlier revisions'.
- **r7** (2026-12-01; closing revision). Fable, the claims reviewer and Codex **approve r6** (`2e61ecd0`): no open P0 or P1. Their P2s and P3s (FB23 to FB25, CL45 to CL49, CX63's test, CX66): logging builtins are defined and pinned, I1 and V2 say why equal failing steps give equal logs, eligibility names the kind of a constant's type, the O17 difference of the prototype is measured, and
  figures without a file have one. No rule changes. Prototype and fuzzer corrected (kinds, a self-test) and rerun; every size is unchanged.
- **r8** (2026-12-02; from the implementation, M0 to M3, #361 to #364). **I6:** one lowering; the candidates of D5, D6, D7 and D9 share it, and D3's fork is below the frontend, with three candidates. A fork at the source asked a caller's lookup twice (Codex, in M0's review) and is a rejected alternative. Fable reviewed the change and asked for this wording and for M4 to be split into M4a (the fork, byte-identical to M3) and M4b (D3). The maintainer agreed to defer the fork (2026-12-02). **D7** asks four steps of every occurrence but the leading one, so that I5 holds exactly: −12.97% on the corpus instead of −13.99% (maintainer's choice, 2026-12-02). **D6**'s binding and `error` rows hold for any number of branches, as implemented. **Eligibility** has JuLC's own limits on constants. No other rule changes.
- **r9** (2026-12-02; responds to Fable's review of r8 `40328e62`: **APPROVED**, no P0 or P1; FB26 to FB35, all accepted). D7's four steps are counted with bound units read as variables (FB26). I5's D7 bullet says what the condition guarantees, per unit (FB27). M4a's exit gets a seam that makes a candidate differ, a leak mutant, V7, V9 and compile time, and a Risks row (FB28, FB29). Eligibility is per candidate, and the level can fail where `PV11_SAFE` compiles from M4b (FB30). The prototype's figures are marked as before the four-step condition, beside the implemented ones (FB31). Route classes named (FB32), D11's sizes (FB33), the constants' size measure (FB34), D7's look budget and D10's keep-if-smaller (FB35). No rule changes.
- **r10** (2026-12-03; from the implementation of M4a, M4b and M5 and their reviews by Codex and Fable). D3's dense sum is positional (Fable FB-D3-1), and its integer equality stays until the operand limit is pinned. D9's decompiler bound and naming as implemented. Three related findings. No rule changes.
- **r11** (2026-12-03; from Codex's review of M4a and M4b and the M5 build). No rule changes. Recorded as implemented: D9 leaves a value open that reads a binder O17 put at the root, a step of size and not of meaning (measured). I5's selection is given to D3's candidate as M4b says, O17's checked at its own census and O16 without its size test. D11's third size is reported for a D3 candidate that is compared and not emitted, and D3's sites are the checks it replaced, by their pre-order numbers in the PIR program. Routes are classified by signature: forked, chosen, safe-only, exempt, none.
- **r12** (2026-12-16, proposed). Align D3 and I4 with #376 and #377. Clarify D7 costs, D9 proposal accounting and the scope of ADR-082. The implementation branches are review prototypes pending acceptance. Land #365 before repeated large-integer encoding and keep #368 together with #373.

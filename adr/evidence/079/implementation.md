# Evidence for the implementation of D5, D6, D7 and D9 (M1 to M3, M5)

| File | What it is |
|---|---|
| `sizes-m1.tsv`, `sizes-m2.tsv`, `sizes-m3.tsv` | The 133 validators at `pv11-safe` and at the compact level, with D5, with D5 and D6, and with all three. From `./gradlew :julc-compiler:compactCorpus` |
| `mutate.py`, `mutants.txt` | V6: each side condition of the rules and of eligibility removed in turn, and which tests notice |
| `shadow.init.gradle` | The shadow campaign: every program that any test evaluates is rewritten and evaluated again |

## The shadow campaign

`./gradlew -I adr/evidence/079/shadow.init.gradle -Padr079.shadow=<dir> test` at the head of D7, with D5, D6 and D7 on, over the tests of 14 modules:

| | Count |
|---|---|
| Programs evaluated | 660,976 |
| Eligible | 657,028 |
| Skipped: more than 30,000 bytes of FLAT, not read again (see `CompactShadow`) | 1,156 |
| Changed by the rules, then evaluated again on the same arguments | 489,680 |
| Both runs succeed | 184,759 |
| Either run out of budget (traces compared up to there) | 3,299 |
| **Differences in outcome, result, traces or failure text** | **0** |
| Successful runs that cost more | 52 |

The 52 runs that cost more take 1, 3, 6 or 21 machine steps more (16,000 CPU and 100 memory units a step). One takes 199 memory units more and 13,290 CPU units less: three steps more and one builtin call fewer. A unit that D7 binds takes three steps more on a path that reaches only its leading occurrence (I5), and these counts fit three steps for each such unit, less what the other rules save. The campaign does not record which units a run went through, so it does not check I5 by itself: `aRunCostsAtMostWhatI5Allows` checks that bound, on random programs.

## The mutants that survive

233 mutants, 220 killed; a mutant counts as killed only when a test fails, its JVM fails or it runs out of time, and as alive only when every test of its file ran and passed. The thirteen that survive:

| Mutant | Why no test of behaviour notices |
|---|---|
| trivial: force of a partial application | No builtin takes a type argument after a value argument, so the force fails the check on the number of forces |
| eligibility: kinds of heads | `takes - 1` is negative for a head that takes nothing or is ill-kinded, and every caller refuses what is not 0 or more |
| shape: what is shared; shape: Data that is shared | Memo tables: a part met again is measured again instead of read back, which takes longer and gives the same numbers |
| D6: the middle is proven; D6: the middle is trivial | `built` does not read them: at most one row applies at a `case`, and the conditional that the part is in is read from its tree by the next round, which proves it again |
| D7: application of anything trivial; D7: any constr is trivial | What is not trivial closes the region when it is walked, and `walk` is not asked again |
| D7: a scope that is left | What is after a `let` does not lead, so the scope that should have been removed is not asked for |
| D7: one occurrence is enough | One occurrence never pays: it saves less than its binding takes |
| D7: what is looked at is not bounded; D7: what is priced is not bounded; D7: a price that was cut short counts | The bound on what `pays` looks at bounds time only. No program that a test builds reaches it: of the long programs in `longProgramsNeedNoStackAndLinearTime` the most any uses is 7% of it (measured at 60,000 nodes deep). A unit that is bound or left because of it changes the size, not what the program does, and the four-step rule of I5 holds whatever the bound, since a walk cut short counts fewer steps |

A side condition that no test can tell from its absence is kept where the rule's argument uses it. `D7: too many arguments` and `D7: variables cost a byte`, alive in the earlier run, are killed now: the first by running out of memory in `LeadingUnitsTest` (again when run alone), the second by `anOccurrenceFarFromTheBindingCountsForWhatItTakesThere`. Three mutants of the size measure (`eligibility: constants in fields`, `shape: read on`, `shape: integers`) are killed by time: their tests do not finish in the ten minutes the runner allows.

## D9 (M5): closed constants

Corpus, from `./gradlew :julc-compiler:compactCorpus` (`sizes-m5.tsv`): 638,000 bytes after D5 to D7, then **609,289** with D9 (−16.89% from `PV11_SAFE`'s 733,114). Every validator is smaller, and none grows from D9. `PlainCounter` goes 2,367 → 2,268.

Every walk is checked on its own terms:
- **FOLD** is replayed: each reported site is a call D9 folds, and nothing else changed (`undoingTheBindingsGivesTheProgram`). Each fold is the value the call evaluates to (`eachFoldIsWhatTheCallEvaluatesTo`). A fold never grows the program at any of the eight bit offsets (`aFoldNeverGrowsTheProgram`).
- **SHARE** is undone by the textbook substitution. Its reported sites are exactly the reads of the shared values, and its effects are exactly the program's: only FOLD has I3's exception.
- **Cost (I5):** `aSharedValueCostsWhatI5Says` checks `2 + v + k(1 − v)` steps exactly, for constants and twice-forced builtins.
- **Stack:** a chain of 60,000 forces is indexed in one pass.
- **Text:** the program's text, with printable names, parses back to its bytes.
- **Decompiler:** its round trip on the Java VM at PV11 includes an accepting application, and a root `let` whose value D9 shared.

25 mutants of D9 (`mutate.py`, list `M5`; results in `mutants-d9.txt`): **21 killed**. A first table called five survivors "size only"; Codex's second review showed that they change what D9 decides observably (cost, the decompiler's arity, bytes), though never a program's result. Each now has a directed test (`aFoldThatCouldGrowIsNotMade`, `anUnderForcedBuiltinIsNotShared`, `aValueIsPricedWithWhatIsChosenInIt`, `nothingRunsAfterD9`, `whatFoldMadeIsLeftAlone`), and so do the two that changed results (`aTagOutsideTheRange…` for a list of anything but Data, `anOverForcedBuiltinIsNotShared`). The four that survive:

| Mutant | Why no test notices |
|---|---|
| D9: an open program | The compact phase reads only eligible programs, which are closed |
| D9: one read is enough | One read never pays: it saves less than its binding takes |
| D9: a force over anything | A force over anything but a builtin has no builtin at its bottom, so it is no candidate either way |
| D9: chosen values counted inside | Changes which values are chosen, so size and cost, never a result; no fixture that pins it was found |

Codex's second review (three P1s, seven P2s) is answered:
- **Decompiler, arity:** the arity is read from the script with its root bindings substituted, whatever stands at its root.
- **Decompiler, input:** a value at the root reading index 0 is not peeled.
- **Decompiler, stack:** a term too deep for the lifter's stack is the decompiler's refusal.
- **CLI text:** the `.uplc` file the CLI writes now parses back to the script. This was broken at `PV11_SAFE` already, by O17's `#` names.
- **FOLD's sites:** the effect exception for FOLD holds only for its reported sites, which must replay exactly: in order, each once, each a call D9 folds.
- **SHARE's sites:** the reads are checked against the program D9 emitted.
- **Pricing:** chosen values are priced at their depth.
- **Linear sites:** sites are marked in one pass.
- **Round trip:** it includes an accepting run, with unit, of the parameterized validator.

Codex's review of the first version (five P1s, six P2s) is answered:
- **Decompiler:** a root `let` of a shared value no longer hides the validator's parameters. Its bound counts the bytes of literals and the depth of the result.
- **Names:** each binder has a name of its own.
- **Linear time:** the force-chain walk is linear.
- **Oracle:** the effect oracle allows the omission of folded calls in FOLD only.
- **Selection:** sizes include constructor and case framing and are counted against what was already chosen.
- **Sites:** reads inside the bindings are reported.
- **Tests:** the I5 test is exact, and the round trip runs at PV11.

Not done here, and pre-existing: the CLI writes `.uplc` text without `UplcNames.uniquify`, so O17's `#` names already make that file unparseable at `PV11_SAFE`. Found in passing: JuLC's Java VM accepts `constrData 0 ([] : list integer)`, which the ledger's unlifting rejects; D9 does not fold it.

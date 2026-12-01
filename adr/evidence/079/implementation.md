# Evidence for the implementation of D5, D6 and D7 (M1 to M3)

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

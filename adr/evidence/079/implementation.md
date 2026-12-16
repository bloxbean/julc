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

Corpus, from `./gradlew :julc-compiler:compactCorpus` (`sizes-m5.tsv`): 638,000 bytes after D5 to D7, then **609,150** with D9 (−16.91% from `PV11_SAFE`'s 733,114). Every validator is smaller, and none grows from D9. `PlainCounter` goes 2,367 → 2,268.

### Regression checks for #368

- Sharing a function used directly and under a delay reduces a 17-byte program to 15 bytes.
  The original and compact programs both expose two parameters. The regression test checks
  disassembly, the three higher output levels and the resulting HIR.
- At the 127/128 index transition a second binding can increase a 151-byte script to
  158 bytes. Another candidate saves four bits but no bytes. Both are refused. A refused
  proposal still counts toward the limit of 64, and the next candidate is considered.
- With Liberica 25.0.2, javac emitted inconsistent stack map frames for the record pattern
  in `SharedRootBindings.depth`. All 26 focused tests failed to load the class. Reading
  `variable.name()` after a type check preserves the depth calculation. Both focused
  suites and the full decompiler suite passed after that change. The build workflow
  recompiles and runs those two focused suites on that JDK patch.

### Checks by walk

Every walk is checked on its own terms:
- **FOLD** is replayed: each reported site is a call D9 folds, and nothing else changed (`undoingTheBindingsGivesTheProgram`). Each fold is the value the call evaluates to (`eachFoldIsWhatTheCallEvaluatesTo`). A fold never grows the program at any of the eight bit offsets (`aFoldNeverGrowsTheProgram`).
- **SHARE** is undone by the textbook substitution. Its reported sites are exactly the reads of the shared values, and its effects are exactly the program's: only FOLD has I3's exception.
- **Cost (I5):** `aSharedValueCostsWhatI5Says` checks `2 + v + k(1 − v)` steps exactly, for constants and twice-forced builtins.
- **Stack:** a chain of 60,000 forces is indexed in one pass.
- **Text:** the program's text, with printable names, parses back to its bytes.
- **Decompiler:** its round trip on the Java VM at PV11 includes an accepting application, and a root `let` whose value D9 shared.
- **Selection:** the pricing proposes and the encoding decides. Every live occurrence of a candidate is priced where it stands, by the lambdas around it and the binders between, and its binding at the root (`eachOccurrenceIsPricedWhereItStands`, `theBindingIsPricedAtTheRoot`, `whatIsInADiscardedCopyIsNotCounted`, `aReadIsPricedInTheBindingItWouldStandIn`). The price leaves out what a new binder adds to the index of other reads, so the value proposed is shared only if the program built with it is smaller in FLAT than the one without it: no binding grows the script or leaves it as long (`aBindingThatWouldGrowTheScriptIsNotMade`), and a value refused is not proposed again (`aRefusedValueDoesNotStopTheOthers`). At most 64 proposals, each one walk of the program and one encoding; a round of pricing visits each node twice.
- **Bytes, and proposals (decided):** a value is kept for a byte, not for bits: one that saves bits and no byte would still cost its `2 + v` steps. A refusal uses up one of the 64 proposals, so a program can share fewer than 64 values. The ADR's "at most 64 values by saved bits" is, as implemented, at most 64 proposals, each kept only if the encoding is smaller (for r12).
- **Constants:** one that FLAT does not pad to a byte, an integer, a Boolean, unit, or a list or pair of them, is priced by its bits exactly, which are counted and not encoded; one that it pads, by its length as it stands alone (`anIntegerIsPricedByItsBits`). The count is held to what the encoder writes, on edge and random constants (`theBitsOfAnUnpaddedConstantAreWhatTheEncoderWrites`).

35 mutants of D9 (`mutate.py`, list `M5`; results in `mutants-d9.txt`): **33 killed**. A first table called five survivors "size only"; Codex's second review showed that they change what D9 decides observably (cost, the decompiler's arity, bytes), though never a program's result. Each now has a directed test (`aFoldThatCouldGrowIsNotMade`, `anUnderForcedBuiltinIsNotShared`, `aValueIsPricedWithWhatIsChosenInIt`, `nothingRunsAfterD9`, `whatFoldMadeIsLeftAlone`), and so do the two that changed results (`aTagOutsideTheRange…` for a list of anything but Data, `anOverForcedBuiltinIsNotShared`). After the third review the selection has six mutants of its pricing, one for each term of it, and F5's element check has its own, apart from the check of the list's type. After the fourth, what decides a binding has three (`kept though larger`, `kept though no smaller`, `a refused value is proposed again`), and `one read is enough`, whose survival was explained wrongly, is killed by `aValueThatOccursOnceIsNotShared`. With the encoding deciding, four mutants of the pricing survived the fourth round's tests, which looked only at what is shared in programs where a wrong proposal is refused; each is killed now by a program on which it ends elsewhere, and the exact price of an unpadded constant has a mutant of its own. The two that survive:

| Mutant | Why no test notices |
|---|---|
| D9: an open program | The compact phase reads only eligible programs, which are closed |
| D9: a force over anything | A force over anything but a builtin has no builtin at its bottom, so it is no candidate either way |

The run is of one snapshot of the sources and tests, all 35 mutants with their baseline, nine at a time with `TIMEOUT=3000`; none ran out of time.

The review of the fourth round's fixes (Fable; one P2, three P3s) is answered:
- **The four pricing mutants (1):** each is pinned by a program on which its wrong price ends elsewhere, by using up the proposals or by their order (the reviewer's programs, found by search and run again after the constants were priced exactly): `whatIsInADiscardedCopyIsNotProposed` (141 bytes and two bindings, for 238 and one; and 34 bindings for 33), `aValuePricedWithWhatIsSharedInItLeavesTheProposalsToWhatPays` (625 for 641), `eachCopyIsPricedWhereItStandsInWhatIsProposed` (86 for 87, 93 for 95), `theReadABindingLeavesIsPricedWhereItStands` (97 for 98).
- **Integers priced short (2):** a constant's bits were read off the program that is the constant, less a byte of padding, which is right only where FLAT pads the constant itself; the integer 100 is 26 bits and was priced 24. See Constants above. `[100, 100, \^127 [100, 100]]` is 83 bytes with the integer bound, and was 84 with nothing proposed.
- **Bytes and proposals (3):** kept as decided, and recorded above.
- **Decompiler (4):** a decompilation substitutes the root bindings once, for its statistics and for the levels above disassembly. The arity read without substituting peels at most as many bindings as `inline`'s bound on the result has nodes.

- **Its re-check (one P2, two P3s):** the exact price first encoded eight copies of every unpadded constant, at every such node, and FLAT's integers take long to write: 1.5 seconds for one of 2^262143, of which the oracle's programs have many. That, and not what D9 proposes, made D9's tests two to three times slower. The bits are counted now, pairs too, and the eight copies are the test's oracle. The arity read without substituting counts its peeled bindings round by round, as its bound is argued.

Corpus after it (`sizes-m5.tsv`, regenerated; the same sizes after the re-check): **609,150**, 129 bytes less than after the fourth review. 60 of the 133 validators change: 56 are 1 to 6 bytes smaller, and four are a byte larger (`Armory`, `Ferry`, `StdMath`, `TwinReader`). Every validator is smaller than at `PV11_SAFE`.

Codex's fourth review (two P1s, four P2s, two P3s) is answered:
- **Decompiler, arity of a refused script (CX-D9-R8):** the arity read without substituting counted a round for every variable in a function's place; `inline` substitutes every binding peeled so far in one round. It now starts a round only at a variable whose binding was peeled in the round going on. 64 bound functions that call each other have arity 1 both ways, also where a 4,096-byte literal read 256 times has `inline` refuse the script (`theArityWithoutSubstitutingCountsTheRoundsOfInline`).
- **Decompiler, stack (CX-D9-R9):** every pass above disassembly runs under one guard, so a stack that ends in type inference, naming or code generation is the decompiler's refusal as it is in lifting (`everyLevelReadsOrRefusesADeepScriptOnASmallStack`: Codex's 131-byte script and a deeper one, each level, both entries, 256 KB).
- **A binding that grows the script (CX-D9-R10):** under 126 lambdas, eight reads of 48 bytes and eight thunks of them: 151 bytes with the bytes shared, 158 with the thunk too, whose binder moves the eight reads to index 128. The program built with a value now decides (see Selection). The final comparison with the program as it came is implied and gone.
- **A FOLD report without D9 (CX-D9-R11):** `assertSameRun` refuses a walk of D9's where D9 is not one of the rules, and the combinations test asserts it of the phase (`aFoldReportedWithoutD9IsNoException`).
- **The ends (CX-D9-R12):** `assertSameRun` compares the program with the result directly again, beside the walks: steps that cannot be told apart for lack of budget in between do not make 1 the same as 2 (`stepsThatCannotBeToldApartDoNotMakeTheEndsTheSame`).
- **`one read is enough` (CX-D9-R13):** the reason given for its survival was false: a value that occurs once can be shorter at the root, where the reads in it are nearer their binders. `aValueThatOccursOnceIsNotShared` pins the one binding (146 bytes; the mutant's two give 141), and the mutant is killed.
- **Linear pricing (CX-D9-R14):** the bisection over the nodes around a read is gone. A read in a binding is priced as if every binder chosen were around the binding, so the values it is longer in are those under at most a number of lambdas, and the innermost of them is looked up in a table. With the encoding deciding, the price need not be exact.
- **Aliases (CX-D9-R15):** the scope of the arity read without substituting reaches a binder in a number of steps logarithmic in its index (`aLongChainOfAliasesIsReadInNearLinearTime`, 200,000 aliases).

Corpus after the fourth review: 609,279, ten bytes less. 21 of the 133 validators change: eight are 1 to 8 bytes smaller, and thirteen are 1 to 3 bytes larger than at the third review, since a binding that saves bits and no byte is no longer made, and several such together could save one. Every validator is smaller than at `PV11_SAFE`.

Codex's third review (one P1, five P2s, one P3) is answered:
- **Decompiler, arity (CX-D9-R1):** substituting a shared function back can leave a binding at the root again, as `[(\s. [s (delay s)]) f]` leaves `[f (delay f)]`. The result is peeled again, at most 64 times, since such rounds need not end, and that one term gives both the arity and what is lifted. The arity read without substituting, for a script the bound refuses, follows the same rounds, and agrees with the substituted term's on 40,000 random roots. The test of Codex's case asserts that D9's SHARE is the one step that ran.
- **Pricing (CX-D9-R2):** one occurrence's depth no longer prices every copy. With 48 bytes shared, a thunk of them under 127 lambdas and three beside them are left: binding the thunk gave 134 bytes for 133, and three steps more.
- **Combinations oracle (CX-D9-R3):** `everyCombinationOfRulesKeepsWhatAProgramDoes` grants a fold's exception to a site that FOLD reports, replayed, and to nothing else (`CompactOracles.assertSameRun`): what the other rules made before D9 is held to their own exceptions, and D9's walks must lead from there to the result. `aCallThatD9LeavesIsNoFold` is its negative control, `[(\_. ()) (mkNilPairData ())]` against `()`.
- **Decompiler, stack (CX-D9-R4):** the statistics of the deployed term are counted without recursion. 20,000 leading lambdas are disassembled through the facade on a 256 KB stack; above disassembly the script is read or refused.
- **SHARE's site oracle (CX-D9-R5):** it resolves each binding once, outermost first. It reads the 64 bindings of `atMostSixtyFourValuesAreShared` in a minute at most; resolving each from the ones before it, again for each, took 2^63 steps for the last.
- **Mutants (CX-D9-R6):** `chosen values counted inside` is killed by `whatIsInADiscardedCopyIsNotCounted` (62 bytes, one binding; the mutant's 65). `an element of anything folds` is F5's element check alone, killed on a list that says `data` and holds an integer.
- **This file (CX-D9-R7):** the sentence that said the CLI omits `UplcNames.uniquify` is gone; the CLI text was fixed in the second round.

Corpus after the third review: the same sizes for all 133 validators as before it, 609,289 in all.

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

Found in passing: JuLC's Java VM accepts `constrData 0 ([] : list integer)`, which the ledger's unlifting rejects; D9 does not fold it.

## D3 with equality on every tag

See the [proposed D3 amendment](d3-tag-equality.md) for the change to ADR-079 and the counterexample
for an ordering guard. The compact compiler tries per-type checking functions for eligible datum and
redeemer roots. Both candidates use equality for tags, including Bool and Optional. The default
compiler level is unchanged.

| FLAT measurement | Bytes |
|---|---:|
| PV11_SAFE | 733,114 |
| Compact before D3, sizes-m5.tsv | 609,150 |
| Compact with D3, sizes-m4b.tsv | 596,399 |

Across the same 133 compiled validators, 128 shrank and five tied relative to compact before D3.
The reduction is 12,751 bytes (2.09%). Ten more sources already failed at the safe level. These
measurements compare encoded size only. No equivalence to a corresponding Aiken program is assumed.

The earlier range-guarded implementation measured 592,630 bytes. Keeping equality costs 3,769 bytes
in aggregate and removes a new failure on host-only inputs. The regression tests exercise a normal
validator and a generic guard that accepts precisely when the check returns false.

The checker's selection still needs independent review. The V3 export is input to the separate
Haskell replay task. Passing the Java tests alone does not establish identical ledger logs.

## M4c and D9 review notes

[sizes-m4c.tsv](sizes-m4c.tsv) records the 15 December baseline at b628a03d.
Its compiler main sources match 694ff9bb (#377). It contains the same 133
names and safe lengths as M4b. The compact total is 593,144 bytes, down
3,255 from M4b. Of these programs, 113 shrank and 20 tied. Times are
indicative only. This is a size measurement, without a per-input cost claim.

D9 requires a byte saving when accepting each proposal. Later proposals
can change index lengths and padding, leaving zero marginal bytes for an
earlier binding. Its execution cost remains. Keep the decompiler and
verifier corrections in #373 together with #368. Land the integer encoding
fix in #365 before relying on repeated whole-program encoding for huge literals.
See also the [operand source snapshot](operand-limits.md).

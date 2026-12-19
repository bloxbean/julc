# ADR-086 — Direct recursion in COMPACT preview 2

Proposed for #356. Amends ADR-079 I6 and D10, ADR-082, ADR-083 and ADR-085.
Requires review before merge.

## Context, current behavior and goal

COMPACT preview 1 runs a guarded direct recursion trial only on explicit request.
Promote that one trial under a new exact profile ID. Keep the existing guarded
matcher, failure semantics and all SAFE and source-map builds intact. Additional
projection sharing, moving loop inputs and selecting combinations from #398
are out of scope. O9 remains independent and off by default.

## Decision and invariants

- Resolve compact and the default to pv11-compact-preview2 on PV11. Reject the
  retired preview1 pin rather than silently changing the bytes it names.
  Keep the old Java experiment request valid and idempotent on COMPACT for
  recorded replays. Disabling pv11.direct-recursion.v1 always takes priority.
- Run ordinary compact first. On each eligible boundary candidate, also try
  ADR-082 section 1 before D5/D6, D7 and D9. Cap work at two trials per side.
  No second frontend, lookup or baseline optimization. Emit the trial only
  when eligible and strictly smaller in complete FLAT bytes. Report only
  the winning steps. Preserve ordinary compact on ties. Propagate errors.
- Match only the exact Z shape. The step must immediately return a lambda,
  every use of self must be a direct call and all uses of a shared Z must
  qualify. Obtaining the next lambda cannot evaluate the body. Evaluate each
  argument once before its body, including a failing or logging argument.
  Preserve lexical identity, termination, first failure, ordered effects,
  representation, all argument checks and acceptance under ADR-079.
- No new data assumptions, short circuiting, skipped decoding or early exit.
  D3 and O9 keep their own eligibility and failure contracts. The selected
  candidate must still pass ledger eligibility. Size is not a cost guarantee.

## Alternatives, compatibility and risks

Keeping the opt-in avoids extra compilation work but misses measured loop
savings. Unconditional replacement can grow scripts. Selecting all draft
experiments introduces path cost increases. The profile change can alter
hashes, addresses and budgets. Retain the original artifacts and compiler
to reproduce an earlier build. In Java the disable override gives the
previous compact trial for comparisons. SAFE is still available.
Recognition of a higher-level loop is best effort. Decompilation must
preserve the script's arity and must not guess a signature.

The decompiler currently misses an entry lambda behind a let-bound
recursive helper, even in SAFE. Extend its bounded root substitution only
for the exact Z or self-application combinator applied to a step of the
form `lambda self. lambda arg. body`. Each construction reaches a lambda
in constant steps without entering the body. Keep the closure and expansion
checks, and use the same predicate in disassembly. An arbitrary application
or an unguarded step could fail, log or diverge, so must remain opaque.

## Affected modules, milestones and verification

1. Change the compiler profile and trial gate. Check Java, CLI, annotation
   processor, MCP and Gradle pins, disabled rules and source maps.
2. Compare decoded programs with the previous trial, JVM and VM backends.
   Check recursive arguments, aliases, rejection, delayed effects, generated
   terms, D3, independent O9 settings and decompiler arity.
3. Check the size corpus and ADR-079 cost gate against SAFE. Also compare
   CPU and memory per path with the previous compact output, including
   failures. Review any increase before promotion. Replay through the
   independent ledger evaluator and record coverage and outstanding gates.

## Open questions

How much compiler time should additional trials cost? Finite tests cannot
establish universal budget bounds. No production safety claim follows.

## Review evidence

The JuLC replay compared both profiles on 64 compiling sources. The new
default reproduced the explicitly enabled trial byte for byte. Of those
scripts, 27 shrank and 37 were unchanged. Across the 60 with inputs,
all 771 runs kept their decisions and observed effects. Relative to preview
1, 247 used less CPU and memory and none used more of either. Relative
to SAFE, the same three rejections as before exceeded one or both costs.
The sets exclude sources rejected by the compiler. These are sample
results, not constraints enforced by a compiler cost model.

The tests replay reported rewrite sites using de Bruijn indices independently
of compiler binder identity. They also check generated terms, invalid
candidates, strict arguments, shared helpers and nested recursion. The
differential suite decodes both outputs before comparing executions. For
release, retain the ADR-079 combination and downstream checks, including
the live DevKit transaction gate. An offline replay cannot confirm inclusion
in a block.

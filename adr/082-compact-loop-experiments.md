# ADR-082 — Opt-in compact loop experiments

Proposed for review. JuLC #356.

## Context, goals and scope

A signatory scan can keep looking after a match. Another entry can fail to
decode. Replacing the scan with an early success, comparing raw Data instead
of bytes or relying on the declared ledger type could change acceptance.
The current compiler also emits a general fixed point combinator on calls
that are always direct. Reduce administrative work while retaining every
iteration, check, branch and effect. Do not introduce new language features,
change ledger encoding or alter a released configuration.

## Invariants and decision

The compiler API accepts individually named, versioned experiments with
PV11_COMPACT. The empty set is the default. A source-map build stays on the
existing safe path. Other levels reject these options. A disabled experiment
cannot fire. Record the selection in the test corpus. No change to CLI,
plugin or annotation processor defaults. Recompilation with a new selection
may change hashes and addresses.

Start from the already eligible program on each side of the existing
boundary fork. Compare against the ordinary compact result on that same
side. An experiment must win strictly on complete encoded FLAT bytes, pass
the same eligibility checks and retain its own report. A tie keeps the
ordinary result. Never re-run the frontend, lookup or baseline optimizer.
Do not use display names, Java types or comments as evidence. Check every
binder by declaration, including under shadowing. Use bounded passes and
stack-safe walks.

### 1. Direct recursion (pv11.direct-recursion.v1)

Select this rule with
```java
new CompilerOptions().setOptimizationLevel(OptimizationLevel.PV11_COMPACT)
        .enableCompactExperiment("pv11.direct-recursion.v1");
```

Before compact inlining, match exactly Z = λf. R R, where both copies of
R are λx. f (λv. (x x) v). The argument must be a step λself. λa. body.
Every use of self must be the function of an application. For a let alias of
Z every use must be such a step application. Otherwise leave the whole
group alone. Replace Z by λf. f f and each self read by self self in the
corresponding step. Reuse the original declarations.

With call by value, Z step evaluates to λa. body with self bound to the
forwarding lambda. On each call it evaluates the argument and unfolds one
step. The replacement first obtains the next lambda by applying the step
to itself, then evaluates the argument. Obtaining this lambda consists
solely of variable reads, an application and returning a lambda. It cannot
run the body, fail, log or diverge. In both forms the same argument is
evaluated once, before the same body, with the recursion invariant restored.
Induction on finite unfoldings gives the same observable prefixes, including
on nontermination. Partial results and delayed calls retain their captured
variables. Arbitrary steps, escaping self references, incomplete aliases,
unmatched combinators and unguarded self application are excluded. No
assumption of data well-formedness, Boolean accumulator or list shape is
needed. Keep the null-list guard and byte operations.

### 2. Prefer whole field reads (pv11.projection-prefix.v1)

D7 normally visits the arguments of a repeated projection first. Binding
an inner call can leave only a three-step alias application, too small
for D7 to share. Try a separate D7 traversal that first considers the
entire saturated projection (head, tail, either pair field, unpacking
a constructor, list, map, bytes or integer). If that fails, descend as
usual. Keep D7's identity, force count, scope, alias, cost and work checks.
Disabling D7 also disables this alternative. O15 in PIR is unchanged.

At the point of the additional binding attempt the unit leads its scope.
D7's unit grammar excludes logging, lambdas and control flow throughout
the arguments. The binding executes the original unit intact, preserving
its internal evaluation order, including the first failure. Only successful
evaluations reach the other reads. No totality assumption or movement
across a guard is needed. On a path with no repeat the D7 bound remains
three extra machine steps per executed binding. A shorter script alone
does not guarantee cheaper execution on all inputs.

The alternate traversal reports all its sites under its own ID.
Test by expanding the bindings, replaying effects and costs, and checking
short records, shadowing, traces and disabled or unprofitable rules.

### 3. Strict loop input (pv11.loop-input.v1)

For a nested token lookup the compiler often emits
`let xs = unMapData value in ((Z step) xs)`. D5 does not infer that
constructing a loop closure is trivial. After ordinary inlining, replace
`let x = V in ((builder step) x)` by `((builder step) V)` when x is
read exactly once and that read is the displayed argument. Permit only
literal Z or λf. f f, or a variable directly let-bound to either. The
step must be a literal λself. λa. body. Disabling D5 suppresses this trial.
This rule also works without the direct recursion experiment.

By the unfolding argument above, either application constructs a lambda
in a fixed finite number of machine steps, without entering the body.
No other function or intervening operation is allowed. The old argument
is evaluated exactly once before the first iteration. No argument can
be captured, including by a loop that closes over an outer binding. A
successful argument saves an application, a lambda and a variable. A
failing argument can pay for building the closure first, as with D5b.
Simultaneous replacements only move strict arguments, and an inner match
inside a step body cannot change its two initial lambdas.

Preserve first-match behavior, duplicate entries, the null-list guard,
head and tail calls, byte operations, key comparisons and value decodes.
Replacing head and tail calls by a list case would need a new exception
to ADR-079 I3 and is excluded. Test malformed maps, missing keys, early
and late matches, failing inputs, captured variables, aliases, effects
and the cost of long traversals.

### 4. Selection when several experiments are enabled

A cumulative trial can miss a smaller output. For example the fixed point
rewrite can increase the number of self reads enough to offset a gain
from projection sharing. Try each of the seven nonempty configurations
fully enabled by the caller. The order is fixed, independent of the order
of option calls. Keep the ordinary result on ties, then prefer the earlier
trial. The winning steps alone appear in the report. No new rewrite or
extra frontend call is involved. Scripts that had selected several rules
may change hashes again.

Use a fixed table so the maximum is explicit. Generating a power set
as new rules are added would make future compile time unbounded in the
number of rules. With all three enabled there can be eight compact runs
per side of the boundary fork. This compile-time tradeoff is only for
opt-in experiments. Verify selection against independently compiled
subsets, including disables, order independence and a tie. Check that
default scripts retain their bytes. Smaller FLAT size remains the only
selection metric. A rarely taken path can still become more expensive.

## Alternatives, risks and affected stages

A source rewrite of the standard library would change ordinary builds.
Matching a library name could select an unrelated method. Dropping unused
decoders could mask failures. The proposed change affects only julc-compiler
UPLC compaction and options, plus test corpus recording and replay in
julc-difftest. Reusing code in the presence of higher-order calls can change
costs. A byte win is not a cost proof. Additional compilation work and less
recognizable recursion for tooling are reasons to keep this experimental.
No production or decompiler compatibility claim.

## Milestones and verification

1. Gate direct recursion, including signatory scans. Compare with the switch
   off, pin alias and escape counterexamples, check malformed suffixes after
   a match, oversized byte strings, repeated calls, traces, errors, budgets,
   determinism, source maps and deep terms.
2. Investigate already evaluated field reads independently.
3. Investigate guarded map traversal independently.
4. Audit validator wrappers before considering any change. No removal of
   purpose, argument or boundary checks is authorized by this decision.

Replay actual scripts across VMs and the offline ledger evaluator. Report
JuLC sizes and per-path costs separately. Budget exhaustion is inconclusive.
Promotion, further rules, deployment and whether the decompiler should
recover these loops are open questions for review.

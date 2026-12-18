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

## Current behavior and scope

PV11_SAFE is the default. Ordinary PV11_COMPACT runs the D5/D6 rounds,
D7 and D9 on each eligible lowering. This proposal implements only the
first trial under the ADR-079 amendment. When explicitly requested, it
adds one alternative to ordinary compact on each side of the boundary
fork (I6). It runs direct recursion before the ordinary passes (D10) and
reports the selected trial's steps (D11). The existing comparison between
boundary lowerings is unchanged. Other combinations remain outside this
decision.

## Invariants and decision

Preserve termination behavior, evaluation order, the first failure,
ordered traces, data representation and all parameter and boundary checks.
Use the same eligible input on both trials and retain lexical binding
identities. Each declaration has one binder and every read stays in scope.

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

## Alternatives, risks and affected stages

A source rewrite of the standard library would change ordinary builds.
Matching a library name could select an unrelated method. Dropping unused
decoders could mask failures. The proposed change affects only julc-compiler
UPLC compaction and options, plus test corpus recording and replay in
julc-difftest. Reusing code in the presence of higher-order calls can change
costs. A shorter encoding can cost more to execute. Additional compilation work and less
recognizable recursion for tooling are reasons to keep this experimental.
Production use and decompiler compatibility require separate review.

## Milestones and verification

1. Gate direct recursion, including signatory scans. Compare with the switch
   off, pin alias and escape counterexamples, check malformed suffixes after
   a match, oversized byte strings, repeated calls, traces, errors, budgets,
   determinism, source maps and deep terms.
2. Investigate already evaluated field reads independently.
3. Investigate guarded map traversal independently.
4. Audit validator wrappers before considering any change. No removal of
   purpose, argument or boundary checks is authorized by this decision.

### Continuous checks

Run the direct recursion checks with the Gradle wrapper under JDK 25.

```sh
./gradlew :julc-difftest:test --tests '*DirectRecursionDifferentialTest' \
    :julc-compiler:test --tests '*DirectRecursionTest' --tests '*StrictSignaturesTest' \
    :julc-compiler:pairCaseTest --tests '*StrictSignaturesTest'
```

The differential test uses the ADR-063 JVM executor through the standard
runner. A separate compilation must select direct recursion, shrink the
ordinary compact script, survive FLAT decoding and agree with the JVM on
value or failure and traces. It must also agree with ordinary compact on
the UPLC error and stay within its CPU and memory use for every tested
path. Run an accumulator loop and non-tail recursion with an effectful
argument. Include empty inputs, successes and a failure at every reachable
iteration. Treat exhausted budgets and timeouts as inconclusive and fail
these tests on any inconclusive result.

Record the selection and any explicit override for replay. Apply both
only at PV11_COMPACT. Keep the ADR-068 frozen level list intact. Exercise
the recorded options explicitly in the differential suite.

## Open questions and promotion

How should a future selector protect costs on paths without measurements?
Should the decompiler recover these loops? Keep the default and ordinary
compact unchanged pending separate review. Before promotion require the
ADR-079 inverse checks where reversible, effect comparisons, combinations,
fuzzing, mutation tests, size corpus, cross-VM and ledger replay. Evaluate
per-path costs against ordinary compact and SAFE. Finite samples cannot
establish that every possible input stays within the same budget.

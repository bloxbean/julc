<p align="center">
  <img src="static/julc-logo.svg" height="200" alt="JuLC — Java UPLC Compiler for Cardano" width="100%"/>
</p>

<p align="center">
  <a href="https://github.com/bloxbean/julc/actions/workflows/build.yml"><img src="https://github.com/bloxbean/julc/actions/workflows/build.yml/badge.svg" alt="Build & Test"/></a>
  <a href="https://central.sonatype.com/artifact/org.julclang/julc-core"><img src="https://img.shields.io/maven-central/v/org.julclang/julc-core.svg?label=Maven%20Central" alt="Maven Central"/></a>
  <a href="#using-snapshot-builds"><img src="https://img.shields.io/maven-metadata/v?metadataUrl=https%3A%2F%2Frepo.bloxbean.org%2Fmaven%2Fsnapshots%2Forg%2Fjulclang%2Fjulc-core%2Fmaven-metadata.xml&strategy=latestProperty&label=snapshot" alt="Latest development snapshot"/></a>
  <a href="https://github.com/bloxbean/julc/releases"><img src="https://img.shields.io/github/v/release/bloxbean/julc?include_prereleases&label=release" alt="GitHub Release"/></a>
  <a href="LICENSE"><img src="https://img.shields.io/github/license/bloxbean/julc.svg" alt="License"/></a>
  <img src="https://img.shields.io/badge/Java-25-orange.svg" alt="Java 25"/>
  <img src="https://img.shields.io/badge/Plutus-V3-blue.svg" alt="Plutus V3"/>
</p>

> ## **Preview Status**
> **JuLC** is currently in preview and under active development. Core functionality is available and usable for experimentation and testnet development, but some language features and edge cases are still being implemented and hardened.
>
> APIs and compiler behavior may change between releases. **Production use is not yet recommended**.

# JuLC

**Java UPLC Compiler for Cardano**

*Pronounced “jool-see” (J-U-L-C), or simply “jules”*

Write Cardano smart contracts in Java and compile them to Plutus V3 UPLC. JuLC provides a complete
toolchain: a Java-subset compiler, a pluggable VM for local evaluation, a standard library of on-chain
operations, and first-class integration with [cardano-client-lib](https://github.com/bloxbean/cardano-client-lib).

## Evaluation backends

JuLC supports two VM choices for local evaluation: its pure-Java VM and the
[Scalus](https://scalus.org/) backend. Both can evaluate JuLC-generated UPLC.
The Java VM integrates with JuLC's complete compiler-target provenance for
explicit protocol-aware evaluation and cost selection. The Scalus adapter also
implements the explicit-target SPI, but Scalus 1.1.0 has no certified ledger
target in JuLC: those calls throw `UnsupportedOperationException` at the
backend-capability gate before evaluation. Its language-only compatibility API
remains available for V1/V2/V3 evaluation and
uses live supplied cost arrays when configured, subject to the documented
Scalus V1/V2 PV11 cost-field limitations. Scalus remains a valuable independent
cross-check of generated programs. Huge thanks to the Scalus team for building and
open-sourcing a high-quality Plutus VM that made this project possible.

### Experimental Dijkstra evaluation

For the Java VM, use `LedgerEvaluationTarget.pv12(PlutusLanguage.PLUTUS_V4)` or
select V1, V2 or V3 at the same protocol. Pass that target to script decoding
and evaluation. Configure the matching language and version when supplying a
cost vector. The raw VM returns the result term to the caller. Ledger callers
must require unit for V3 and V4. The compiler still targets V3 at PV11.
When the supplied network parameters report protocol major 12,
`JulcTransactionEvaluator.evaluateTx` automatically uses the experimental
Musashi W51 rules for standalone transactions. Use `evaluateDijkstra` for batches.
See [ADR-087](adr/087-dijkstra-evaluation.md) for the release pins and remaining checks.

## Features

- **Java-to-UPLC compiler** — write validators in a familiar Java subset, compile to Plutus V3
- **Typed ledger access** — `ScriptContext`, `TxInfo`, `TxOut`, `Value` with typed field access and chaining
- **Records and sealed interfaces** — data modeling with pattern matching, switch expressions, and exhaustiveness checking
- **Strict typed boundaries** — canonical datum/redeemer tags, arities, fields, containers, and productive recursion are checked before validator code
- **Instance methods** — `list.contains()`, `value.lovelaceOf()`, `map.get()`, `optional.isPresent()` and more
- **Lambda expressions and HOFs** — `ListsLib.map()`, `filter()`, `foldl()`, `any()`, `all()`, `find()`, `zip()`
- **Nested loops** — for-each and while loops with nesting, multi-accumulator, and break support
- **Standard library** — 11 libraries: math, lists, maps, values, intervals, crypto, bitwise, output, address, contexts, byte strings
- **@NewType** — zero-cost type aliases for single-field records
- **Tuple2/Tuple3** — generic tuples with auto-unwrapping field access
- **Type.of() factories** — `PubKeyHash.of(bytes)`, `PolicyId.of(bytes)`, etc. for ledger hash types
- **JulcList/JulcMap** — typed collection interfaces with IDE autocomplete for on-chain methods
- **Multi-validator** — `@MultiValidator` for handling multiple script purposes (mint + spend + withdraw, etc.) in a single compiled script
- **Annotation processor** — `@SpendingValidator`, `@MintingValidator`, `@MultiValidator`, `@Entrypoint` for compile-time code generation
- **Pluggable VM** — choose the pure-Java VM or Scalus backend for local UPLC evaluation
- **Testkit** — test validators locally without a running node
- **Gradle plugin** — compile validators and bundle on-chain sources as part of your build
- **cardano-client-lib integration** — deploy and submit transactions with compiled scripts

## Modules

| Module | Description |
|--------|-------------|
| `julc-core` | UPLC AST, CBOR/FLAT serialization |
| `julc-vm` | VM SPI interface |
| `julc-vm-java` | Pure-Java VM backend (the default) |
| `julc-vm-scalus` | Scalus-based VM backend |
| `julc-ledger-api` | ScriptContext, TxInfo, and ledger types |
| `julc-compiler` | Java source to UPLC compiler |
| `julc-stdlib` | On-chain standard library |
| `julc-testkit` | Testing utilities for validators |
| `julc-cardano-client-lib` | cardano-client-lib integration |
| `julc-gradle-plugin` | Gradle build plugin |
| `julc-annotation-processor` | Compile-time annotation processor |
| `julc-verification` | Typed Java security-property annotations and processors |

## Known Limitations

JuLC compiles a safe subset of Java to UPLC. Key limitations to be aware of:

- **`default` branches in switch expressions** work as catch-alls for uncovered variants, but prefer explicit cases for all variants of sealed interfaces for clarity
- **`@Param` fields**: always use `PlutusData` as the type for `@Param` fields. Other supported types are `byte[]`, `BigInteger`, `String`, records, sealed interfaces, and `@NewType`. **Never** use `PlutusData.BytesData`, `PlutusData.MapData`, `PlutusData.ListData`, or `PlutusData.IntData` — these cause double-wrapping and cross-library type mismatches at runtime
- **No `Function.apply()`** — lambdas work with HOFs (`list.map(x -> ...)`, `list.filter(...)`) but cannot be stored in `Function<T,R>` variables and called via `.apply()`
- **Immutable variables** — variables cannot be reassigned except as loop accumulators in `while`/`for-each`

For the full list of compiler limitations and workarounds, see the [Compiler Limitations](docs/src/content/docs/getting-started.md#16-compiler-limitations) section in the Getting Started guide.

## Examples Repositories
- [julc-helloworld](https://github.com/bloxbean/julc-helloworld) - A simple vesting contract with on-chain and off-chain code, plus tests
- [julc-examples](https://github.com/bloxbean/julc-examples) - A collection of more complex validators demonstrating various features and patterns

## Quick Start

### Dependencies

```groovy
dependencies {
    implementation "org.julclang:julc-stdlib:${julcVersion}"
    implementation "org.julclang:julc-ledger-api:${julcVersion}"

    // Annotation processor -- compiles validators during javac
    annotationProcessor "org.julclang:julc-annotation-processor:${julcVersion}"

    // Test: choose a VM backend for local evaluation
    testImplementation "org.julclang:julc-testkit:${julcVersion}"
    testImplementation "org.julclang:julc-vm:${julcVersion}"

    // Java VM: supports CompileResult-aware protocol target propagation
    testRuntimeOnly "org.julclang:julc-vm-java:${julcVersion}"

    // Scalus VM: supported alternative for direct UPLC evaluation and cross-checking
    // testRuntimeOnly "org.julclang:julc-vm-scalus:${julcVersion}"
}
```

Only one VM backend is required. If both are present, JuLC selects the Java VM
by default; select `Scalus` explicitly when an independent evaluation is
desired. The Scalus adapter implements target propagation, but its public
explicit-target gate remains closed until a profile passes the complete
[ADR-033 certification matrix](adr/033-scalus-protocol-aware-ledger-target-evaluation.md#certification-evidence).

For detailed dependencies, check the [getting started](docs/src/content/docs/getting-started.md) guide or the `julc-helloworld` example at https://github.com/bloxbean/julc-helloworld.

### Compiler target

JuLC currently compiles exactly one profile:
`plutus-v3-pv11-uplc-1.1.0`. Existing APIs default to that named profile;
“latest” is intentionally not a target, and unknown future protocol versions
fail closed. The target contract and process for adding later protocol versions
are documented in
[ADR-031](adr/031-pv11-first-compiler-target-and-future-protocol-evolution.md).

```java
var options = new CompilerOptions()
        .setTarget(CompilerTarget.PLUTUS_V3_PV11);
var compiler = new JulcCompiler(StdlibRegistry.defaultRegistry(), options);
```

The Gradle plugin accepts the same stable profile ID:

```groovy
julc {
    target = 'plutus-v3-pv11-uplc-1.1.0'
}
```

### Choosing an optimization level

The [default is `compact`](adr/085-compact-default.md) across the compiler,
Gradle, CLI and annotation processor. It starts with the `safe` result and
selects a smaller eligible script when available. Ties, ineligible candidates
and source-map builds keep the safe output.

| Interface | Default | Select the previous default |
| --- | --- | --- |
| Java | `new CompilerOptions()` | `new CompilerOptions().setOptimizationLevel(OptimizationLevel.SAFE)` |
| Gradle | `./gradlew compileJulc` | `julc { optimization = 'safe' }` |
| CLI | `julc build .` | `julc build . --optimization safe` |
| javac | Omit `-Ajulc.optimization` | `-Ajulc.optimization=safe` |

For repeated list indexing, either level accepts **list-to-array promotion**
(O9). It defaults to off. To try it with compact scripts, run
`julc build . --list-to-array-promotion` or use

```groovy
julc {
    listToArrayPromotion = true
}
```

The equivalent Java configuration is

```java
var options = new CompilerOptions().setListToArrayPromotion(true);
```

Conversion reads the entire list, even on some paths that skip all indexed
reads. Measure budgets for short and empty loops as well as long ones. See the [option reference](docs/src/content/docs/reference/cost-model-profiles.md)
for the failure behavior and migration from `costed`.

The [compact preview](adr/079-whole-program-script-size.md) includes shared
boundary checks. [COMPACT preview 2](adr/086-compact-direct-recursion.md)
also tries guarded direct recursion for eligible loops and recursive calls.
It keeps the existing code on a size tie. **Rebuilding with the new default can
change script hashes, addresses and execution budgets.** Retain the script, promotion setting and resolved profile
ID when [reproducing a build](docs/src/content/docs/reference/hash-stability.md).
The [release notes](docs/src/content/docs/reference/release-notes.md) cover
migration and advanced settings.

Compilation requires no cost model.
Benchmarks pin `plutus-v3-pv11-costs-v1`; transaction evaluation uses parameters
supplied by the caller or integration. See the
[cost model profile catalog](docs/src/content/docs/reference/cost-model-profiles.md)
for the immutable snapshot, compatibility aliases and provenance policy.

For direct annotation-processor configuration, pass
`-Ajulc.target=plutus-v3-pv11-uplc-1.1.0`. Supporting a later protocol version
will add a separately pinned compiler target and feature matrix; it will not
silently change this default.

### Current Preview Version

**`0.1.0-pre21`**

```groovy
ext.julcVersion = '0.1.0-pre21'
```

Releases are on Maven Central, so `mavenCentral()` is the only repository a release needs.

### Using Snapshot Builds

Development snapshots are in the BloxBean Maven repository, one version per commit: the version carries the Git
commit hash for traceability, e.g. `0.1.0-pre19-1a2b3c4-SNAPSHOT`. The newest one is on the snapshot badge above
and in the [version list](https://repo.bloxbean.org/maven/snapshots/org/julclang/julc-core/maven-metadata.xml).
Snapshot builds of the CLI, the playground, the WebAssembly bundles and the shadow jars, when published, are
listed in `https://repo.bloxbean.org/dist/snapshots/julc/latest.json` and kept for 30 days.

To use snapshots, add the BloxBean snapshot repository:

**Gradle**

```groovy
repositories {
    mavenCentral()
    maven {
        url = uri('https://repo.bloxbean.org/maven/snapshots')
        mavenContent { snapshotsOnly() }
    }
}
```

**Maven**

```xml
<repositories>
    <repository>
        <id>bloxbean-snapshots</id>
        <url>https://repo.bloxbean.org/maven/snapshots</url>
        <releases>
            <enabled>false</enabled>
        </releases>
        <snapshots>
            <enabled>true</enabled>
        </snapshots>
    </repository>
</repositories>
```

Then use the snapshot version in your dependencies:

```groovy
implementation "org.julclang:julc-stdlib:${julcVersion}"
```

### Write a Spending Validator

```java
import java.math.BigInteger;
import org.julclang.core.PlutusData;
import org.julclang.ledger.PubKeyHash;
import org.julclang.ledger.ScriptContext;
import org.julclang.ledger.TxInfo;
import org.julclang.stdlib.annotation.Entrypoint;
import org.julclang.stdlib.annotation.SpendingValidator;

@SpendingValidator
public class VestingValidator {
    record VestingDatum(PubKeyHash beneficiary, BigInteger deadline) {}

    @Entrypoint
    static boolean validate(VestingDatum datum, PlutusData redeemer, ScriptContext ctx) {
        TxInfo txInfo = ctx.txInfo();

        // Check that the beneficiary signed the transaction
        boolean signed = txInfo.signatories().contains(datum.beneficiary());

        // Check that the deadline has passed (lower bound of valid range > deadline)
        // Just a dummy check to demonstrate using the datum's deadline field.
        boolean pastDeadline = datum.deadline().compareTo(BigInteger.ZERO) > 0;

        return signed && pastDeadline;
    }
}
```

### Write a Minting Validator with Sealed Interface Redeemer

```java
import java.math.BigInteger;
import org.julclang.ledger.ScriptContext;
import org.julclang.ledger.TxInfo;
import org.julclang.stdlib.annotation.Entrypoint;
import org.julclang.stdlib.annotation.MintingValidator;

@MintingValidator
public class TokenPolicy {
    sealed interface Action permits Mint, Burn {}
    record Mint(BigInteger amount) implements Action {}
    record Burn() implements Action {}

    @Entrypoint
    static boolean validate(Action action, ScriptContext ctx) {
        TxInfo txInfo = ctx.txInfo();
        return switch (action) {
            case Mint m -> m.amount().compareTo(BigInteger.ZERO) > 0 && !txInfo.signatories().isEmpty();
            case Burn b -> true;
        };
    }
}
```

### Write a Multi-Validator (Mint + Spend)

```java
import org.julclang.core.PlutusData;
import org.julclang.ledger.ScriptContext;
import org.julclang.stdlib.annotation.Entrypoint;
import org.julclang.stdlib.annotation.MultiValidator;
import org.julclang.stdlib.annotation.Purpose;

@MultiValidator
public class TokenManager {

    @Entrypoint(purpose = Purpose.MINT)
    static boolean mint(PlutusData redeemer, ScriptContext ctx) {
        return !ctx.txInfo().signatories().isEmpty();
    }

    @Entrypoint(purpose = Purpose.SPEND)
    static boolean spend(PlutusData redeemer, ScriptContext ctx) {
        return true;
    }
}
```

### Load Compiled Script at Runtime

During a Gradle build, the `@SpendingValidator` and `@MintingValidator` annotated classes are compiled to UPLC and saved as JSON files in `META-INF/plutus/` inside the JAR. You can load these compiled scripts at runtime using `JulcScriptLoader`:

```java
PlutusV3Script script = JulcScriptLoader.load(VestingValidator.class);
// Use `script` for transaction building with cardano-client-lib
```

### Programmatically Compile and Evaluate

```java
var stdlib = StdlibRegistry.defaultRegistry();
var compiler = new JulcCompiler(stdlib);

var result = compiler.compile(javaSource);
if (!result.hasErrors()) {
    Program program = result.program();
    CompilerTarget target = result.target();
    // Ready for serialization and on-chain deployment with explicit provenance
}
```

### Test Locally

```java
// Java VM: preferred target-aware evaluation. This passes result.target()
// through to the VM. With only Scalus present, the implemented target-aware
// path currently throws UnsupportedOperationException because no Scalus
// 1.1.0 target
// has passed ADR-033 certification.
var evalResult = ValidatorTest.evaluate(result, datum, redeemer, scriptContext);

// Scalus compatibility cross-check: use the language-only API. Configured
// V1/V2/V3 calls receive live protocol cost arrays; see ADR-033 for the audited
// V1/V2 PV11 fields that Scalus 1.1.0 reference-fills or ignores.
// var scalus = JulcVm.create("Scalus");
// var evalResult = scalus.evaluateWithArgs(
//         result.program(), List.of(datum, redeemer, scriptContext));

assertTrue(evalResult.isSuccess());
```

Passing the `CompileResult` lets `julc-testkit` hand the exact compiler target
to the VM. The testkit's raw `Program` overload assumes JuLC's current
V3/PV11 compiler target when provenance is unavailable. The Scalus adapter
implements this explicit-target testkit path, but throws
`UnsupportedOperationException` while its certification set is empty. Use the
Java VM for canonical target-aware
evaluation and Scalus's language-only overloads for an independent
compatibility cross-check. See
[ADR-033](adr/033-scalus-protocol-aware-ledger-target-evaluation.md#certification-evidence).

## Requirements

- **Java 25+**
- **Node.js 22+** when building/testing this repository (JavaScript codec tests; no Cardano node required)
- **Gradle 9+**

## Documentation

| Guide | Description |
|-------|-------------|
| [Getting Started](docs/src/content/docs/getting-started.md) | Comprehensive guide: validators, data modeling, collections, control flow, stdlib, testing, deployment |
| [API Reference](docs/src/content/docs/reference/api-reference.md) | All supported types, operators, methods, and ledger access |
| [Standard Library Guide](docs/src/content/docs/stdlib/stdlib-guide.md) | All 14 stdlib libraries with usage examples |
| [Advanced Guide](docs/src/content/docs/guides/advanced-guide.md) | Low-level PlutusData patterns, type casting, raw list/map manipulation, debugging |
| [For-Loop Patterns](docs/src/content/docs/guides/for-loop-patterns.md) | For-each, while, nested loops, multi-accumulator, break |
| [Library Developer Guide](docs/src/content/docs/reference/library-developer-guide.md) | Writing `@OnchainLibrary` modules and PIR API |
| [Troubleshooting](docs/src/content/docs/reference/troubleshooting.md) | Every compiler error, common mistakes, and FAQ |
| [Compiler Developer Guide](docs/src/content/docs/internals/compiler-developer-guide.md) | Internal architecture for compiler contributors |

## License

MIT

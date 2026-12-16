# Aligned counter for issue #356

Run at the repository root with JDK 25.

```sh
./gradlew :julc-compiler:test --tests '*MatchedCounterTest' \
  :julc-compiler:pairCaseTest --tests '*MatchedCounterTest'
```

Both scripts require a typed State datum and a script payment credential on
spend. Both derive the token from the transaction id and two big-endian index
bytes. Neither has parameters or source maps. Keep the historical PlainCounter
fixture and its token-name regression separate.

The hex files contain raw FLAT. The original PV11_SAFE program in
`control.flat.hex` is the output of this directory's initial Java fixture,
compiled with the default stdlib on #368 at 0047282c. Keep that program
fixed when the candidate changes. The test checks the script hashes, including
the language tag and CBOR wrapper, and evaluates decoded FLAT with each script's
own hash. Some contexts deliberately violate ledger invariants. For instance,
the missing-datum case leaves the inline datum intact. An empty mint satisfies
the counter's universal check. This fixture is for comparison only.

To reproduce the Aiken reference, use Aiken v1.1.23+8949565 and the adjacent
stdlib v3.0.0 manifest. Run from this directory.

```sh
work=$(mktemp -d)
mkdir "$work/validators"
cp ../aiken-counter/aiken.toml "$work/"
patch -o "$work/validators/counter.ak" ../aiken-counter/counter.ak < naming.diff
(cd "$work" && aiken build --trace-level silent)
python3 - "$work/plutus.json" <<'PY'
import json, pathlib, sys
entry = json.loads(pathlib.Path(sys.argv[1]).read_text())["validators"][0]
wrapped = bytes.fromhex(entry["compiledCode"])
assert wrapped[:3] == bytes.fromhex("590703")
assert wrapped[3:] == bytes.fromhex(pathlib.Path("aiken.flat.hex").read_text())
print(entry["hash"])
PY
```

The gate compares acceptance with Aiken and checks failure text within JuLC
on Java and Truffle. Aiken may fail at a different operation. Complete builtin
failure logs still need the independent Haskell gate before release.

The pinned JuLC source is `MatchedCounter.java.txt` from 2e15af5a.
`CompactCounter.java.txt` is the candidate. It uses CompactLookupLib for asset and ADA reads,
quantity checks and spending input searches. The original source must keep its PV11_SAFE hash.

## Results on the aligned pair

Raw FLAT bytes with JDK 25.0.4 and the compiler stack through #368.
The last column uses the aligned Aiken program of 1,795 bytes throughout.

| Change | PV11_SAFE | PV11_COMPACT | Compact vs Aiken |
|---|---:|---:|---:|
| Original aligned Java | 2,784 | 2,300 | +28.13% |
| Share token and ADA searches | 2,456 | 2,049 | +14.15% |
| Check quantities recursively | 2,258 | 1,918 | +6.85% |
| Share the input search | 2,118 | 1,839 | +2.45% |

Default checks use a JuLC ceiling of 1,839 raw FLAT bytes. For a justified
change, replay all backends and document the semantics, old and new sizes
and accepted budgets before updating this ceiling. Run
`./gradlew :julc-compiler:referenceBenchmark` separately for the pinned
external decisions, hash and 105% check. The 36 common cases include early and late matches. Four extra JuLC
cases cover duplicate input references and malformed inputs after a match.
The Java and Truffle budgets must agree. On accepting paths the compact
candidate must stay within **both** the fixed safe reference and the
candidate's safe CPU and memory usage.

The final input search saves 79 bytes. Relative to the previous compact
step, the original Create case costs 614,685 more CPU and 2,360 more memory,
while the original spending cases cost 208,845 more CPU and 601 more memory.
Across the initial 32 cases, each accepted compact path costs less than the
original aligned compact program in both measures. Some rejects cost more,
by up to 368,000 CPU and 2,300 memory on the malformed inner map.

This comparison measures an explicit source change on one pair. It makes
no claim about automatic improvements, script hash stability after adoption,
or equivalence for every possible datum and context.

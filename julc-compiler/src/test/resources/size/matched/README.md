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
`CompactCounter.java.txt` is the candidate. It opts into sharing the token
and ADA lookup. The original source must keep its PV11_SAFE hash.

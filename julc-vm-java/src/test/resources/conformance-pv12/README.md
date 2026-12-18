# Official PV12 evaluation vectors

The archive contains the unmodified [evaluation corpus](https://github.com/IntersectMBO/plutus/tree/889179340895f53f3fbf00502d220fedfbb5b737/plutus-conformance/test-cases/uplc/evaluation)
from the [Plutus 1.73.0.0 source revision](https://chap.intersectmbo.org/package/plutus-ledger-api-1.73.0.0/)
used by the Dijkstra ledger reference. The upstream license is included.

Rebuild from a checkout of IntersectMBO/plutus with Git archive.

```sh
git archive --format=zip -9 889179340895f53f3fbf00502d220fedfbb5b737 \
  plutus-conformance/LICENSE plutus-conformance/test-cases/uplc/evaluation > plutus-1.73.0.0.zip
shasum -a 256 plutus-1.73.0.0.zip
```

The checked-in archive has SHA-256 `7b72e9be964d89e90dcde61c47ca183a0bbe6110ba16a497ef3ebf4db78f6f08`.

Run `./gradlew :julc-vm-java:test --tests '*PlutusConformanceTest.dijkstra*'`.
The upstream suite supplies UPLC results and budgets. JuLC selects the PV12 V4
ledger target for these tests. Text and FLAT cover overlapping programs.

| Input | Cases | Exact CPU and memory | Evaluation failures | Parse or decode errors |
| --- | ---: | ---: | ---: | ---: |
| Text | 1,102 | 796 | 240 | 66 |
| FLAT | 999 | 752 | 240 | 7 |

The separate batch 7 check runs 91 of these text cases for each of V1–V4,
including 73 numeric budgets per language. See ADR-079 for the pre-fork suite.

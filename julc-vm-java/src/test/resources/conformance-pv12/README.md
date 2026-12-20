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

### Historical PV12 prices

Run `./gradlew :julc-vm-java:test --tests '*PlutusConformanceTest*'`.
The extra V4 run uses the exported Musashi W49a parameters for all 2,101
official inputs. The same 1,548 numeric CPU and memory expectations apply.
The text and FLAT corpora overlap.

The fixture in `../cost-model/musashi-60.json` contains just
`stateBefore.esLState.utxoState.ppups.currentPParams.costModels` from
the Haskell ledger-state export at block 62,914, epoch 60,
`90f76eee8015a32711446f3453fa277d90da96c7d2ecd65c75c315c4f370a889`.
At 11.2 Dijkstra block 246,136, epoch 61,
`34b13040cedf6583bd690aa0cb16d4a9e916fd54987227ecf2eb07cd1b3e520f`,
the V1, V2 and V3 arrays were identical. The 251 V4 integers in that
export and the Dijkstra genesis match the first 251 Musashi V4 integers.
The test pins their SHA-256 digest over big-endian signed 64-bit words.

[Plutus tagWithParamNames](https://github.com/IntersectMBO/plutus/blob/889179340895f53f3fbf00502d220fedfbb5b737/plutus-ledger-api/src/PlutusLedgerApi/Common/ParamName.hs)
pads short vectors with maxBound. Keep each language's own coefficients.
The 350 V3 prices differ from the first 350 V4 prices for InsertCoin,
UnionValue, UnValueData and ScaleValue. The regression checks all supplied
prices by round trip, all trailing prices on the W49a models, and actual
CEK charges or budget exhaustion across batches 1, 5 and 7.

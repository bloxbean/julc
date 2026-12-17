# PV11 operand checks

Source snapshot for `BuiltinOperandLimitsTest` and `BuiltinOperandLimitsPropertyTest`.
Paths below are relative to [PlutusCore at f92b7d7d](https://github.com/IntersectMBO/plutus/tree/f92b7d7d/plutus-core/plutus-core/src/PlutusCore).
When updating the VM, compare the active semantics variant, input types and
result types separately. Retest each limit and the first value beyond it.

| Definition | Lines | Check |
| --- | --- | --- |
| Default/Universe/Cardano.hs | 9–19 | Inclusive CInteger bounds −2^262143 through 2^262143−1 and CByteString maximum 65,536 bytes |
| Default/Universe.hs | 584, 637–640, 824–858 | Int via Int64 and checked integer and byte string inputs |
| Default/Builtins.hs | 1093, 1196–1206, 1220, 1236 | Bounded arithmetic and ordering inputs in the checked variant, plain Integer equality in every variant and plain ByteString result of append |
| Bitwise.hs | 81–87, 99–117 | Separate conversion limits of 4,096 input and 8,192 output bytes |
| Value.hs | 452–461 | valueData total size at most 40,000 |
| Crypto/BLS12_381/G1.hs | 150–166 | Hash-to-group domain separation tag at most 255 bytes |

In particular, ordering is unsafe as a substitute for tag equality on arbitrary
host inputs. Ledger decoding cannot exercise every such host value.

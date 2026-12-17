use cardano/transaction.{Transaction, OutputReference}
use aiken/collection/list


validator multisig(a: ByteArray, b: ByteArray, c: ByteArray) {
  spend(_datum: Option<Data>, r: Data, ref: OutputReference, tx: Transaction) {
    let x = list.has(tx.extra_signatories, a)
    let y = list.has(tx.extra_signatories, b)
    let z = list.has(tx.extra_signatories, c)
    (x && y) || (x && z) || (y && z)
  }
  else(_) { fail }
}

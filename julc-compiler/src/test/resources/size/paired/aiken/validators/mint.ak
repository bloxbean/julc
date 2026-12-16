use cardano/transaction.{Transaction}
use aiken/collection/list
use cardano/assets


validator mint(owner: ByteArray, token: ByteArray) {
  mint(r: Data, policy: ByteArray, tx: Transaction) {
    list.has(tx.extra_signatories, owner) && assets.quantity_of(tx.mint, policy, token) == 1
  }
  else(_) { fail }
}

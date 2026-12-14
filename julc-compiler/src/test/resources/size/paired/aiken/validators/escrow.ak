use cardano/transaction.{Transaction, OutputReference}
use aiken/collection/list
use aiken/interval.{Finite}

pub type Action { Release Refund }
validator escrow(buyer: ByteArray, seller: ByteArray, deadline: Int) {
  spend(_datum: Option<Data>, r: Action, ref: OutputReference, tx: Transaction) {
    let ready = when tx.validity_range.lower_bound.bound_type is {
      Finite(t) -> t >= deadline
      _ -> False
    }
    let x = list.has(tx.extra_signatories, buyer)
    let y = list.has(tx.extra_signatories, seller)
    when r is {
      Release -> x && y
      Refund -> ready && x
    }
  }
  else(_) { fail }
}

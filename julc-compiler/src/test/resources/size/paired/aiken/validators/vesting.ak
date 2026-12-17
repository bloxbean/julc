use cardano/transaction.{Transaction, OutputReference}
use aiken/collection/list
use aiken/interval.{Finite}


validator vesting(owner: ByteArray, beneficiary: ByteArray, deadline: Int) {
  spend(_datum: Option<Data>, r: Data, ref: OutputReference, tx: Transaction) {
    let ready = when tx.validity_range.lower_bound.bound_type is {
      Finite(t) -> t >= deadline
      _ -> False
    }
    list.has(tx.extra_signatories, owner) || (ready && list.has(tx.extra_signatories, beneficiary))
  }
  else(_) { fail }
}

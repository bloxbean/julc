use cardano/transaction.{Transaction}
use aiken/collection/list
use cardano/governance.{Voter, DelegateRepresentative}


validator voting(owner: ByteArray) {
  vote(r: Data, voter: Voter, tx: Transaction) {
    when voter is {
      DelegateRepresentative(_) -> list.has(tx.extra_signatories, owner)
      _ -> False
    }
  }
  else(_) { fail }
}

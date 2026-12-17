use cardano/transaction.{Transaction, OutputReference}
use aiken/collection/list
use cardano/assets
use cardano/address.{VerificationKey}


validator transfer(receiver: ByteArray, policy: ByteArray, token: ByteArray, minimum: Int) {
  spend(_datum: Option<Data>, r: Data, ref: OutputReference, tx: Transaction) {
    list.foldl(tx.outputs, 0, fn(o, sum) {
      if o.address.payment_credential == VerificationKey(receiver) {
        sum + assets.quantity_of(o.value, policy, token)
      } else { sum }
    }) >= minimum
  }
  else(_) { fail }
}

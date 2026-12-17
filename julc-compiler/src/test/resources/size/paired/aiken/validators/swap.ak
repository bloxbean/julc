use cardano/transaction.{Transaction, OutputReference}
use aiken/collection/list
use cardano/assets


validator swap(policy: ByteArray, token: ByteArray) {
  spend(_datum: Option<Data>, r: Data, ref: OutputReference, tx: Transaction) {
    expect Some(input) = transaction.find_input(tx.inputs, ref)
    expect [out] = list.filter(tx.outputs, fn(o) {o.address == input.output.address})
    let x = assets.lovelace_of(input.output.value)
    let y = assets.quantity_of(input.output.value, policy, token)
    let a = assets.lovelace_of(out.value)
    let b = assets.quantity_of(out.value, policy, token)
    x > 0 && y > 0 && a > 0 && b > 0 && ((a > x && b < y) || (a < x && b > y)) && a * b >= x * y
  }
  else(_) { fail }
}

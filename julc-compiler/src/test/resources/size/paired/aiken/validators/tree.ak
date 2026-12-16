use cardano/transaction.{Transaction, OutputReference}

pub type Tree { Leaf(Int) Node(Tree, Tree) }
pub type Check { tree: Tree, expected: Int }
fn total(t: Tree) -> Int {
  when t is {
    Leaf(n) -> n
    Node(l, r) -> total(l) + total(r)
  }
}
validator tree {
  spend(_datum: Option<Data>, r: Check, ref: OutputReference, tx: Transaction) {
    total(r.tree) == r.expected
  }
  else(_) { fail }
}

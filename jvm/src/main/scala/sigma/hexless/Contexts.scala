package sigma.hexless

import org.ergoplatform.{ErgoBox, ErgoLikeContext, ErgoLikeTransaction}
import org.ergoplatform.validation.ValidationRules

import sigma.{Colls, Header}
import sigma.ast.{ErgoTree, EvaluatedValue, SType}
import sigma.data.AvlTreeData
import sigma.util.Extensions.EcpOps
import sigma.interpreter.ContextExtension
import sigma.serialization.{GroupElementSerializer, SigmaSerializer}
import sigma.crypto.CryptoConstants
import sigmastate.eval._
import sigmastate.interpreter.CErgoTreeEvaluator.DefaultEvalSettings

/** The contexts a script is evaluated in. Built as the reference's own ErgoLikeContextTesting.dummy builds one
  * (a test helper, so reproduced here). */
object Contexts {
  private val dummyPubkey: Array[Byte] = GroupElementSerializer.toBytes(CryptoConstants.dlogGroup.generator)

  /** SELF alone: value 1000000, creation height 0, transaction id 32 zero bytes, index 0, the given registers R4..R9;
    * no headers, no data inputs, no other inputs; the tree's version is attached as the evaluator needs it. `vars` are the context extension. */
  def selfOnly(tree: ErgoTree, regs: Map[Int, EvaluatedValue[SType]], vars: Map[Byte, EvaluatedValue[SType]],
               height: Int, activated: Int): ErgoLikeContext = {
    val registers: ErgoBox.AdditionalRegisters = regs.map { case (n, v) => ErgoBox.nonMandatoryRegisters(n - ErgoBox.startingNonMandatoryIndex) -> v }
    val self = new ErgoBox(1000000L, tree, Colls.emptyColl, registers, ErgoBox.allZerosModifierId, 0.toShort, 0)
    val preHeader = CPreHeader(0, parentId = Colls.emptyColl[Byte], timestamp = 3, nBits = 0, height = height,
      minerPk = GroupElementSerializer.parse(SigmaSerializer.startReader(dummyPubkey)).toGroupElement, votes = Colls.emptyColl[Byte])
    new ErgoLikeContext(AvlTreeData.dummy, Colls.emptyColl[Header], preHeader, IndexedSeq.empty, IndexedSeq(self),
      ErgoLikeTransaction(IndexedSeq(), IndexedSeq()), 0, ContextExtension(vars), ValidationRules.currentSettings,
      DefaultEvalSettings.scriptCostLimitInEvaluator, 0L, activated.toByte).withErgoTreeVersion(tree.version)
  }

  /** The group generator's encoding, the miner key when none is given. */
  def defaultMinerPk: Array[Byte] = dummyPubkey

  /** Input `index` of `tx` as the reference builds its context when validating it: `boxes` are the boxes the inputs spend
    * (in input order), `dataBoxes` those the data inputs read; the pre-header is `CPreHeader(blockVersion, parent id zeros,
    * timestamp, nBits 0, height, minerPk, no votes)`; no headers; the extension is that input's own; SELF is `boxes(index)`
    * and the tree's version is attached as the evaluator needs it. */
  def forInput(tx: ErgoLikeTransaction, boxes: IndexedSeq[ErgoBox], dataBoxes: IndexedSeq[ErgoBox], index: Int, height: Int,
               timestamp: Long, minerPk: Array[Byte], blockVersion: Byte, activated: Int): ErgoLikeContext = {
    val preHeader = CPreHeader(blockVersion, parentId = Colls.fromArray(Array.fill[Byte](32)(0)), timestamp = timestamp, nBits = 0, height = height,
      minerPk = GroupElementSerializer.parse(SigmaSerializer.startReader(minerPk)).toGroupElement, votes = Colls.emptyColl[Byte])
    new ErgoLikeContext(AvlTreeData.dummy, Colls.emptyColl[Header], preHeader, dataBoxes, boxes, tx, index,
      tx.inputs(index).spendingProof.extension, ValidationRules.currentSettings,
      DefaultEvalSettings.scriptCostLimitInEvaluator, 0L, activated.toByte).withErgoTreeVersion(boxes(index).ergoTree.version)
  }
}

// A package under `sigma` so the kit can call `private[sigma]` members (ErgoTree's raw constructor).
package sigma.hexless

import scala.collection.immutable.ListMap

import scorex.crypto.authds.ADKey
import scorex.crypto.hash.Blake2b256
import scorex.util.bytesToId
import scorex.util.encode.Base16

import org.ergoplatform.{DataInput, ErgoAddressEncoder, ErgoBox, ErgoBoxCandidate, ErgoLikeTransaction, Input}
import org.ergoplatform.ErgoBox.NonMandatoryRegisterId

import sigma.{Coll, Colls, Evaluation, VersionContext}
import sigma.ast.{BoxConstant, Constant, DeserializationSigmaBuilder, ErgoTree, EvaluatedValue, SCollection, SOption,
  STuple, SType, SCollectionType, Value}
import sigma.ast.ErgoTree.HeaderType
import sigma.ast.syntax.{SValue, SigmaPropValue}
import sigma.compiler.SigmaCompiler
import sigma.compiler.ir.CompiletimeIRContext
import sigma.data.{CBigInt, CBox, CSigmaProp, CUnsignedBigInt, Digest32Coll, RType, SigmaBoolean}
import sigma.interpreter.{ContextExtension, ProverResult}
import sigma.serialization.{ConstantSerializer, ErgoTreeSerializer, SigmaSerializer, ValueSerializer}

/** The helpers a hexless build script can call. Each one builds a JVM object with sigma-state's own constructors; the
  * bytes come from the library's serializers when the result is printed. Nothing here writes bytes by hand. */
object Kit {

  /** Hex to bytes. Spaces and newlines are ignored. */
  def hex(s: String): Array[Byte] = Base16.decode(s.replaceAll("\\s", "")).get

  /** Bytes to lower-case hex. */
  def toHex(b: Array[Byte]): String = Base16.encode(b)

  /** Blake2b256 of the label's UTF-8 bytes: 32 bytes, to use as a transaction id, a box id or a token id that
    * stays the same from run to run. */
  def label(s: String): Array[Byte] = Blake2b256(s.getBytes("UTF-8"))

  /** Blake2b256 of any bytes. */
  def blake2b256(b: Array[Byte]): Array[Byte] = Blake2b256(b)

  /** An ErgoTree for `root`, with the header the JVM builds for `version` (the size bit is set for version 1 and
    * up, as `ErgoTree.headerWithVersion` requires). `segregate = true` moves the constants into the constants table
    * (`ErgoTree.withSegregation`). `root` is cast to a SigmaProp value without a check, so an ill-typed root (a bare
    * ValUse, an Int) builds too. */
  def tree(root: SValue, version: Int = 3, segregate: Boolean = false): ErgoTree = {
    val header = ErgoTree.headerWithVersion(ErgoTree.ZeroHeader, version.toByte)
    val prop   = root.asInstanceOf[SigmaPropValue]
    if (segregate) ErgoTree.withSegregation(header, prop) else ErgoTree.withoutSegregation(header, prop)
  }

  /** An ErgoTree with exactly this header byte and constants table: no bits are added. For headers the normal
    * constructors refuse to make (a version above 0 without the size bit, unknown flag bits). */
  def rawTree(header: Int, constants: Seq[Constant[SType]], root: SValue): ErgoTree =
    new ErgoTree(HeaderType @@ header.toByte, constants.toIndexedSeq, Right(root.asInstanceOf[SigmaPropValue]))

  /** Compiles ErgoScript with sigma-state 6.0.7's own compiler (mainnet prefix), then wraps the result as `tree`
    * does. The script must have type SigmaProp. `env` binds names used in the script to constants. */
  def compile(script: String, version: Int = 3, segregate: Boolean = false, env: Map[String, Any] = Map()): ErgoTree = {
    val activated = VersionContext.current.activatedVersion
    val prop = VersionContext.withVersions(activated, version.toByte) {
      val compiler = SigmaCompiler(ErgoAddressEncoder.MainnetNetworkPrefix)
      val IR = new CompiletimeIRContext
      compiler.compile(env, script)(IR).buildTree
    }
    require(prop.tpe.isSigmaProp, s"the script's type is ${prop.tpe}, not SigmaProp: $prop")
    tree(prop, version, segregate)
  }

  /** The expression ErgoScript compiles to, without wrapping it in a tree (any type). */
  def compileExpr(script: String, env: Map[String, Any] = Map()): SValue = {
    val compiler = SigmaCompiler(ErgoAddressEncoder.MainnetNetworkPrefix)
    val IR = new CompiletimeIRContext
    compiler.compile(env, script)(IR).buildTree
  }

  /** A constant of type `tpe` from a plain Scala value. The value is converted the way the JVM holds data of that
    * type: Seq or Array to Coll, Array[Byte] to Coll[Byte], a pair to a Tuple2 (a 3+ tuple to a Coll[Any]), Option
    * stays Option, BigInt or BigInteger to the JVM BigInt (or UnsignedBigInt for SUnsignedBigInt), a SigmaBoolean
    * to a SigmaProp, an ErgoBox to a Box. Values that already are JVM data (Coll, GroupElement, ...) pass through. */
  def const(tpe: SType, value: Any): Constant[SType] =
    Constant[SType](data(tpe, value).asInstanceOf[SType#WrappedType], tpe)

  /** The JVM data for a plain Scala value of type `tpe` (what `const` puts in the constant). */
  def data(tpe: SType, value: Any): Any = (tpe, value) match {
    case (_, c: Coll[_]) => c
    case (SCollectionType(SByteT()), a: Array[Byte]) => Colls.fromArray(a)
    case (SCollectionType(elem), s: Seq[_]) => coll(elem, s.map(data(elem, _)))
    case (SCollectionType(elem), a: Array[_]) => coll(elem, a.toSeq.map(data(elem, _)))
    case (t: STuple, p: Product) if t.items.length == 2 && p.productArity == 2 =>
      (data(t.items(0), p.productElement(0)), data(t.items(1), p.productElement(1)))
    case (t: STuple, p: Product) if t.items.length == p.productArity =>
      Colls.fromArray[Any](t.items.zip(p.productIterator.toSeq).map { case (it, v) => data(it, v) }.toArray)(sigma.AnyType)
    case (o: SOption[_], opt: Option[_]) => opt.map(data(o.elemType, _))
    case (sigma.ast.SUnsignedBigInt, b: BigInt) => CUnsignedBigInt(b.bigInteger)
    case (sigma.ast.SUnsignedBigInt, b: java.math.BigInteger) => CUnsignedBigInt(b)
    case (_, b: BigInt) => CBigInt(b.bigInteger)
    case (_, b: java.math.BigInteger) => CBigInt(b)
    case (_, sb: SigmaBoolean) => CSigmaProp(sb)
    case (_, b: ErgoBox) => CBox(b)
    case (_, v) => v
  }

  private object SByteT { def unapply(t: SType): Boolean = t == sigma.ast.SByte }

  private def coll(elem: SType, items: Seq[Any]): Coll[Any] = {
    val rt = Evaluation.stypeToRType(elem).asInstanceOf[RType[Any]]
    Colls.fromItems[Any](items: _*)(rt)
  }

  /** A register value holding a box (BoxConstant). */
  def boxConst(b: ErgoBox): Constant[SType] = BoxConstant(CBox(b)).asInstanceOf[Constant[SType]]

  /** An output candidate. `tokens` are (token id, amount); `regs` maps R4..R9 to values, for example
    * `Map(R4 -> IntConstant(1))`. Registers must be contiguous from R4, as the serializer requires. */
  def candidate(value: Long, tree: ErgoTree, height: Int, tokens: Seq[(Array[Byte], Long)] = Nil,
                regs: Map[NonMandatoryRegisterId, EvaluatedValue[_ <: SType]] = Map()): ErgoBoxCandidate = {
    val toks = tokens.map { case (id, amount) => (Digest32Coll @@ Colls.fromArray(id), amount) }.toArray
    new ErgoBoxCandidate(value, tree, height, Colls.fromArray(toks), regs)
  }

  /** A box: the candidate as output `index` of the transaction whose id is `txId` (for example `label("tx-a")`). */
  def box(c: ErgoBoxCandidate, txId: Array[Byte], index: Int = 0): ErgoBox = c.toBox(bytesToId(txId), index.toShort)

  /** An input spending the box with id `boxId` (pass `someBox.id`). `ext` is the context extension, variable id to
    * value; it is written in the map's order (a Map of up to 4 entries keeps insertion order, use a ListMap for
    * more). */
  def input(boxId: Array[Byte], proof: Array[Byte] = Array.emptyByteArray,
            ext: scala.collection.Map[Int, EvaluatedValue[_ <: SType]] = Map()): Input = {
    val values = ListMap(ext.toSeq.map { case (k, v) => k.toByte -> v }: _*)
    Input(ADKey @@ boxId, ProverResult(proof, ContextExtension(values)))
  }

  /** A data input reading the box with id `boxId`. */
  def dataInput(boxId: Array[Byte]): DataInput = DataInput(ADKey @@ boxId)

  /** A transaction. Its id, the bytes it signs and every output's box id are printed with it. */
  def tx(inputs: Seq[Input], dataInputs: Seq[DataInput], outputs: Seq[ErgoBoxCandidate]): ErgoLikeTransaction =
    new ErgoLikeTransaction(inputs.toIndexedSeq, dataInputs.toIndexedSeq, outputs.toIndexedSeq)

  /** A transaction without data inputs. */
  def tx(inputs: Seq[Input], outputs: Seq[ErgoBoxCandidate]): ErgoLikeTransaction = tx(inputs, Nil, outputs)

  // ── reading existing bytes back into JVM objects (to start from a vector's bytes and change one part) ──────
  /** A transaction from its bytes (ErgoLikeTransactionSerializer, under the current versions). */
  def parseTx(h: String): ErgoLikeTransaction = ErgoLikeTransaction.serializer.fromBytes(hex(h))

  /** A box from its bytes (ErgoBox.sigmaSerializer). */
  def parseBox(h: String): ErgoBox = ErgoBox.sigmaSerializer.fromBytes(hex(h))

  /** A tree from its bytes (ErgoTreeSerializer.DefaultSerializer). `checkType = false` skips the
    * root-type check (rule 1001), so a tree whose root is not a SigmaProp still parses instead of
    * coming back unparsed. */
  def parseTree(h: String, checkType: Boolean = true): ErgoTree =
    ErgoTreeSerializer.DefaultSerializer.deserializeErgoTree(
      SigmaSerializer.startReader(hex(h)), SigmaSerializer.MaxPropositionSize, checkType)

  /** A constant (type then data) from its bytes. */
  def parseConst(h: String): Constant[SType] =
    ConstantSerializer(DeserializationSigmaBuilder).deserialize(SigmaSerializer.startReader(hex(h)))

  /** Any value from its bytes, as ValueSerializer reads a script's body. */
  def parseValue(h: String): SValue = ValueSerializer.deserialize(SigmaSerializer.startReader(hex(h)))

  /** Prints `x` now, the way the result is printed. */
  def show(x: Any): Unit = Printer.printTop(x, None)

  /** Prints `x` now, under a heading. */
  def show(heading: String, x: Any): Unit = Printer.printTop(x, Some(heading))
}

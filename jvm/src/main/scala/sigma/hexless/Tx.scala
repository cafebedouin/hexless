package sigma.hexless

import scala.collection.mutable.ArrayBuffer
import scala.util.Try

import scorex.crypto.authds.ADKey

import org.ergoplatform.{DataInput, ErgoBoxCandidate, ErgoLikeTransaction, Input}
import org.ergoplatform.ErgoBox.{BoxId, TokenId}

import sigma.{Colls, VersionContext}
import sigma.data.Digest32Coll
import sigma.serialization.SigmaSerializer

/** `hexless tx`: a transaction's bytes element by element, read the way the reference's
  * ErgoLikeTransactionSerializer.parse reads them (ErgoLikeTransaction.scala), each with its byte range. */
object Tx extends Main.Command {
  val usage: String =
    """usage: hexless tx <hex | @file> [--activated N] [--tree N] [--no-context] [--bytes]
      |  Every input (box id, proof, context-extension values), data input, the token table and every output
      |  (value, tree, creation height, tokens, registers, a box held in a register included), each with its
      |  byte range [start,end); then the transaction id, each output's box id, and whether the reference
      |  writes the same bytes back.
      |  The parse runs under VersionContext.withVersions(activated, tree), default 3 and 3 (a block of
      |  version 4); --no-context parses outside any version context instead. --bytes adds each element's hex.""".stripMargin

  final case class El(start: Int, end: Int, what: String, lines: Seq[String], parts: Seq[(Int, Int, String)])
  final case class Walk(els: Seq[El], stop: Option[(Int, String)], tx: Option[ErgoLikeTransaction])

  /** Walks `bytes` as a transaction on one reader, recording each element; stops where the reference throws. */
  def walk(bytes: Array[Byte]): Walk = {
    val els = ArrayBuffer[El]()
    val r = SigmaSerializer.startReader(bytes)
    def el(s: Int, what: String, lines: Seq[String] = Nil, parts: Seq[(Int, Int, String)] = Nil): Unit =
      els += El(s, r.position, what, lines, parts)
    val inputs = ArrayBuffer[Input]()
    val dataInputs = ArrayBuffer[DataInput]()
    val outputs = ArrayBuffer[ErgoBoxCandidate]()
    val stop = Try {
      var s = r.position
      val nIn = r.getUShort()
      el(s, s"inputs: $nIn")
      for (i <- 0 until nIn) {
        s = r.position
        val in = Input.serializer.parse(r)
        inputs += in
        val proof = in.spendingProof.proof
        val ext = in.spendingProof.extension.values
        el(s, s"input $i: box ${Cli.hex(in.boxId)}, proof ${proof.length} bytes${if (proof.nonEmpty) " " + Cli.hex(proof) else ""}, extension ${ext.size} value(s)",
          ext.toSeq.map { case (k, v) => s"var $k: ${Pretty.value(v)}" })
      }
      s = r.position
      val nData = r.getUShort()
      el(s, s"data inputs: $nData")
      for (i <- 0 until nData) {
        s = r.position
        val d = DataInput(ADKey @@ r.getBytes(BoxId.size))
        dataInputs += d
        el(s, s"data input $i: box ${Cli.hex(d.boxId)}")
      }
      s = r.position
      val nTok = r.getUIntExact
      val tokens: Array[TokenId] = Array.fill(nTok)(Digest32Coll @@@ Colls.fromArray(r.getBytes(TokenId.size)))
      el(s, s"token table: $nTok${if (nTok > 0) tokens.map(t => Cli.hex(t.toArray)).mkString(" (", ", ", ")") else ""}")
      s = r.position
      val nOut = r.getUShort()
      el(s, s"outputs: $nOut")
      for (i <- 0 until nOut) {
        s = r.position
        val c = ErgoBoxCandidate.serializer.parseBodyWithIndexedDigests(tokens, r)
        outputs += c
        val treeBytes = c.ergoTree.bytes
        val tAt = s + indexOf(bytes.slice(s, r.position), treeBytes)
        val lines =
          Seq(s"tree ${Cli.range(tAt, tAt + treeBytes.length, 0)} ${Cli.hex(treeBytes)}") ++
            c.additionalTokens.toArray.map { case (id, amount) => s"token ${Cli.hex(id.toArray)} amount $amount" } ++
            c.additionalRegisters.toSeq.sortBy(_._1.number).map { case (id, v) => s"R${id.number}: ${Pretty.value(v)}" }
        el(s, s"output $i: value ${c.value}, creation height ${c.creationHeight}, ${c.additionalTokens.length} token(s), ${c.additionalRegisters.size} register(s)",
          lines, Seq((tAt, tAt + treeBytes.length, s"output $i's tree")))
      }
      if (r.position != bytes.length)
        els += El(r.position, bytes.length, s"trailing bytes: ${Cli.hex(bytes.drop(r.position))}", Nil, Nil)
    }.failed.toOption.map(t => (r.position, Cli.errText(t)))
    val tx = if (stop.isEmpty) Some(new ErgoLikeTransaction(inputs.toIndexedSeq, dataInputs.toIndexedSeq, outputs.toIndexedSeq)) else None
    Walk(els.toList, stop, tx)
  }

  /** The element (and part) holding byte `at`, for `bytes diff --tx`. */
  def locate(w: Walk, at: Int): String =
    w.els.find(e => at >= e.start && at < e.end) match {
      case None => w.stop.filter(at >= _._1).fold("outside every element")(s => s"past where the reference stopped (byte ${s._1})")
      case Some(e) =>
        val head = if (e.what.length > 80) e.what.take(80) + "…" else e.what
        e.parts.find(p => at >= p._1 && at < p._2) match {
          case Some((ps, pe, what)) => s"$head [${e.start},${e.end}), inside $what [$ps,$pe), ${at - ps} bytes in"
          case None                 => s"$head [${e.start},${e.end}), ${at - e.start} bytes in"
        }
    }

  def inContext[T](activated: Int, tree: Int, none: Boolean)(f: => T): T =
    if (none) f else VersionContext.withVersions(activated.toByte, tree.toByte)(f)

  def run(args: Seq[String]): Int = {
    val a = new Cli.Args(args, Set("--activated", "--tree"))
    a.unknownFlags(Set("--no-context", "--bytes"))
    val bytes = Cli.readHex(a.positionals.headOption.orNull, "the transaction hex")
    val (act, tv, none) = (a.int("--activated", 3), a.int("--tree", 3), a.flag("--no-context"))
    inContext(act, tv, none) {
      val w = walk(bytes)
      println(s"tx ${bytes.length} bytes, ${if (none) "outside any version context" else s"under activated $act, tree $tv"}; ranges are [start,end) byte offsets")
      w.els.foreach { e =>
        println(Cli.range(e.start, e.end) + e.what)
        if (a.flag("--bytes")) println(s"${Cli.pad13}  bytes ${Cli.hex(bytes.slice(e.start, e.end))}")
        e.lines.foreach(l => println(s"${Cli.pad13}  $l"))
      }
      w.stop.foreach { case (at, err) => println(s"!! the reference stopped at byte $at: $err") }
      w.tx.foreach { tx =>
        println("the reference parses it")
        println(s"tx id: ${tx.id}")
        tx.outputs.zipWithIndex.foreach { case (o, i) => println(s"output $i box id: ${Cli.hex(o.id)}") }
        Try(ErgoLikeTransaction.serializer.toBytes(tx)).fold(
          t => println(s"written back: the reference fails to write it: ${Cli.errText(t)}"),
          back => {
            val (at, lines) = Cli.diff(bytes, back)
            if (at < 0) println("written back: the same bytes")
            else { println("written back: different bytes"); lines.foreach(l => println(s"  $l")) }
          })
      }
      if (w.stop.isDefined) 1 else 0
    }
  }

  private def indexOf(hay: Array[Byte], needle: Array[Byte]): Int = hay.indexOfSlice(needle.toSeq)
}

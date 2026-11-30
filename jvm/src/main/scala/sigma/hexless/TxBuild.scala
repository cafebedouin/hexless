package sigma.hexless

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Paths}

import scala.collection.immutable.ListMap

import org.ergoplatform.{ErgoBoxCandidate, ErgoLikeTransaction, Input, UnsignedErgoLikeTransaction}
import org.ergoplatform.ErgoBox.BoxId
import org.ergoplatform.validation.ValidationRules.CheckV6Type

import sigma.ast.{EvaluatedValue, SType}

/** `hexless tx` building: a transaction from flags or from the reference's JSON. Every byte is written by the
  * reference's serializers; an unsigned transaction's bytes are ErgoLikeTransaction.bytesToSign. */
object TxBuild {
  private def boxId(h: String, what: String): Array[Byte] = {
    val b = Cli.readHex(h, what)
    if (b.length != BoxId.size) Cli.usage(s"$what is ${BoxId.size} bytes of hex, '$h' is ${b.length}")
    b
  }

  /** `<box id>[,<var id>=<hex>]...` */
  private def input(spec: String, act: Int, tv: Int): Input = {
    val parts = spec.split(",", -1).toList
    val id = boxId(parts.head, "an input's box id")
    val ext = parts.tail.foldLeft(ListMap[Int, EvaluatedValue[_ <: SType]]()) { (m, kv) =>
      kv.split("=", 2) match {
        case Array(k, v) =>
          val n = scala.util.Try(k.trim.toInt).toOption.filter(i => i >= 0 && i <= 127).getOrElse(Cli.usage(s"a variable id is 0..127, not '$k'"))
          if (m.contains(n)) Cli.usage(s"variable $n is given twice for one input")
          val c = Tx.inContext(act, tv, false) {
            val value = try Cli.readConstant(v) catch {
              case e: Cli.UsageError => throw e
              case t: Throwable if !t.isInstanceOf[VirtualMachineError] => throw new IllegalArgumentException(s"variable $n is not a constant", t)
            }
            // the reference's context-extension parser checks each value with CheckV6Type (rule 1019)
            CheckV6Type(value)
            value
          }
          m + (n -> (c: EvaluatedValue[_ <: SType]))
        case _ => Cli.usage(s"an input's extension value is <var id>=<hex>, not '$kv'")
      }
    }
    Kit.input(id, Array.emptyByteArray, ext)
  }

  private def output(arg: String, act: Int, tv: Int): ErgoBoxCandidate = {
    val bytes = Cli.readHex(arg, "an output's box hex")
    Tx.inContext(act, tv, false)(Box.parse(bytes)) match {
      case Left(c)  => c
      case Right(b) => b.toCandidate
    }
  }

  private def readJsonSource(src: String): String =
    try { if (src == "-") Cli.readStdin() else new String(Files.readAllBytes(Paths.get(src)), StandardCharsets.UTF_8) } catch {
      case _: java.io.IOException => Cli.usage(s"cannot read the JSON file $src")
    }

  def run(a: Cli.Args): Int = {
    val (act, tv) = (a.activated(), a.treeVersion())
    // the bytes, and the id or JSON when asked for, all under --activated/--tree: a register's or extension
    // value's bytes can depend on the tree version, and the id and JSON are computed from the bytes
    val (bytes, line) = Tx.inContext(act, tv, false) {
      // (bytes, id, JSON with empty proofs) of the transaction asked for
      val (bytes, id, json) = a.str("--from-json") match {
        case Some(src) =>
          Json.parseTx(readJsonSource(src)) match {
            case Right(t) => (ErgoLikeTransaction.serializer.toBytes(t), () => t.id: String, () => Json.tx(t))
            case Left(u) =>
              (ErgoLikeTransaction.bytesToSign(u), () => u.id: String,
                () => Json.tx(new ErgoLikeTransaction(u.inputs.map(_.inputToSign), u.dataInputs, u.outputCandidates)))
          }
        case None =>
          val tx = Kit.tx(a.strs("--input").map(input(_, act, tv)), a.strs("--data-input").map(d => Kit.dataInput(boxId(d, "a data input's box id"))),
            a.strs("--output").map(output(_, act, tv)))
          (ErgoLikeTransaction.serializer.toBytes(tx), () => tx.id: String, () => Json.tx(tx))
      }
      (bytes, if (a.flag("--id")) id() else if (a.flag("--json")) json() else Cli.hex(bytes))
    }
    println(line)
    if (a.flag("--show")) Tx.show(bytes, act, tv, false, false) else 0
  }
}

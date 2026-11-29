package sigma.hexless

import scala.util.{Failure, Success, Try}

import scorex.util.encode.Base16

import org.ergoplatform.{DataInput, ErgoBox, ErgoBoxCandidate, ErgoLikeTransaction, Input, UnsignedErgoLikeTransaction}

import sigma.{Coll, VersionContext}
import sigma.ast.{Constant, ErgoTree, SType, Value}
import sigma.data.{CBox, RType, SigmaBoolean}
import sigma.interpreter.ContextExtension
import sigma.serialization.{DataSerializer, SigmaSerializer, TypeSerializer, ValueSerializer}

/** Prints a built object with its bytes, each field on its own line: `  <field>  <value>`. A field whose computation
  * throws prints `error: <class>: <message>` and the rest still print. */
object Printer {
  private val Cut = 4000

  private def hex(b: Array[Byte]): String = Base16.encode(b)
  /** One line (the library's toString can hold newlines, e.g. a method's description), at most Cut chars. */
  private def cut(s0: String): String = {
    val s = s0.replaceAll("\\s*\n\\s*", " ")
    if (s.length > Cut) s"${s.take(Cut)}…(${s.length} chars)" else s
  }
  private def errText(t: Throwable): String = Cli.causes(t).mkString(" <- ")

  private def field(name: String, value: => String): Unit = {
    val shown = Try(value) match {
      case Success(v) => v
      case Failure(t) => s"error: ${errText(t)}"
    }
    println(f"  $name%-14s $shown")
  }
  private def bytesField(name: String, b: => Array[Byte]): Unit = {
    Try(b) match {
      case Success(v) =>
        field(name, hex(v))
        field("length", s"${v.length} bytes")
      case Failure(t) => field(name, throw t)
    }
  }

  private def isTuple(p: Product): Boolean = p.getClass.getName.startsWith("scala.Tuple")

  def printTop(v: Any, heading: Option[String]): Unit = {
    heading.foreach(h => println(s"== $h =="))
    v match {
      case () | null => if (heading.isDefined) println("  ()")
      case s: Seq[_] => s.zipWithIndex.foreach { case (x, i) => printOne(s"[$i] ", x) }
      case m: scala.collection.Map[_, _] => m.foreach { case (k, x) => printOne(s"[$k] ", x) }
      case a: Array[_] if !a.isInstanceOf[Array[Byte]] => a.zipWithIndex.foreach { case (x, i) => printOne(s"[$i] ", x) }
      case p: Product if isTuple(p) => p.productIterator.zipWithIndex.foreach { case (x, i) => printOne(s"[$i] ", x) }
      case x => printOne("", x)
    }
  }

  private def writeType(t: SType): Array[Byte] = { val w = SigmaSerializer.startWriter(); TypeSerializer.serialize(t, w); w.toBytes }
  private def writeValue(v: Value[_ <: SType]): Array[Byte] = ValueSerializer.serialize(v)
  private def writeData(c: Constant[SType]): Array[Byte] = {
    val w = SigmaSerializer.startWriter(); DataSerializer.serialize(c.value, c.tpe, w); w.toBytes
  }

  private def header(h: Byte): String = {
    val b = h & 0xff
    f"0x$b%02x = version ${b & 0x07}, size bit ${if ((b & 0x08) != 0) 1 else 0}, " +
      s"constant segregation ${if ((b & 0x10) != 0) 1 else 0}" +
      (if ((b & 0xe0) != 0) f", other bits 0x${b & 0xe0}%02x" else "")
  }

  private def registers(c: ErgoBoxCandidate): Unit =
    c.additionalRegisters.toSeq.sortBy(_._1.number).foreach { case (id, v) =>
      val shown = v match {
        case Constant(cb: CBox, _) =>
          s"BoxConstant(box id ${hex(cb.ebox.id)}, value ${cb.ebox.value}, tree ${hex(cb.ebox.ergoTree.bytes)}, " +
            s"${cb.ebox.additionalRegisters.size} register(s))"
        case _ => cut(String.valueOf(v))
      }
      field(s"R${id.number}", s"$shown : ${v.tpe}")
      field(s"R${id.number} bytes", hex(writeValue(v)))
    }

  private def tokens(c: ErgoBoxCandidate): Unit =
    c.additionalTokens.toArray.zipWithIndex.foreach { case ((id, amount), i) =>
      field(s"token $i", s"${hex(id.toArray)} amount $amount")
    }

  def printOne(prefix: String, x: Any): Unit = x match {
    case t: ErgoTree =>
      println(s"${prefix}ErgoTree")
      bytesField("hex", t.bytes)
      field("header", header(t.header))
      field("constants", t.constants.length.toString)
      t.constants.zipWithIndex.foreach { case (c, i) =>
        field(s"constant $i", s"${cut(String.valueOf(c))} : ${c.tpe}")
      }
      field("root", t.root.fold(u => s"unparsed: ${errText(u.error)}", r => cut(String.valueOf(r))))
      field("root type", t.root.fold(_ => "-", r => String.valueOf(r.tpe)))

    case b: ErgoBox =>
      println(s"${prefix}ErgoBox")
      bytesField("hex", b.bytes)
      field("id", hex(b.id))
      field("tx id", b.transactionId)
      field("index", b.index.toString)
      field("value", b.value.toString)
      field("height", b.creationHeight.toString)
      field("tree", hex(b.ergoTree.bytes))
      tokens(b)
      registers(b)

    case c: ErgoBoxCandidate =>
      println(s"${prefix}ErgoBoxCandidate (bytes without tx id and index; in a transaction tokens are written as table indexes)")
      bytesField("hex", ErgoBoxCandidate.serializer.toBytes(c))
      field("value", c.value.toString)
      field("height", c.creationHeight.toString)
      field("tree", hex(c.ergoTree.bytes))
      tokens(c)
      registers(c)

    case t: ErgoLikeTransaction =>
      println(s"${prefix}ErgoLikeTransaction")
      bytesField("hex", ErgoLikeTransaction.serializer.toBytes(t))
      field("id", t.id)
      field("bytes to sign", hex(t.messageToSign))
      field("inputs", t.inputs.length.toString)
      field("data inputs", t.dataInputs.length.toString)
      field("outputs", t.outputCandidates.length.toString)
      t.outputs.zipWithIndex.foreach { case (o, i) => field(s"output $i id", hex(o.id)) }

    case t: UnsignedErgoLikeTransaction =>
      println(s"${prefix}UnsignedErgoLikeTransaction")
      field("id", t.id)
      bytesField("bytes to sign", t.messageToSign)

    case i: Input =>
      println(s"${prefix}Input")
      bytesField("hex", Input.serializer.toBytes(i))
      field("box id", hex(i.boxId))
      field("proof", s"${i.spendingProof.proof.length} bytes ${hex(i.spendingProof.proof)}")
      i.spendingProof.extension.values.foreach { case (k, v) => field(s"var $k", s"${cut(String.valueOf(v))} : ${v.tpe}") }

    case d: DataInput =>
      println(s"${prefix}DataInput")
      field("box id", hex(d.boxId))

    case e: ContextExtension =>
      println(s"${prefix}ContextExtension")
      bytesField("hex", ContextExtension.serializer.toBytes(e))

    case c: Constant[_] =>
      val k = c.asInstanceOf[Constant[SType]]
      println(s"${prefix}Constant")
      bytesField("hex", writeValue(k))
      field("type bytes", hex(writeType(k.tpe)))
      field("data bytes", hex(writeData(k)))
      field("value", cut(String.valueOf(k.value)))
      field("type", String.valueOf(k.tpe))

    case v: Value[_] =>
      val sv = v.asInstanceOf[Value[SType]]
      println(s"${prefix}Value (ValueSerializer bytes, constants inline: what ValueSerializer.deserialize reads back)")
      bytesField("hex", writeValue(sv))
      field("node", cut(String.valueOf(sv)))
      field("type", String.valueOf(sv.tpe))

    case t: SType =>
      println(s"${prefix}SType $t")
      field("hex", hex(writeType(t)))

    case b: Array[Byte] =>
      println(s"${prefix}bytes")
      bytesField("hex", b)

    case c: Coll[_] if c.tItem == sigma.ByteType =>
      println(s"${prefix}Coll[Byte]")
      bytesField("hex", c.asInstanceOf[Coll[Byte]].toArray)

    case b: CBox => printOne(prefix, b.ebox)

    case sb: SigmaBoolean =>
      println(s"${prefix}SigmaBoolean $sb")
      bytesField("hex", SigmaBoolean.serializer.toBytes(sb))

    case other =>
      println(s"${prefix}${other.getClass.getName}")
      field("value", cut(String.valueOf(other)))
  }
}

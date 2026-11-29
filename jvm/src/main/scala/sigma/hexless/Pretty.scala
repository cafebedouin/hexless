package sigma.hexless

import java.lang.reflect.Modifier
import scala.util.Try

import org.ergoplatform.ErgoBox

import sigma.Coll
import sigma.ast.{Constant, SMethod, SType, Value}
import sigma.data.{CBox, CSigmaProp, ProveDlog, ProveDHTuple, CAND, COR, CTHRESHOLD, SigmaBoolean, TrivialProp}
import sigma.serialization.GroupElementSerializer

/** Readable text for the reference's objects: types as ErgoScript writes them, data compactly, and an expression as
  * an indented tree with each node's field names. */
object Pretty {
  def cut(s0: String, n: Int = 300): String = {
    val s = s0.replaceAll("\\s*\n\\s*", " ")
    if (s.length > n) s"${s.take(n)}…(${s.length} chars)" else s
  }

  /** A type as ErgoScript writes it: Int, Coll[Byte], (Int, Boolean), Option[Box]. */
  def tpe(t: SType): String = Try(t.toTermString.replaceAll(",(?! )", ", ")).getOrElse(String.valueOf(t))

  /** Data, as a constant holds it: 42, 7L, Coll[Byte](0a0b), Coll(1, 2), (1, true), Some(..), Box(..). */
  def data(v: Any): String = cut(dataInner(v))
  private def dataInner(v: Any): String = v match {
    case c: Coll[_] if c.tItem == sigma.ByteType => s"Coll[Byte](${Cli.hex(c.asInstanceOf[Coll[Byte]].toArray)})"
    case c: Coll[_]   => s"Coll(${c.toArray.map(dataInner).mkString(", ")})"
    case (a, b)       => s"(${dataInner(a)}, ${dataInner(b)})"
    case Some(x)      => s"Some(${dataInner(x)})"
    case None         => "None"
    case b: CBox      => box(b.ebox)
    case sp: CSigmaProp => s"SigmaProp(${propText(sp.wrappedValue)})"
    case sb: SigmaBoolean => propText(sb)
    case g: sigma.GroupElement => Cli.hex(g.getEncoded.toArray)
    case b: ErgoBox   => box(b)
    case l: Long      => s"${l}L"
    case a: Array[Byte] => Cli.hex(a)
    case x            => String.valueOf(x)
  }

  private def point(p: sigma.crypto.EcPointType): String = Cli.hex(GroupElementSerializer.toBytes(p))

  /** A sigma proposition: the keys as 33-byte compressed hex, written by the reference's GroupElementSerializer. */
  def propText(sb: SigmaBoolean): String = sb match {
    case ProveDlog(p)             => s"ProveDlog(${point(p)})"
    case ProveDHTuple(g, h, u, v) => s"ProveDHTuple(g ${point(g)}, h ${point(h)}, u ${point(u)}, v ${point(v)})"
    case CAND(cs)                 => s"CAND(${cs.map(propText).mkString(", ")})"
    case COR(cs)                  => s"COR(${cs.map(propText).mkString(", ")})"
    case CTHRESHOLD(k, cs)        => s"CTHRESHOLD($k, ${cs.map(propText).mkString(", ")})"
    case t: TrivialProp           => String.valueOf(t)
    case other                    => String.valueOf(other)
  }

  def box(b: ErgoBox): String =
    s"Box(id ${Cli.hex(b.id)}, value ${b.value}, tree ${Cli.hex(b.ergoTree.bytes)}, height ${b.creationHeight}, " +
      s"${b.additionalTokens.length} token(s), ${b.additionalRegisters.size} register(s))"

  /** A register or extension value on one line, with its type. */
  def value(v: Value[_ <: SType]): String = v match {
    case c: Constant[_] => s"${data(c.value)} : ${tpe(c.tpe)}"
    case other          => s"${cut(String.valueOf(other))} : ${tpe(other.tpe)}"
  }

  // ── an expression as an indented tree ──────────────────────────────────────────────────────────────────────
  private val names = scala.collection.mutable.Map[Class[_], Seq[String]]()
  /** A case class's constructor parameter names (Scala 2.12 has no productElementNames). Read through Java
    * reflection so this works under GraalVM native-image: the class's declared, non-static, non-synthetic
    * fields in declaration order, skipping names containing `$` (Scala's `bitmap$0` and the like). */
  private def paramNames(p: Product): Seq[String] = names.getOrElseUpdate(p.getClass, Try {
    p.getClass.getDeclaredFields.toSeq.filter { f =>
      !Modifier.isStatic(f.getModifiers) && !f.isSynthetic && !f.getName.contains('$')
    }.map(_.getName)
  }.getOrElse(Nil))

  private def isNode(x: Any): Boolean = x.isInstanceOf[Value[_]]
  private def holdsNodes(x: Any): Boolean = x match {
    case s: Seq[_] => s.exists(isNode)
    case _         => false
  }
  private def isEmptyish(x: Any): Boolean = x match {
    case s: Iterable[_] => s.isEmpty
    case None           => true
    case _              => false
  }

  private def scalar(x: Any): String = x match {
    case t: SType   => tpe(t)
    case m: SMethod => s"${m.objType.typeName}.${m.name} (type ${m.objType.typeId}, method ${m.methodId})"
    case s: Seq[_] if s.nonEmpty && s.forall { case (_: Int, _: SType) => true; case _ => false } =>
      s.map { case (id, t: SType) => s"$id: ${tpe(t)}"; case o => String.valueOf(o) }.mkString("[", ", ", "]")
    case s: Seq[_] if s.forall(_.isInstanceOf[SType]) => s.map(t => tpe(t.asInstanceOf[SType])).mkString("[", ", ", "]")
    case m: scala.collection.Map[_, _] => m.map { case (k, v) => s"${scalar(k)} -> ${scalar(v)}" }.mkString("{", ", ", "}")
    case Some(y)    => scalar(y)
    case other      => cut(dataInner(other), 120)
  }

  /** `x` as lines: one node per line, children indented under it, each child labelled by its field name. */
  def lines(x: Any, indent: String = "", label: String = ""): Seq[String] = {
    val pre = indent + (if (label.nonEmpty) s"$label: " else "")
    x match {
      case c: Constant[_] => Seq(s"${pre}Constant ${data(c.value)} : ${tpe(c.tpe)}")
      case s: Seq[_] if holdsNodes(s) =>
        s"$pre[${s.length}]" +: s.zipWithIndex.flatMap { case (y, i) => lines(y, indent + "  ", i.toString) }
      case p: Product if isNode(p) =>
        val ns = paramNames(p)
        val fields = p.productIterator.toSeq.zipWithIndex.map { case (e, i) => (ns.lift(i).getOrElse(s"_${i + 1}"), e) }
        val (kids, scalars) = fields.partition { case (_, e) => isNode(e) || holdsNodes(e) }
        val head = pre + p.productPrefix + scalars.filterNot(f => isEmptyish(f._2)).map { case (n, e) => s" $n=${scalar(e)}" }.mkString
        head +: kids.flatMap { case (n, e) => lines(e, indent + "  ", n) }
      case other => Seq(pre + scalar(other))
    }
  }
}

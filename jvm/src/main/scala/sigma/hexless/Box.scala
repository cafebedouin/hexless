package sigma.hexless

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Paths}

import scala.collection.mutable.ArrayBuffer
import scala.util.Try

import org.ergoplatform.{ErgoBox, ErgoBoxCandidate}
import org.ergoplatform.ErgoBox.NonMandatoryRegisterId
import org.ergoplatform.validation.ValidationRules.CheckV6Type

import sigma.VersionContext
import sigma.ast.{ErgoTree, EvaluatedValue, SType}
import sigma.serialization.{ErgoTreeSerializer, SigmaSerializer}

/** `hexless box`: builds a box from flags or the reference's JSON, or reads a box's bytes field by field with byte
  * ranges, the way the reference's serializers read them (ErgoBoxCandidate.scala, ErgoBox.scala). */
object Box extends Main.Command {
  val usage: String =
    """usage: hexless box --value N --tree <hex | @file | -> [--height H] [--token <id>:<amount>]... [--r4 <hex>]... [--r9 <hex>]
      |                   [--tx-id <hex> [--index N]] [--id | --json] [--show]
      |       hexless box --from-json <file | -> [--id | --json] [--show]
      |       hexless box <hex | @file | -> [--json]
      |  Build: the box's standalone bytes, as the reference's serializer writes them (ErgoBoxCandidate.serializer, or
      |  ErgoBox.sigmaSerializer with --tx-id, which makes a full box: the transaction id and the output index follow).
      |    --value N      the value in nanoErgs (required)      --tree  the box's tree, hex (required)
      |    --height H     the creation height (default 0)       --token id:amount  a token (id: 32 bytes of hex); repeatable
      |    --r4..--r9     a register's value, as the reference's box parser reads one: a constant's hex (type, then
      |                   data) as `hexless value` prints it, or an expression such as a tuple; the
      |                   reference refuses a gap (R5 without R4), and an Option, Header or UnsignedBigInt (rule 1019)
      |    --tx-id, --index   the id of the transaction that made the box (32 bytes) and the output's index (default 0)
      |    --id           print the box id instead (a full box only)    --json  print the reference's JSON instead
      |    --from-json    build from the reference's JSON (the output of `hexless box <hex> --json`), a candidate or a box
      |    --show         after the first line, print what `hexless box <hex>` prints for the result
      |  Read: value, tree, creation height, tokens and registers (and the transaction id and index of a full box), each
      |  with its byte range [start,end); the form read is the one whose parse uses every byte, full box first.
      |  --json prints the reference's JSON instead. Everything runs under activated version 3, tree version 3.
      |  Errors go to stderr; exit 1 when the reference rejects the bytes or the box, 2 for a bad command line or bad JSON.""".stripMargin

  /** One reading of the bytes as one form. `stop` is where the reference stopped and why; `end` the position then. */
  final case class Walk(full: Boolean, els: Seq[Tx.El], stop: Option[(Int, String)], end: Int) { def ok: Boolean = stop.isEmpty }

  /** Why the reference stopped: truncation (Cli.ranOut) is said so, with the reference's own message after it. */
  private def stopText(t: Throwable, len: Int): String =
    if (Cli.ranOut(t, len)) s"the bytes end early: ${Cli.errText(t)}" else Cli.errText(t)

  /** Reads `bytes` as a candidate, or (`full`) as a full box, on one reader, recording each field with its range. */
  def walk(bytes: Array[Byte], full: Boolean): Walk = {
    val els = ArrayBuffer[Tx.El]()
    val r = SigmaSerializer.startReader(bytes)
    def el(s: Int, what: String, lines: Seq[String] = Nil): Unit = els += Tx.El(s, r.position, what, lines, Nil)
    val stop = Try {
      val previousLimit = r.positionLimit
      r.positionLimit = r.position + ErgoBox.MaxBoxSize
      var s = r.position
      val value = r.getULong()
      el(s, s"value $value")
      s = r.position
      ErgoTreeSerializer.DefaultSerializer.deserializeErgoTree(r, SigmaSerializer.MaxPropositionSize)
      el(s, s"tree ${Cli.hex(bytes.slice(s, r.position))}")
      s = r.position
      val height = r.getUIntExact
      el(s, s"creation height $height")
      s = r.position
      val nTokens = r.getUByte()
      el(s, s"tokens: $nTokens")
      for (i <- 0 until nTokens) {
        s = r.position
        val id = r.getBytes(ErgoBox.TokenId.size)
        val amount = r.getULong()
        el(s, s"token $i: ${Cli.hex(id)}, amount $amount")
      }
      s = r.position
      val nRegs = r.getUByte()
      el(s, s"registers: $nRegs")
      for (i <- 0 until nRegs) {
        s = r.position
        val reg = ErgoBox.nonMandatoryRegisters(i)
        val v = r.getValue().asInstanceOf[EvaluatedValue[SType]]
        CheckV6Type(v)
        el(s, s"R${reg.number}: ${Pretty.value(v)}")
      }
      r.positionLimit = previousLimit
      if (full) {
        s = r.position
        val txId = r.getBytes(org.ergoplatform.ErgoLikeTransaction.TransactionIdBytesSize)
        el(s, s"transaction id ${Cli.hex(txId)}")
        s = r.position
        val index = r.getUShort()
        el(s, s"output index $index")
      }
    }.failed.toOption.map(t => (r.position, stopText(t, bytes.length)))
    val left = bytes.length - r.position
    val stop2 = stop.orElse(if (left > 0) Some((r.position, s"$left byte(s) left after the ${if (full) "box" else "candidate"}")) else None)
    Walk(full, els.toList, stop2, r.position)
  }

  /** The reading to show: the form whose parse uses every byte (full box first); when neither does, the one that got
    * further (the full box on a tie), and the other one too. */
  def readings(bytes: Array[Byte]): (Walk, Option[Walk]) = {
    val f = walk(bytes, full = true)
    val c = walk(bytes, full = false)
    if (f.ok) (f, None)
    else if (c.ok) (c, None)
    else if (c.end > f.end) (c, Some(f))
    else (f, Some(c))
  }

  /** The fields of a standalone candidate or box, with byte ranges. The caller sets the version context (as `show` does). */
  def read(bytes: Array[Byte]): Seq[Tx.El] = readings(bytes)._1.els

  /** The box or candidate `bytes` is (the caller sets the version context), by the reference's own serializers: the full box first, then the candidate;
    * each must use every byte, else an error. */
  def parse(bytes: Array[Byte]): Either[ErgoBoxCandidate, ErgoBox] = {
    def whole[T](f: sigma.serialization.SigmaByteReader => T): Try[T] = Try {
      val r = SigmaSerializer.startReader(bytes)
      val x = f(r)
      if (r.position != bytes.length) throw new IllegalArgumentException(s"${bytes.length - r.position} byte(s) left over (the form ends at byte ${r.position} of ${bytes.length})")
      x
    }
    whole(ErgoBox.sigmaSerializer.parse(_)).map(b => Right(b): Either[ErgoBoxCandidate, ErgoBox]).orElse(
      whole(ErgoBoxCandidate.serializer.parse(_)).map(c => Left(c): Either[ErgoBoxCandidate, ErgoBox])
    ).recoverWith { case _ =>
      val f = whole(ErgoBox.sigmaSerializer.parse(_)).failed.get
      val c = whole(ErgoBoxCandidate.serializer.parse(_)).failed.get
      scala.util.Failure(new IllegalArgumentException(
        s"the bytes are neither a box nor a candidate: as a full box, ${Cli.errText(f)}; as a candidate, ${Cli.errText(c)}"))
    }.get
  }

  def toBytes(b: Either[ErgoBoxCandidate, ErgoBox]): Array[Byte] = b match {
    case Right(box) => ErgoBox.sigmaSerializer.toBytes(box)
    case Left(c)    => ErgoBoxCandidate.serializer.toBytes(c)
  }

  private def inContext[T](f: => T): T = VersionContext.withVersions(3.toByte, 3.toByte)(f)

  /** Prints the reading of `bytes` as `hexless box <hex>` does; true when the reference parses it. */
  def show(bytes: Array[Byte]): Boolean = inContext {
    val (w, other) = readings(bytes)
    println(s"${if (w.ok) (if (w.full) "box" else "candidate") else "unparsed box"} ${bytes.length} bytes, read under activated 3, tree 3; ranges are [start,end) byte offsets")
    w.els.foreach { e =>
      println(Cli.range(e.start, e.end) + e.what)
      e.lines.foreach(l => println(s"${Cli.pad13}  $l"))
    }
    if (w.ok) {
      println(s"the reference parses it as a ${if (w.full) "full box" else "candidate"}")
      parse(bytes) match {
        case Right(b) => println(s"box id: ${Cli.hex(b.id)}")
        case Left(_)  => ()
      }
    } else {
      (Seq(w) ++ other).foreach { x =>
        println(s"!! as a ${if (x.full) "full box" else "candidate"} the reference stopped at byte ${x.stop.get._1}: ${x.stop.get._2}")
      }
    }
    w.ok
  }

  private val registerFlags = (4 to 9).map(n => s"--r$n")

  private def longArg(a: Cli.Args, o: String): Option[Long] =
    a.str(o).map(v => Try(java.lang.Long.parseLong(v)).getOrElse(Cli.usage(s"$o takes a number, not '$v'")))

  /** Candidate or box for the build flags. Anything wrong with the flags themselves is a usage error. */
  private def fromFlags(a: Cli.Args): Either[ErgoBoxCandidate, ErgoBox] = {
    val value = longArg(a, "--value").getOrElse(Cli.usage("--value is required"))
    val treeArg = a.str("--tree").getOrElse(Cli.usage("--tree is required"))
    val treeBytes = Cli.readHex(treeArg, "the tree hex")
    val height = a.height()
    val tokens = a.strs("--token").map { t =>
      t.split(":", -1) match {
        case Array(id, amount) =>
          val idBytes = Cli.readHex(id, "the token id")
          if (idBytes.length != 32) Cli.usage(s"a token id is 32 bytes of hex, '$id' is ${idBytes.length}")
          (idBytes, Try(java.lang.Long.parseLong(amount)).getOrElse(Cli.usage(s"--token takes <id>:<amount>, '$amount' is not a number")))
        case _ => Cli.usage(s"--token takes <id>:<amount>, not '$t'")
      }
    }
    val regs: Map[NonMandatoryRegisterId, EvaluatedValue[_ <: SType]] = registerFlags.zipWithIndex.flatMap { case (flag, i) =>
      a.str(flag).map { h =>
        // the reference's box parser checks each register value with CheckV6Type (rule 1019), as `walk` does
        val c = try inContext { val k = Cli.readValue(h); CheckV6Type(k); k } catch {
          case t: Throwable if !t.isInstanceOf[VirtualMachineError] => Cli.usage(s"$flag: ${Cli.errText(t)}")
        }
        ErgoBox.nonMandatoryRegisters(i) -> (c: EvaluatedValue[_ <: SType])
      }
    }.toMap
    val txId = a.str("--tx-id").map { h =>
      val b = Cli.readHex(h, "the transaction id")
      if (b.length != 32) Cli.usage(s"a transaction id is 32 bytes of hex, '$h' is ${b.length}")
      b
    }
    if (txId.isEmpty && a.str("--index").isDefined) Cli.usage("--index needs --tx-id")
    val index = a.int("--index", 0)
    if (index < 0 || index > 65535) Cli.usage("--index is between 0 and 65535")
    val tree: ErgoTree = inContext {
      val r = SigmaSerializer.startReader(treeBytes)
      val t = ErgoTreeSerializer.DefaultSerializer.deserializeErgoTree(r, SigmaSerializer.MaxPropositionSize)
      if (r.position != treeBytes.length)
        throw new IllegalArgumentException(s"${treeBytes.length - r.position} byte(s) left after the tree (it ends at byte ${r.position} of ${treeBytes.length})")
      t
    }
    val c = Kit.candidate(value, tree, height, tokens, regs)
    txId match {
      case Some(id) => Right(Kit.box(c, id, index))
      case None     => Left(c)
    }
  }

  def run(args: Seq[String]): Int = {
    val a = new Cli.Args(args, Set("--value", "--tree", "--height", "--token", "--tx-id", "--index", "--from-json") ++ registerFlags)
    a.unknownFlags(Set("--id", "--json", "--show"))
    val buildOpts = Seq("--value", "--tree", "--height", "--token", "--tx-id", "--index") ++ registerFlags
    val building = buildOpts.exists(o => a.str(o).isDefined) || a.str("--from-json").isDefined
    if (a.positionals.size > 1) Cli.usage("one box hex expected")
    if (building && a.positionals.nonEmpty) Cli.usage("a box hex to read and the flags that build one cannot be given together")
    if (!building && a.positionals.isEmpty) Cli.usage("a box hex to read, or --value and --tree to build one")
    if (a.str("--from-json").isDefined && buildOpts.exists(o => a.str(o).isDefined)) Cli.usage("--from-json builds the whole box; it takes no other build flags")
    if (a.flag("--id") && a.flag("--json")) Cli.usage("--id and --json cannot be given together")
    if (!building && (a.flag("--id") || a.flag("--show"))) Cli.usage("--id and --show belong to building a box")
    try {
      if (building) build(a) else readMode(a)
    } catch {
      case t: Cli.UsageError => throw t
      case t: Json.BadJson => Cli.usage(t.getMessage)
      case t: Throwable if !t.isInstanceOf[VirtualMachineError] => Console.err.println(s"hexless box: ${Cli.errText(t)}"); 1
    }
  }

  private def build(a: Cli.Args): Int = {
    val which: Either[ErgoBoxCandidate, ErgoBox] = a.str("--from-json") match {
      case Some(src) =>
        val text = try { if (src == "-") Cli.readStdin() else new String(Files.readAllBytes(Paths.get(src)), StandardCharsets.UTF_8) } catch {
          case _: java.io.IOException => Cli.usage(s"cannot read the JSON file $src")
        }
        inContext(Json.parseBox(text))
      case None => fromFlags(a)
    }
    if (a.flag("--id") && which.isLeft) Cli.usage("--id needs a full box: give --tx-id (and --index)")
    val bytes = inContext(toBytes(which))
    // the id and the JSON are computed from the bytes (each register is written again), so under the same versions
    println(inContext(
      if (a.flag("--id")) Cli.hex(which.right.get.id)
      else if (a.flag("--json")) which.fold(Json.candidate, Json.box)
      else Cli.hex(bytes)))
    if (a.flag("--show")) { if (show(bytes)) 0 else 1 } else 0
  }

  private def readMode(a: Cli.Args): Int = {
    val bytes = Cli.readHex(a.positionals.head, "the box hex")
    if (a.flag("--json")) {
      println(inContext(parse(bytes).fold(Json.candidate, Json.box)))
      0
    } else if (show(bytes)) 0 else 1
  }
}

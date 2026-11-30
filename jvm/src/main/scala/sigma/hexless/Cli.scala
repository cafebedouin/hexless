package sigma.hexless

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Paths}

import scorex.util.encode.Base16

import sigma.ast.{Constant, DeserializationSigmaBuilder, EvaluatedValue, SType}
import sigma.serialization.{ConstantSerializer, SigmaSerializer}

/** What every command shares: reading hex arguments, options, error text, ranges, byte diffs. */
object Cli {
  final class UsageError(msg: String) extends Exception(msg)
  def usage(msg: String): Nothing = throw new UsageError(msg)

  def causes(t: Throwable): List[String] =
    Iterator.iterate(t)(_.getCause).takeWhile(_ != null).map(c => s"${c.getClass.getName}: ${c.getMessage}").toList

  def unwrap(t: Throwable): Throwable = t match {
    case e: java.lang.reflect.InvocationTargetException if e.getCause != null => unwrap(e.getCause)
    case e: ExceptionInInitializerError if e.getCause != null => unwrap(e.getCause)
    case e => e
  }

  /** An exception and its causes on one line. */
  def errText(t: Throwable): String = causes(unwrap(t)).mkString(" <- ")

  /** A compiler error as the user needs it: the reference's message, line and caret, without the environment map it appends. */
  def compilerText(t: Throwable): String = {
    val m = Option(unwrap(t).getMessage).getOrElse(unwrap(t).getClass.getName)
    m.replaceAll("(?s) in env Map\\(.*$", "").trim
  }

  def hex(b: Array[Byte]): String = Base16.encode(b)

  // The reader this thread has already drained. Console.in is per thread and per Console.withIn, so a new command
  // line run under its own reader (the golden suite) starts clean, and nothing has to be reset.
  private val drained = new ThreadLocal[java.io.Reader]

  /** All of stdin as text (Console.in, so tests can swap it). A reader is drained once: a second `-` on the same
    * command line would get the empty string and be taken as empty input, so it is a usage error. */
  def readStdin(): String = {
    if (drained.get eq Console.in) usage("stdin (-) is read more than once; it can be read once")
    drained.set(Console.in)
    val sb = new StringBuilder
    val buf = new Array[Char](8192)
    var n = Console.in.read(buf)
    while (n >= 0) { sb.appendAll(buf, 0, n); n = Console.in.read(buf) }
    sb.toString
  }

  /** The text of an argument: itself, a `@file`'s contents, or all of stdin for `-`. */
  def readText(arg: String): String =
    if (arg == "-") readStdin()
    else if (arg.startsWith("@")) {
      try new String(Files.readAllBytes(Paths.get(arg.drop(1))), StandardCharsets.UTF_8)
      catch { case _: java.io.IOException => usage(s"cannot read the file ${arg.drop(1)}") }
    } else arg

  /** Bytes from a hex argument, `@file` holding hex, or `-` (stdin). Whitespace, upper case and a leading 0x are accepted. */
  def readHex(arg: String, what: String = "hex"): Array[Byte] = {
    if (arg == null || arg.isEmpty) usage(s"missing $what")
    val raw = readText(arg)
    val h0 = raw.replaceAll("\\s", "").toLowerCase
    val h = if (h0.startsWith("0x")) h0.drop(2) else h0
    if (!h.matches("([0-9a-f]{2})*")) usage(s"$what is not an even-length hex string")
    Base16.decode(h).get
  }

  /** True when the reference stopped because the bytes ran out: a buffer underflow, or the reader's own
    * "Not enough bytes in the buffer" requirement, anywhere in the cause chain. Any other exception (an index
    * past a table, a bad opcode) is the reference's own verdict and is not truncation. */
  def bytesRanOut(t: Throwable): Boolean = Iterator.iterate(t)(_.getCause).takeWhile(_ != null).exists {
    case _: java.nio.BufferUnderflowException => true
    case c => Option(c.getMessage).exists(_.contains("Not enough bytes in the buffer"))
  }

  private val pastEnd = """Index (\d+) out of bounds for length (\d+)""".r

  /** True when the reference stopped because the bytes ran out: `bytesRanOut`, or an ArrayIndexOutOfBoundsException that
    * is a read past the end of the `len` input bytes themselves (the message's index is at least `len` and the array's
    * length is `len`). An index past some other table is the reference's own verdict, not truncation. */
  def ranOut(t: Throwable, len: Int): Boolean = bytesRanOut(t) || Iterator.iterate(t)(_.getCause).takeWhile(_ != null).exists {
    case e: ArrayIndexOutOfBoundsException => Option(e.getMessage).exists {
      case pastEnd(i, n) => n.toInt == len && i.toInt >= len
      case _ => false
    }
    case _ => false
  }

  private val constantSerializer = ConstantSerializer(DeserializationSigmaBuilder)

  /** A constant from its hex (type, then data), read with the reference's ConstantSerializer; bytes after it are an error. */
  def readConstant(hexArg: String): Constant[SType] = {
    val bytes = readHex(hexArg, "the constant hex")
    val r = SigmaSerializer.startReader(bytes)
    val c = try constantSerializer.deserialize(r) catch {
      case t: Throwable if bytesRanOut(t) =>
        throw new IllegalArgumentException(s"the constant is truncated: the bytes end early, reading stopped at byte ${r.position} of ${bytes.length}: ${errText(t)}")
    }
    val left = bytes.length - r.position
    if (left != 0) throw new IllegalArgumentException(s"$left byte(s) left after the value (it ends at byte ${r.position} of ${bytes.length})")
    c
  }

  /** A register or extension value from its hex, read as the reference's box and context-extension parsers read one
    * (`getValue`): a constant, or another node the reference's parsers accept there, such as a tuple; bytes after it
    * are an error. */
  def readValue(hexArg: String): EvaluatedValue[SType] = {
    val bytes = readHex(hexArg, "the value hex")
    val r = SigmaSerializer.startReader(bytes)
    val v = try r.getValue().asInstanceOf[EvaluatedValue[SType]] catch {
      case t: Throwable if ranOut(t, bytes.length) =>
        throw new IllegalArgumentException(s"the value is truncated: the bytes end early, reading stopped at byte ${r.position} of ${bytes.length}: ${errText(t)}")
      case _: ClassCastException =>
        throw new IllegalArgumentException("an expression that is not a value; the reference's parsers refuse it in a register or extension")
    }
    val left = bytes.length - r.position
    if (left != 0) throw new IllegalArgumentException(s"$left byte(s) left after the value (it ends at byte ${r.position} of ${bytes.length})")
    v
  }

  def range(s: Int, e: Int, pad: Int = 13): String = s"[$s,$e)".padTo(pad, ' ')
  val pad13: String = " " * 13

  /** A tree header byte, spelled out. */
  def headerStr(h: Int): String = {
    val b = h & 0xff
    val bits = Seq(s"version ${b & 0x07}", if ((b & 0x08) != 0) "size bit set" else "no size bit",
      if ((b & 0x10) != 0) "constant segregation" else "no constant segregation") ++
      (if ((b & 0xe0) != 0) Seq(f"other bits set: 0x${b & 0xe0}%02x (bits 5 and 6 reserved, bit 7 = more header bytes)") else Nil)
    f"header 0x$b%02x: ${bits.mkString(", ")}"
  }

  /** Where two byte strings first differ (-1 when equal), with lines showing a little context. */
  def diff(a: Array[Byte], b: Array[Byte]): (Int, Seq[String]) = {
    val n = math.min(a.length, b.length)
    var at = 0
    while (at < n && a(at) == b(at)) at += 1
    if (at == n && a.length == b.length) return (-1, Seq(s"identical, ${a.length} bytes"))
    val lo = math.max(0, at - 8)
    def ctx(x: Array[Byte]): String = {
      val before = hex(x.slice(lo, at))
      val here = if (at < x.length) hex(x.slice(at, math.min(x.length, at + 12))) else "(ends here)"
      s"${if (lo > 0) "…" else ""}$before|$here${if (at + 12 < x.length) "…" else ""}"
    }
    val differing = (at until n).count(i => a(i) != b(i))
    (at, Seq(
      s"first difference at byte $at (lengths ${a.length} and ${b.length}; $differing of the ${n - at} overlapping bytes from there differ)",
      s"  a: ${ctx(a)}",
      s"  b: ${ctx(b)}",
      s"  ('|' marks byte $at; the context starts at byte $lo)"))
  }

  /** Command-line options: `--name value` for the names in `valued`, bare `--flag`s, and positionals. */
  final class Args(args: Seq[String], valued: Set[String]) {
    private val opts = scala.collection.mutable.Map[String, String]()
    private val all = scala.collection.mutable.Map[String, Vector[String]]().withDefaultValue(Vector.empty)
    private val flags = scala.collection.mutable.Set[String]()
    private val pos = scala.collection.mutable.Buffer[String]()
    private var i = 0
    while (i < args.length) {
      val a = args(i)
      if (valued.contains(a)) {
        if (i + 1 >= args.length) usage(s"$a needs a value")
        opts(a) = args(i + 1); all(a) = all(a) :+ args(i + 1); i += 1
      } else if (a.startsWith("--") || a == "-h") flags += a
      else pos += a
      i += 1
    }
    def flag(f: String): Boolean = flags.contains(f)
    def help: Boolean = flags.contains("-h") || flags.contains("--help")
    /** Every value given for a repeatable option, in order. */
    def strs(o: String): Seq[String] = all(o)
    def str(o: String): Option[String] = opts.get(o)
    def int(o: String, dflt: Int): Int = opts.get(o).map(v => scala.util.Try(v.toInt).getOrElse(usage(s"$o takes a number"))).getOrElse(dflt)
    /** A number that must lie in lo..hi: outside it is a usage error, never a value that wraps through `.toByte`. */
    def ranged(o: String, dflt: Int, lo: Int, hi: Int): Int = {
      val v = int(o, dflt)
      if (v < lo || v > hi) usage(s"$o takes a number $lo..$hi, not ${opts.getOrElse(o, v.toString)}")
      v
    }
    /** The activated script version: a non-negative byte. */
    def activated(dflt: Int = 3): Int = ranged("--activated", dflt, 0, 127)
    /** An ErgoTree version (`--tree`, or `--version` for `compile`): the header keeps three bits for it. */
    def treeVersion(o: String = "--tree", dflt: Int = 3): Int = ranged(o, dflt, 0, 7)
    /** A block height: not negative. */
    def height(dflt: Int = 0): Int = ranged("--height", dflt, 0, Int.MaxValue)
    def positionals: Seq[String] = pos.toList
    def unknownFlags(known: Set[String]): Unit = (flags -- known - "-h" - "--help").headOption.foreach(f => usage(s"unknown option $f"))
  }
}

package sigma.hexless

import java.security.MessageDigest

import scala.util.Try

import scorex.crypto.hash.Blake2b256

import sigma.VersionContext
import sigma.ast.{DeserializationSigmaBuilder, SType}
import sigma.serialization.{ConstantSerializer, ErgoTreeSerializer, SigmaByteReader, SigmaSerializer, TypeSerializer}

/** `hexless bytes`: one field at a time, with the reference's own reader and writer (SigmaByteReader/Writer). */
object Bytes extends Main.Command {
  val usage: String =
    """usage (hex may be @file; offsets are 0-based byte offsets; ranges are [start,end)):
      |  hexless bytes len <hex>                     the length in bytes
      |  hexless bytes slice <hex> <start> [<end>]   the bytes [start,end) as hex
      |  hexless bytes vlq <hex> [--at N]            one unsigned VLQ number (getULong) at offset N
      |  hexless bytes zz <hex> [--at N]             one signed ZigZag VLQ number (getLong) at offset N
      |  hexless bytes enc <number> [--zz]           a number as VLQ (ZigZag VLQ with --zz)
      |  hexless bytes hash <hex>                    blake2b256 and sha256 (a box id is the blake2b256 of the box)
      |  hexless bytes diff <hex-a> <hex-b> [--tx] [--activated N --tree N]
      |      where two byte strings first differ; --tx also names the element of transaction a holding that byte
      |  hexless bytes walk <hex> [--at N] [--activated N --tree N] <field>...
      |      read fields in order and print each with its range; fields:
      |      u8 | bool | vlq | zz | uint | ushort | bytes:<n> | tree | stype | const | value | rest
      |      (const: a constant, type then data, as a register or extension value is written;
      |       value: what getValue reads, a constant or an expression)""".stripMargin

  private val r13 = (s: Int, e: Int) => Cli.range(s, e, 11)

  private def readerAt(b: Array[Byte], at: Int): SigmaByteReader = {
    if (at < 0 || at > b.length) Cli.usage(s"offset $at is outside the ${b.length} bytes")
    val r = SigmaSerializer.startReader(b)
    r.position = at
    r
  }
  private def canonical(v: Long, signed: Boolean): String = {
    val w = SigmaSerializer.startWriter()
    if (signed) w.putLong(v) else w.putULong(v)
    Cli.hex(w.toBytes)
  }

  def run(args: Seq[String]): Int = {
    val a = new Cli.Args(args, Set("--at", "--activated", "--tree"))
    val pos = a.positionals
    val at = a.int("--at", 0)
    // arguments past the ones a subcommand reads are a usage error, as in box, address, compile and value (walk takes any number of fields)
    val most = Map("len" -> (1, "one hex"), "vlq" -> (1, "one hex"), "zz" -> (1, "one hex"), "hash" -> (1, "one hex"),
      "enc" -> (1, "one number"), "slice" -> (3, "a hex, a start and an optional end"), "diff" -> (2, "two hex strings"))
    for (c <- pos.headOption; (n, what) <- most.get(c) if pos.size - 1 > n) Cli.usage(s"$c takes $what")
    pos.headOption.getOrElse(Cli.usage("missing command")) match {
      case "len" =>
        a.unknownFlags(Set.empty)
        println(Cli.readHex(pos.lift(1).orNull).length); 0

      case "slice" =>
        a.unknownFlags(Set.empty)
        val b = Cli.readHex(pos.lift(1).orNull)
        def offset(i: Int, what: String, dflt: Int): Int =
          pos.lift(i).map(v => Try(v.toInt).getOrElse(Cli.usage(s"$what takes a byte offset, not '$v'"))).getOrElse(dflt)
        val s = offset(2, "slice <start>", 0)
        val e = offset(3, "slice <end>", b.length)
        if (!(s >= 0 && e <= b.length && s <= e)) Cli.usage(s"range [$s,$e) is outside the ${b.length} bytes")
        println(r13(s, e) + s"${e - s} bytes: ${Cli.hex(b.slice(s, e))}"); 0

      case cmd @ ("vlq" | "zz") =>
        a.unknownFlags(Set.empty)
        val b = Cli.readHex(pos.lift(1).orNull)
        val r = readerAt(b, at)
        val signed = cmd == "zz"
        Try(if (signed) r.getLong() else r.getULong()).fold(
          t => { println(s"stopped at byte ${r.position}: ${Cli.errText(t)}"); 1 },
          v => {
            val enc = Cli.hex(b.slice(at, r.position))
            val shown = if (signed) v.toString else java.lang.Long.toUnsignedString(v)
            val fits =
              if (signed) { if (v >= Int.MinValue && v <= Int.MaxValue) "fits an Int (getInt)" else "needs a Long (getLong)" }
              else if (java.lang.Long.compareUnsigned(v, 0xFFFFL) <= 0) "fits getUShort, getUInt and getULong"
              else if (java.lang.Long.compareUnsigned(v, 0xFFFFFFFFL) <= 0) "fits getUInt and getULong, not getUShort"
              else "needs getULong"
            println(r13(at, r.position) + s"${if (signed) "ZigZag VLQ" else "VLQ"} = $shown (${r.position - at} byte(s): $enc; $fits)")
            val canon = canonical(v, signed)
            if (canon != enc) println(" " * 11 + s"over-long encoding: the canonical one is $canon")
            println(" " * 11 + s"the next field starts at ${r.position}")
            0
          })

      case "enc" =>
        a.unknownFlags(Set("--zz"))
        val zz = a.flag("--zz")
        val n = pos.lift(1).getOrElse(Cli.usage("enc needs a number"))
        val v = Try(if (zz) n.toLong else java.lang.Long.parseUnsignedLong(n)).getOrElse(
          Cli.usage(if (!zz && n.startsWith("-")) "a negative number needs --zz" else s"$n is not a 64-bit number"))
        val h = canonical(v, zz)
        println(s"$n as ${if (zz) "ZigZag VLQ" else "VLQ"}: $h (${h.length / 2} byte(s))"); 0

      case "hash" =>
        a.unknownFlags(Set.empty)
        val b = Cli.readHex(pos.lift(1).orNull)
        println(s"blake2b256: ${Cli.hex(Blake2b256(b))}")
        println(s"sha256:     ${Cli.hex(MessageDigest.getInstance("SHA-256").digest(b))}")
        println(s"(of ${b.length} bytes)"); 0

      case "diff" =>
        a.unknownFlags(Set("--tx"))
        val x = Cli.readHex(pos.lift(1).orNull, "hex a")
        val y = Cli.readHex(pos.lift(2).orNull, "hex b")
        val (where, lines) = Cli.diff(x, y)
        lines.foreach(println)
        if (where >= 0 && a.flag("--tx")) {
          Tx.inContext(a.activated(), a.treeVersion(), none = false) {
            val w = Tx.walk(x)
            println(s"in transaction a, as the reference reads it: ${Tx.locate(w, where)}")
            w.stop.foreach { case (p, err) => println(s"(the reference stops reading a at byte $p: $err)") }
          }
        }
        if (where < 0) 0 else 1

      case "walk" =>
        a.unknownFlags(Set.empty)
        val b = Cli.readHex(pos.lift(1).orNull)
        val fields = pos.drop(2)
        if (fields.isEmpty) Cli.usage("walk needs at least one field")
        val r = readerAt(b, at)
        val cs = ConstantSerializer(DeserializationSigmaBuilder)
        VersionContext.withVersions(a.activated().toByte, a.treeVersion().toByte) {
          val failed = fields.exists { f =>
            val s = r.position
            Try[String] {
              f match {
                case "u8"     => s"u8 = ${r.getUByte()}"
                case "bool"   => s"bool byte = ${r.getUByte()}"
                case "vlq"    => s"VLQ = ${java.lang.Long.toUnsignedString(r.getULong())}"
                case "zz"     => s"ZigZag VLQ = ${r.getLong()}"
                case "uint"   => s"VLQ (getUInt) = ${r.getUInt()}"
                case "ushort" => s"VLQ (getUShort) = ${r.getUShort()}"
                case b0 if b0.startsWith("bytes:") =>
                  val n = Try(b0.drop(6).toInt).getOrElse(Cli.usage(s"bad field $b0"))
                  r.getBytes(n); s"$n bytes"
                case "tree" =>
                  val t = ErgoTreeSerializer.DefaultSerializer.deserializeErgoTree(r, SigmaSerializer.MaxPropositionSize, false)
                  s"ErgoTree (${Cli.headerStr(t.header)})"
                case "stype" => s"type ${Pretty.tpe(TypeSerializer.deserialize(r))}"
                case "const" =>
                  val c = cs.deserialize(r)
                  s"constant ${Pretty.data(c.value)} : ${Pretty.tpe(c.tpe)}"
                case "value" =>
                  val v = r.getValue()
                  s"value ${Pretty.value(v.asInstanceOf[sigma.ast.Value[SType]])}"
                case "rest" => r.getBytes(b.length - r.position); "the rest"
                case other  => Cli.usage(s"unknown field $other")
              }
            }.fold(
              t => {
                if (t.isInstanceOf[Cli.UsageError]) throw t
                println(r13(s, r.position) + f"$f%-9s stopped at byte ${r.position}: ${Cli.errText(t)}"); true
              },
              what => { println(r13(s, r.position) + f"$f%-9s $what: ${Cli.hex(b.slice(s, r.position))}"); false })
          }
          if (!failed && r.position < b.length) println(" " * 11 + s"${b.length - r.position} byte(s) left from ${r.position}")
          if (failed) 1 else 0
        }

      case other => Cli.usage(s"unknown command $other")
    }
  }
}

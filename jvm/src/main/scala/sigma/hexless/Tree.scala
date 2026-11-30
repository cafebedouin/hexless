package sigma.hexless

import scala.util.Try

import sigma.VersionContext
import sigma.ast.{Constant, DeserializationSigmaBuilder, ErgoTree, SType}
import sigma.serialization.{ConstantSerializer, ErgoTreeSerializer, SigmaSerializer}

/** `hexless tree`: an ErgoTree's bytes spelled out. The header, size and constants are walked with the same reads
  * the reference's deserializeErgoTree makes (ErgoTreeSerializer.scala), for their byte ranges; the root and the
  * verdicts come from deserializeErgoTree itself. */
object Tree extends Main.Command {
  val usage: String =
    """usage: hexless tree <hex | @file> [--activated N]
      |  The header flags, the size, each segregated constant with its range, type and value, and the root as
      |  an indented tree; then the reference's verdict twice: lenient (no root-type check) and as a box's
      |  tree (the root must be a SigmaProp, rule 1001). --activated: the activated script version the tree
      |  is read under (default 3).""".stripMargin

  private val constantSerializer = ConstantSerializer(DeserializationSigmaBuilder)

  def run(args: Seq[String]): Int = {
    val a = new Cli.Args(args, Set("--activated"))
    a.unknownFlags(Set.empty)
    if (a.positionals.size > 1) Cli.usage("one tree hex expected")
    val bytes = Cli.readHex(a.positionals.headOption.orNull, "the tree hex")
    val act = a.activated()
    println(s"tree ${bytes.length} bytes, read under activated version $act; ranges are [start,end) byte offsets")
    if (bytes.isEmpty) { println("no bytes"); return 1 }

    // The envelope, for the ranges: header, size, constants (as deserializeHeaderAndSize and deserializeConstants).
    val h = bytes(0) & 0xff
    val version = h & 0x07
    var rootAt = -1
    VersionContext.withVersions(act.toByte, act.toByte) {
      val r = SigmaSerializer.startReader(bytes)
      Try {
        r.getByte()
        println(Cli.range(0, 1) + Cli.headerStr(h))
        if ((h & 0x08) != 0) {
          val s = r.position
          val size = r.getUInt().toInt
          val end = r.position + size
          println(Cli.range(s, r.position) + s"size $size: the constants and the root take bytes [${r.position},$end)" +
            (if (end != bytes.length) s" (the bytes end at ${bytes.length})" else ""))
        }
        VersionContext.withVersions(act.toByte, version.toByte) {
          if ((h & 0x10) != 0) {
            val s = r.position
            val n = r.getUInt().toInt
            println(Cli.range(s, r.position) + s"constants: $n")
            for (i <- 0 until n) {
              val cs = r.position
              val c = constantSerializer.deserialize(r)
              println(Cli.range(cs, r.position) + s"constant $i: ${Pretty.data(c.value)} : ${Pretty.tpe(c.tpe)}")
            }
          }
        }
        rootAt = r.position
      }.failed.foreach(t => println(s"!! the envelope stops at byte ${r.position}: ${Cli.errText(t)}"))
    }

    // The root and the verdicts: deserializeErgoTree, lenient then as a box's tree.
    var status = 0
    for (checkType <- Seq(false, true)) {
      val label = if (checkType) "as a box's tree (the root must be a SigmaProp)" else "lenient (no root-type check)"
      VersionContext.withVersions(act.toByte, act.toByte) {
        Try(ErgoTreeSerializer.DefaultSerializer.deserializeErgoTree(SigmaSerializer.startReader(bytes), SigmaSerializer.MaxPropositionSize, checkType)) match {
          case scala.util.Failure(t) =>
            println(s"$label: rejected, ${Cli.errText(t)}"); status = 1
          case scala.util.Success(t: ErgoTree) =>
            t.root match {
              case Left(u) =>
                println(s"$label: kept unparsed (size bit set, so the bytes are kept as they are): ${Cli.errText(u.error)}"); status = 1
              case Right(prop) =>
                // Upcast first: the root is typed SigmaProp whatever it is, and reading .tpe through that type
                // casts (a ClassCastException for a lenient tree whose root is not a SigmaProp).
                val root = prop.asInstanceOf[sigma.ast.Value[SType]]
                if (!checkType) {
                  println(Cli.range(if (rootAt < 0) 0 else rootAt, bytes.length) + "root:")
                  Pretty.lines(root, Cli.pad13 + "  ").foreach(println)
                }
                val consumed = t.bytes.length
                println(s"$label: parsed, root type ${Pretty.tpe(root.tpe)}" +
                  (if (consumed != bytes.length) s"; the tree ends at byte $consumed, ${bytes.length - consumed} byte(s) after it" else ""))
            }
        }
      }
    }
    status
  }
}

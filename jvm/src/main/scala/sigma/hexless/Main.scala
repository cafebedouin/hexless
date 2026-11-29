package sigma.hexless

/** The JVM entry point behind bin/hexless: one command per run. */
object Main {
  trait Command {
    def usage: String
    /** Runs the command; the result is the exit code. Throw Cli.UsageError for a bad command line. */
    def run(args: Seq[String]): Int
  }

  private val commands: Map[String, Command] = Map(
    "tx" -> Tx, "tree" -> Tree, "bytes" -> Bytes, "eval" -> Eval, "value" -> ValueCmd, "address" -> Address, "compile" -> Compile, "box" -> Box, "map" -> MapCmd)

  val Usage: String =
    """usage: hexless <command> [args]   (each command prints its own usage with -h)
      |  tx      a transaction's bytes, element by element, as the reference reads them
      |  tree    an ErgoTree's bytes spelled out, and the reference's verdict on them
      |  bytes   one field at a time: len, slice, vlq, zz, enc, hash, diff, walk
      |  eval    an ErgoTree evaluated in a SELF-only context, or an input in its transaction's: value and cost
      |  value   an ErgoScript expression to a constant's hex, and back (-d)
      |  address an Ergo address to its ErgoTree and back
      |  compile ErgoScript to a tree's hex or its address
      |  box     build a box from flags or JSON, or read a box's bytes with byte ranges
      |  map     which reference methods share one reader, from its bytecode""".stripMargin

  /** Runs one command line; prints, never exits. The result is the exit code. */
  def run(args: Seq[String]): Int = {
    val status = args.headOption.flatMap(commands.get) match {
      case None =>
        if (args.headOption.exists(a => a == "-h" || a == "--help")) { println(Usage); 0 }
        else { System.err.println(args.headOption.fold("")(c => s"hexless: unknown command $c\n") + Usage); 2 }
      case Some(cmd) =>
        try {
          if (args.tail.exists(a => a == "-h" || a == "--help")) { println(cmd.usage); 0 } else cmd.run(args.tail)
        } catch {
          case e: Cli.UsageError =>
            System.err.println(s"hexless ${args.head}: ${e.getMessage}\n${cmd.usage}")
            2
        }
    }
    System.out.flush()
    status
  }

  def main(args: Array[String]): Unit = sys.exit(run(args.toSeq))
}

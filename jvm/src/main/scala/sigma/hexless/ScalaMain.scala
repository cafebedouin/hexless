package sigma.hexless

/** The JVM-only entry point behind bin/hexless-scala. It is the one place that reaches Build (and with it the Scala
  * ToolBox, which a native image cannot run); nothing reachable from Main refers to it. */
object ScalaMain {
  /** Runs one command line; prints, never exits. The result is the exit code. */
  def run(args: Seq[String]): Int = {
    val status =
      if (args.exists(a => a == "-h" || a == "--help")) { println(Build.usage); 0 }
      else
        try Build.run(args)
        catch {
          case e: Cli.UsageError =>
            Console.err.println(s"hexless-scala: ${e.getMessage}\n${Build.usage}")
            2
        }
    System.out.flush()
    status
  }

  def main(args: Array[String]): Unit = sys.exit(run(args.toSeq))
}

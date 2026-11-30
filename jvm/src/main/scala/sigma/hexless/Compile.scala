package sigma.hexless

import sigma.VersionContext

/** `hexless compile`: ErgoScript to an ErgoTree's hex (or its address) with the reference's own compiler. */
object Compile extends Main.Command {
  val usage: String =
    """usage: hexless compile <script | @file | -> [--version N] [--segregate] [--env name=<hex>]... [--address] [--testnet] [--show]
      |  Compiles ErgoScript (type SigmaProp) with the reference's compiler and prints the tree's hex.
      |  --version N     the tree's script version (default 3)
      |  --segregate     move the constants into the constants table (constant segregation)
      |  --env name=hex  binds `name` in the script to the constant whose hex (type, then data) is given, as
      |                  `hexless value` prints it; repeatable. The compiler takes the constant itself.
      |  --address       print the tree's address instead of its hex (--testnet: the testnet one, default mainnet)
      |  --show          after the first line, print what `hexless tree` prints for it
      |  The script comes from the argument, from `@file`, or from stdin for `-`.
      |  Errors go to stderr; exit 1 when the compiler rejects the script, 2 for a bad command line.""".stripMargin

  private def scriptText(arg: String): String = Cli.readText(arg)

  def run(args: Seq[String]): Int = {
    val a = new Cli.Args(args, Set("--version", "--env"))
    a.unknownFlags(Set("--segregate", "--address", "--testnet", "--show"))
    if (a.positionals.size != 1) Cli.usage("one script expected")
    val version = a.treeVersion("--version")
    val env: Map[String, Any] = a.strs("--env").map { kv =>
      kv.indexOf('=') match {
        case i if i > 0 =>
          // read under the versions the script is compiled under (Kit.compile): the tree version decides whether
          // an Option or an UnsignedBigInt constant can be read
          val c = try VersionContext.withVersions(VersionContext.current.activatedVersion, version.toByte) {
            Cli.readConstant(kv.drop(i + 1))
          } catch {
            case t: Cli.UsageError => Cli.usage(s"--env ${kv.take(i)}: ${t.getMessage}")
            case t: Throwable if !t.isInstanceOf[VirtualMachineError] => Cli.usage(s"--env ${kv.take(i)}: ${Cli.errText(t)}")
          }
          kv.take(i) -> (c: Any)
        case _ => Cli.usage(s"--env takes name=<constant hex>, not '$kv'")
      }
    }.toMap
    val script = try scriptText(a.positionals.head) catch {
      case _: java.io.IOException => Cli.usage(s"cannot read the script file ${a.positionals.head.drop(1)}")
    }
    if (script.trim.isEmpty) Cli.usage("missing the script")
    try {
      val tree = Kit.compile(script, version, a.flag("--segregate"), env)
      val h = Cli.hex(tree.bytes)
      println(if (a.flag("--address")) Address.encode(tree, a.flag("--testnet")) else h)
      if (a.flag("--show")) Tree.run(Seq(h)) else 0
    } catch {
      case t: Cli.UsageError => throw t
      case t: Throwable if !t.isInstanceOf[VirtualMachineError] => Console.err.println(s"hexless compile: ${Cli.compilerText(t)}"); 1
    }
  }
}

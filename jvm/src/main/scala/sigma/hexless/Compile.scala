package sigma.hexless

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Paths}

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
      |  --show          after the hex, print what `hexless tree` prints for it
      |  The script comes from the argument, from `@file`, or from stdin for `-`.
      |  Errors go to stderr; exit 1 when the compiler rejects the script, 2 for a bad command line.""".stripMargin

  private def scriptText(arg: String): String =
    if (arg == "-") Cli.readStdin()
    else if (arg.startsWith("@")) new String(Files.readAllBytes(Paths.get(arg.drop(1))), StandardCharsets.UTF_8)
    else arg

  def run(args: Seq[String]): Int = {
    val a = new Cli.Args(args, Set("--version", "--env"))
    a.unknownFlags(Set("--segregate", "--address", "--testnet", "--show"))
    if (a.positionals.size != 1) Cli.usage("one script expected")
    if (a.flag("--address") && a.flag("--show")) Cli.usage("--address and --show exclude each other")
    val version = a.int("--version", 3)
    val env: Map[String, Any] = a.strs("--env").map { kv =>
      kv.indexOf('=') match {
        case i if i > 0 => kv.take(i) -> (Cli.readConstant(kv.drop(i + 1)): Any)
        case _ => Cli.usage(s"--env takes name=<constant hex>, not '$kv'")
      }
    }.toMap
    val script = try scriptText(a.positionals.head) catch {
      case _: java.io.IOException => Cli.usage(s"cannot read the script file ${a.positionals.head.drop(1)}")
    }
    if (script.trim.isEmpty) Cli.usage("missing the script")
    try {
      val tree = Kit.compile(script, version, a.flag("--segregate"), env)
      if (a.flag("--address")) { println(Address.encode(tree, a.flag("--testnet"))); 0 }
      else {
        val h = Cli.hex(tree.bytes)
        println(h)
        if (a.flag("--show")) Tree.run(Seq(h)) else 0
      }
    } catch {
      case t: Cli.UsageError => throw t
      case t: Throwable if !t.isInstanceOf[VirtualMachineError] => Console.err.println(s"hexless compile: ${Cli.compilerText(t)}"); 1
    }
  }
}

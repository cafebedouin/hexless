package sigma.hexless

import scala.util.Try

import sigma.VersionContext
import sigma.ast.{ErgoTree, EvaluatedValue, SType, Value}
import sigma.serialization.{ErgoTreeSerializer, SigmaSerializer}
import org.ergoplatform.ErgoLikeContext
import sigmastate.interpreter.CErgoTreeEvaluator
import sigmastate.interpreter.CErgoTreeEvaluator.DefaultEvalSettings

/** `hexless eval`: an ErgoTree's expression evaluated by the reference's CErgoTreeEvaluator. */
object Eval extends Main.Command {
  val usage: String =
    """usage: hexless eval <tree hex | @file> [--var N=<hex>]... [--reg R<n>=<hex>]... [--height H] [--activated N]
      |  Evaluates the tree's expression in a context holding only SELF (value 1000000, creation height 0, no
      |  tokens, the --reg registers R4..R9; no other boxes, no headers). Prints `value: <data> : <type>` and
      |  `cost: <block cost>`; a failure prints `error: ...` and exits 1.
      |  --var N=<hex>   context variable N (0..255): a constant's hex, type then data (`hexless value` makes it)
      |  --reg R4=<hex>  register R4..R9 of SELF, the same way
      |  --height H      the block height HEIGHT sees (default 0)
      |  --activated N   the activated script version (default 3); a tree of a higher version is refused""".stripMargin

  /** The expression the reference evaluates for `tree` (constants substituted when segregated). */
  def proposition(tree: ErgoTree): Value[SType] = tree.toProposition(tree.isConstantSegregation)

  /** The expression of `tree` evaluated in `ctx`, under the versions the reference uses (activated, tree). */
  def evalValue(ctx: ErgoLikeContext, tree: ErgoTree): Either[Throwable, (Any, Int)] =
    Try(VersionContext.withVersions(ctx.activatedScriptVersion, tree.version) {
      CErgoTreeEvaluator.eval(ctx, tree.constants, proposition(tree), DefaultEvalSettings)
    }).toEither

  private def pair(s: String, what: String): (String, String) = s.indexOf('=') match {
    case -1 => Cli.usage(s"$what needs NAME=<hex>, not '$s'")
    case i  => (s.take(i), s.drop(i + 1))
  }

  def run(args: Seq[String]): Int = {
    val a = new Cli.Args(args, Set("--var", "--reg", "--height", "--activated"))
    a.unknownFlags(Set.empty)
    val bytes = Cli.readHex(a.positionals.headOption.orNull, "the tree hex")
    val activated = a.int("--activated", 3)
    val height = a.int("--height", 0)
    val vars = a.strs("--var").map { s =>
      val (k, v) = pair(s, "--var")
      val id = scala.util.Try(k.toInt).toOption.filter(n => n >= 0 && n <= 255).getOrElse(Cli.usage(s"--var id must be 0..255, not '$k'"))
      id.toByte -> v
    }
    val regs = a.strs("--reg").map { s =>
      val (k, v) = pair(s, "--reg")
      val n = if (k.matches("[Rr][4-9]")) k.drop(1).toInt else Cli.usage(s"--reg register must be R4..R9, not '$k'")
      n -> v
    }
    try {
      // the tree is read leniently (any root type, as `hexless tree` shows first), the values in the activated version, as the reference reads them
      val result = VersionContext.withVersions(activated.toByte, activated.toByte) {
        val tree = ErgoTreeSerializer.DefaultSerializer.deserializeErgoTree(SigmaSerializer.startReader(bytes), SigmaSerializer.MaxPropositionSize, false)
        val constant = (h: String) => Cli.readConstant(h): EvaluatedValue[SType]
        val ctx = Contexts.selfOnly(tree, regs.map { case (n, h) => n -> constant(h) }.toMap,
          vars.map { case (k, h) => k -> constant(h) }.toMap, height, activated)
        evalValue(ctx, tree).map { vc => (vc._1, vc._2, Pretty.tpe(proposition(tree).tpe)) }
      }
      result match {
        case Right((v, cost, tpe)) => println(s"value: ${Pretty.data(v)} : $tpe"); println(s"cost: $cost"); 0
        case Left(t)               => println(s"error: ${Cli.errText(t)}"); 1
      }
    } catch { case t: Cli.UsageError => throw t; case t: Throwable if !t.isInstanceOf[VirtualMachineError] => println(s"error: ${Cli.errText(t)}"); 1 }
  }
}

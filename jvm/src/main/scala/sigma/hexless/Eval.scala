package sigma.hexless

import scala.util.Try

import org.ergoplatform.validation.ValidationRules.CheckV6Type
import sigma.VersionContext
import sigma.ast.{ErgoTree, EvaluatedValue, SType, Value}
import sigma.serialization.{ErgoTreeSerializer, SigmaSerializer}
import org.ergoplatform.{ErgoBox, ErgoLikeContext, ErgoLikeTransaction}
import sigmastate.interpreter.CErgoTreeEvaluator
import sigma.serialization.GroupElementSerializer
import sigmastate.interpreter.CErgoTreeEvaluator.DefaultEvalSettings

/** `hexless eval`: an ErgoTree's expression evaluated by the reference's CErgoTreeEvaluator. */
object Eval extends Main.Command {
  val usage: String =
    """usage: hexless eval <tree hex | @file> [--var N=<hex>]... [--reg R<n>=<hex>]... [--height H] [--activated N]
      |  Evaluates the tree's expression in a context holding only SELF (value 1000000, creation height 0, no
      |  tokens, the --reg registers R4..R9; no other boxes, no headers). Prints `value: <data> : <type>` and
      |  `cost: <block cost>`; a failure, or bytes after the tree, prints `error: ...` and exits 1.
      |  --var N=<hex>   context variable N (0..127): a constant's hex, type then data (`hexless value` makes it)
      |  --reg R4=<hex>  register R4..R9 of SELF, the same way. In both, an Option, Header or UnsignedBigInt (also
      |                  inside a collection or tuple) is refused (rule 1019), as the reference's parsers refuse it
      |  --height H      the block height HEIGHT sees (default 0)
      |  --activated N   the activated script version (default 3); a tree of a higher version is refused
      |       hexless eval --tx <hex | json | @file | -> --boxes <box>... [--data-boxes <box>...] [--input N] [--height H]
      |                    [--timestamp T] [--miner-pk <hex>] [--block-version V] [--activated N]
      |  Runs input N's script (default 0) in the context of the transaction that spends it, as the reference builds
      |  it when validating that input, and prints `reduces to: <TrueProp | FalseProp | the proposition>`, then
      |  `cost: <block cost>`. The script is the tree of the box input N spends; a failure prints `error: ...`, exit 1.
      |  --tx <...>         the transaction: its hex, the reference's JSON (signed or unsigned), a @file or - (stdin)
      |  --boxes <box>      the boxes the inputs spend, one --boxes per input, in input order: a full box's hex or
      |                     JSON (it has an id; a candidate is refused). Each id must equal its input's box id (exit 2)
      |  --data-boxes <box> the boxes the data inputs read, one per data input, in order, the same way
      |  --input N          which input runs (default 0)
      |  --height H         the pre-header's height, HEIGHT (default 0)    --timestamp T  its timestamp (default 0)
      |  --miner-pk <hex>   the pre-header's miner key, a group element's 33 bytes (default the group generator)
      |  --block-version V  the pre-header's version (default activated + 1)
      |  The pre-header's parent id is 32 zero bytes, its nBits 0; no headers; the extension is the input's own.
      |  --activated N      the activated script version (default 3). Only one of --tx and --boxes may read stdin.""".stripMargin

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

  /** A box from hex or the reference's JSON (text starting with `{`); a candidate is a usage error naming `what`. */
  private def fullBox(arg: String, what: String): ErgoBox = {
    val text = Cli.readText(arg).trim
    val parsed = if (text.startsWith("{")) Json.parseBox(text) else Box.parse(Cli.readHex(text, s"$what's hex"))
    parsed.fold(_ => Cli.usage(s"$what is a box candidate, with no id; give a full box (box ... --tx-id <id> --index N)"), identity)
  }

  private def txOf(arg: String): ErgoLikeTransaction = {
    val text = Cli.readText(arg).trim
    if (text.startsWith("{")) Json.parseTx(text) match {
      case Right(t) => t
      case Left(u)  => new ErgoLikeTransaction(u.inputs.map(_.inputToSign), u.dataInputs, u.outputCandidates)
    } else {
      val bytes = Cli.readHex(text, "the transaction hex")
      val r = SigmaSerializer.startReader(bytes)
      val t = ErgoLikeTransaction.serializer.parse(r)
      if (r.position != bytes.length)
        throw new IllegalArgumentException(s"${bytes.length - r.position} byte(s) left after the transaction (it ends at byte ${r.position} of ${bytes.length})")
      t
    }
  }

  /** The `--tx` form: input N's script in its transaction's context. */
  private def runTx(a: Cli.Args): Int = {
    if (a.positionals.nonEmpty) Cli.usage("--tx takes the tree from the box input N spends; no tree argument")
    val stray = Seq("--var", "--reg").filter(o => a.strs(o).nonEmpty)
    if (stray.nonEmpty) Cli.usage(s"${stray.head} belongs to the SELF-only form; with --tx the registers are the boxes' and the variables the input's")
    val txArg = a.strs("--tx") match { case Seq(x) => x; case _ => Cli.usage("--tx is given once") }
    val boxArgs = a.strs("--boxes")
    val dataArgs = a.strs("--data-boxes")
    val stdinUses = (txArg +: (boxArgs ++ dataArgs)).count(_ == "-")
    if (stdinUses > 1) Cli.usage(s"stdin (-) is given $stdinUses times; it can be read once")
    val activated = a.activated()
    val index = a.int("--input", 0)
    val height = a.height()
    val timestamp = a.str("--timestamp").map(v => scala.util.Try(v.toLong).getOrElse(Cli.usage("--timestamp takes a number"))).getOrElse(0L)
    val blockVersion = a.str("--block-version").map(v => scala.util.Try(v.toByte).toOption.filter(_ >= 0).getOrElse(Cli.usage(s"--block-version takes a number 0..127, not '$v'"))).getOrElse {
      // the default block version is activated + 1, which must itself be a byte
      if (activated == 127) Cli.usage("--activated 127 has no block version above it: give --block-version")
      (activated + 1).toByte
    }
    val minerPk = a.str("--miner-pk").map { h =>
      val b = Cli.readHex(h, "the miner key hex")
      if (b.length != 33) Cli.usage(s"the miner key is 33 bytes of hex (a group element), '$h' is ${b.length}")
      b
    }.getOrElse(Contexts.defaultMinerPk)
    try {
      val result = VersionContext.withVersions(activated.toByte, activated.toByte) {
        val tx = txOf(txArg)
        if (index < 0 || index >= tx.inputs.length) Cli.usage(s"--input $index: the transaction has ${tx.inputs.length} input(s)")
        if (boxArgs.length != tx.inputs.length)
          Cli.usage(s"the transaction has ${tx.inputs.length} input(s) and ${boxArgs.length} --boxes were given; give one per input, in input order")
        if (dataArgs.length != tx.dataInputs.length)
          Cli.usage(s"the transaction has ${tx.dataInputs.length} data input(s) and ${dataArgs.length} --data-boxes were given; give one per data input, in order")
        val boxes = boxArgs.zipWithIndex.map { case (b, i) => fullBox(b, s"--boxes entry $i") }.toIndexedSeq
        val data = dataArgs.zipWithIndex.map { case (b, i) => fullBox(b, s"--data-boxes entry $i") }.toIndexedSeq
        boxes.zipWithIndex.foreach { case (b, i) =>
          if (!java.util.Arrays.equals(b.id, tx.inputs(i).boxId))
            Cli.usage(s"--boxes entry $i has id ${Cli.hex(b.id)}, but input $i of the transaction spends box ${Cli.hex(tx.inputs(i).boxId)}")
        }
        data.zipWithIndex.foreach { case (b, i) =>
          if (!java.util.Arrays.equals(b.id, tx.dataInputs(i).boxId))
            Cli.usage(s"--data-boxes entry $i has id ${Cli.hex(b.id)}, but data input $i of the transaction reads box ${Cli.hex(tx.dataInputs(i).boxId)}")
        }
        val ctx = Contexts.forInput(tx, boxes, data, index, height, timestamp, minerPk, blockVersion, activated)
        val tree = boxes(index).ergoTree
        scala.util.Try(VersionContext.withVersions(activated.toByte, tree.version) {
          CErgoTreeEvaluator.evalToCrypto(ctx, tree, DefaultEvalSettings)
        }).toEither
      }
      result match {
        case Right(r) => println(s"reduces to: ${Pretty.propText(r.value)}"); println(s"cost: ${r.cost}"); 0
        case Left(t)  => println(s"error: ${Cli.errText(t)}"); 1
      }
    } catch {
      case t: Cli.UsageError => throw t
      case t: Json.BadJson => Cli.usage(t.getMessage)
      case t: Throwable if !t.isInstanceOf[VirtualMachineError] => Console.err.println(s"hexless eval: ${Cli.errText(t)}"); 1
    }
  }

  def run(args: Seq[String]): Int = {
    val a = new Cli.Args(args, Set("--var", "--reg", "--height", "--activated", "--tx", "--boxes", "--data-boxes", "--input", "--timestamp", "--miner-pk", "--block-version"))
    a.unknownFlags(Set.empty)
    if (a.strs("--tx").nonEmpty) return runTx(a)
    val txOnly = Seq("--boxes", "--data-boxes", "--input", "--timestamp", "--miner-pk", "--block-version").filter(o => a.str(o).isDefined)
    if (txOnly.nonEmpty) Cli.usage(s"${txOnly.head} belongs to the transaction form: give --tx")
    val bytes = Cli.readHex(a.positionals.headOption.orNull, "the tree hex")
    val activated = a.activated()
    val height = a.height()
    val vars = a.strs("--var").map { s =>
      val (k, v) = pair(s, "--var")
      val id = scala.util.Try(k.toInt).toOption.filter(n => n >= 0 && n <= 127).getOrElse(Cli.usage(s"--var id must be 0..127, not '$k'"))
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
        val r = SigmaSerializer.startReader(bytes)
        val tree = ErgoTreeSerializer.DefaultSerializer.deserializeErgoTree(r, SigmaSerializer.MaxPropositionSize, false)
        // bytes after the tree are an error, as `hexless address` reports them
        if (r.position != bytes.length)
          throw new IllegalArgumentException(s"${bytes.length - r.position} byte(s) left after the tree (it ends at byte ${r.position} of ${bytes.length})")
        // the reference's box and context-extension parsers check each value with CheckV6Type (rule 1019), as
        // `hexless box` does for its register flags
        val constant = (h: String) => { val c = Cli.readConstant(h); CheckV6Type(c); c: EvaluatedValue[SType] }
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

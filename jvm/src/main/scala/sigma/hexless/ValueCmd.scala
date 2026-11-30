package sigma.hexless

import sigma.VersionContext
import sigma.ast.{Constant, DeserializationSigmaBuilder, SType}
import sigma.serialization.ConstantSerializer

/** `hexless value`: an ErgoScript expression to a constant's hex, and (with -d) a constant's hex back to its value. */
object ValueCmd extends Main.Command {
  val usage: String =
    """usage: hexless value <expression> [--activated N] [--tree N] [--show]
      |       hexless value -d <value hex | @file | ->
      |  <expression>: ErgoScript, compiled by the reference's compiler. A compiled constant is used as it is; any other
      |  expression is evaluated in a SELF-only context (as `hexless eval` does) and its result becomes the constant.
      |  Prints the constant's hex, type then data, as the reference's serializer writes it; a value position of any
      |  other command takes it.
      |  --show          after the hex, print what `value -d` prints for it
      |  -d              decode: print `<data> : <type>` for a constant, or the expression and its type for a
      |                  register value such as a tuple; bytes left after the value are an error (exit 1)
      |  --activated N   the activated script version (default 3)
      |  --tree N        the script version the expression is compiled, evaluated and written under (default 3)
      |  Text as Coll[Byte]: the compiler has no UTF-8 conversion; the string literal goes through Base64 instead,
      |  fromBase64("aGVsbG8=") is the bytes of `hello` (0e0568656c6c6f). Others: fromBase16("0a0b"), fromBase58(...).
      |  Errors go to stderr; exit 1 when the compiler rejects the expression or a value fails, 2 for a bad command line.""".stripMargin

  private val serializer = ConstantSerializer(DeserializationSigmaBuilder)

  final class CompileError(msg: String) extends Exception(msg)

  /** Function types have no constant form. */
  private def canBeConstant(t: SType): Boolean = !t.isInstanceOf[sigma.ast.SFunc]

  /** The constant for `expr`: the compiled constant itself, or the result of evaluating the compiled expression. */
  def encode(expr: String, activated: Int, tree: Int): Constant[SType] =
    VersionContext.withVersions(activated.toByte, tree.toByte) {
      val compiled0 = try Kit.compileExpr(expr) catch {
        case t: Throwable if !t.isInstanceOf[VirtualMachineError] => throw new CompileError(Cli.compilerText(t))
      }
      compiled0 match {
        case c: Constant[SType @unchecked] => c
        case compiled if !canBeConstant(compiled.tpe) =>
          throw new IllegalArgumentException(s"a value of type ${Pretty.tpe(compiled.tpe)} cannot be a constant")
        case compiled =>
          val t = Kit.tree(compiled, tree)
          val ctx = Contexts.selfOnly(t, Map.empty, Map.empty, 0, activated)
          Eval.evalValue(ctx, t) match {
            case Right((v, _)) => Constant[SType](v.asInstanceOf[SType#WrappedType], compiled.tpe)
            case Left(e)       => throw e
          }
      }
    }

  /** `<data> : <type>` for a constant. */
  def describe(c: Constant[SType]): String = s"${Pretty.data(c.value)} : ${Pretty.tpe(c.tpe)}"

  def run(args: Seq[String]): Int = {
    val decode = args.contains("-d")
    val a = new Cli.Args(args.filterNot(_ == "-d"), Set("--activated", "--tree"))
    a.unknownFlags(Set("--show"))
    if (a.positionals.size != 1) Cli.usage(if (decode) "one value hex expected" else "one expression expected")
    val arg = a.positionals.head
    val activated = a.activated()
    val tree = a.treeVersion()
    try {
      if (decode) {
        val v = VersionContext.withVersions(activated.toByte, tree.toByte) { Cli.readValue(arg) }
        println(Pretty.value(v))
      } else {
        // written under the versions the expression was evaluated under; outside them the library default
        // (activated 1, tree 1) applies, which cannot write an Option or an UnsignedBigInt
        VersionContext.withVersions(activated.toByte, tree.toByte) {
          val c = encode(arg, activated, tree)
          println(Cli.hex(serializer.toBytes(c)))
          if (a.flag("--show")) println(describe(c))
        }
      }
      0
    } catch {
      case t: Cli.UsageError => throw t
      case e @ (_: CompileError | _: IllegalArgumentException) => Console.err.println(s"hexless value: ${e.getMessage}"); 1
      case t: Throwable if !t.isInstanceOf[VirtualMachineError] => Console.err.println(s"hexless value: ${Cli.errText(t)}"); 1
    }
  }
}

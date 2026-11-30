package sigma.hexless

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Paths}

import scala.reflect.runtime.currentMirror
import scala.tools.reflect.{ToolBox, ToolBoxError}

import sigma.VersionContext

/** `hexless-scala` (entry point: ScalaMain): compiles the caller's Scala with the ToolBox, inside a wrapper that imports sigma-state and the
  * Kit, runs it under VersionContext.withVersions(activated, tree) and prints the last expression's value with its
  * bytes. */
object Build extends Main.Command {
  val usage: String =
    """usage: hexless-scala [--activated N] [--tree N] (-e '<scala>' | <file.scala> | -)
      |  Compiles the Scala against the reference (sigma-state), runs it under
      |  VersionContext.withVersions(activated, tree), default 3 and 3, and prints the value of its last
      |  expression with its exact bytes. The kit (tree, compile, const, candidate, box, input, tx, parseTx, ...)
      |  and examples: the hexless README and skill.""".stripMargin

  private val Preamble: Seq[String] = Seq(
    "import sigma.ast._",
    "import sigma.ast.syntax._",
    "import sigma.data._",
    "import sigma.{Coll, Colls, VersionContext}",
    "import org.ergoplatform._",
    "import org.ergoplatform.ErgoBox._",
    "{",
    "import sigma.hexless.Kit._")

  private def number(opt: String, v: String): Int =
    scala.util.Try(v.toInt).getOrElse(Cli.usage(s"$opt takes a number, not '$v'"))

  def run(args: Seq[String]): Int = {
    var activated = 3
    var treeVersion = 3
    var code: Option[String] = None
    var i = 0
    while (i < args.length) {
      args(i) match {
        case "--activated" if i + 1 < args.length => activated = number("--activated", args(i + 1)); i += 1
        case "--tree" if i + 1 < args.length      => treeVersion = number("--tree", args(i + 1)); i += 1
        case "-e" if i + 1 < args.length          => code = Some(args(i + 1)); i += 1
        case "-"                                  => code = Some(scala.io.Source.stdin.mkString)
        case f if !f.startsWith("-")              =>
          code = Some(try new String(Files.readAllBytes(Paths.get(f)), StandardCharsets.UTF_8) catch {
            case _: java.io.IOException | _: java.nio.file.InvalidPathException => Cli.usage(s"cannot read the file $f")
          })
        case other                                => Cli.usage(s"unknown argument $other")
      }
      i += 1
    }
    val userCode = code.getOrElse(Cli.usage("no code given"))
    val pre = Preamble :+ "{"
    val src = (pre :+ userCode :+ "}" :+ "}").mkString("\n")
    val offset = pre.length

    val tb = currentMirror.mkToolBox()
    VersionContext.withVersions(activated.toByte, treeVersion.toByte) {
      try {
        val compiled = tb.compile(tb.parse(src))
        Printer.printTop(compiled(), None)
        0
      } catch {
        case e: ToolBoxError =>
          val infos = tb.frontEnd.infos.toSeq.filter(_.severity == tb.frontEnd.ERROR)
          if (infos.isEmpty) println(s"compile error: ${e.getMessage}")
          infos.foreach { info =>
            val line = scala.util.Try(info.pos.line - offset).toOption.filter(_ > 0)
            println(s"compile error${line.fold("")(l => s" (line $l)")}: ${info.msg}")
          }
          1
        case t: Throwable =>
          println(s"error: ${Cli.errText(t)}")
          1
      }
    }
  }
}

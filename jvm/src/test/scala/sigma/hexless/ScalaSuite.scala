package sigma.hexless

import java.io.{ByteArrayOutputStream, PrintStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}

/** `hexless-scala` (Build, behind ScalaMain): the kit's output, exact bytes included. */
class ScalaSuite extends munit.FunSuite {
  private val root: Path = {
    val start = Paths.get("").toAbsolutePath
    Iterator.iterate(start)(_.getParent).takeWhile(_ != null)
      .find(p => Files.isDirectory(p.resolve("tests").resolve("fixtures")))
      .getOrElse(sys.error(s"no tests/fixtures above $start"))
  }

  private def build(args: String*): (Int, Seq[String]) = {
    val out = new ByteArrayOutputStream
    val ps = new PrintStream(out, true, "UTF-8")
    val code = Console.withOut(ps) { Build.run(args) }
    ps.flush()
    (code, out.toString("UTF-8").split("\n").toSeq)
  }

  /** The value on the `  <name>  <value>` line. */
  private def field(lines: Seq[String], name: String): Option[String] =
    lines.collectFirst { case l if l.startsWith(s"  $name ") => l.drop(2 + name.length).trim }

  test("a tree built in Scala prints its hex") {
    val (code, lines) = build("-e", "tree(ValUse(1, SSigmaProp), version = 0)")
    assertEquals(code, 0)
    assertEquals(field(lines, "hex"), Some("007201"), lines.mkString("\n"))
  }

  test("a transaction parsed in Scala prints its hex and id") {
    val hex = new String(Files.readAllBytes(root.resolve("tests/fixtures/testnet-tx-e215efc1.hex")), UTF_8).trim
    val (code, lines) = build("-e", s"""parseTx("$hex")""")
    assertEquals(code, 0)
    assertEquals(field(lines, "hex"), Some(hex), lines.mkString("\n"))
    assertEquals(field(lines, "id"), Some("e215efc10aecd03933cf1c967d65a653f618bbac49c1e13c926bcc382c59df50"), lines.mkString("\n"))
  }

  test("ScalaMain.run: -h prints the usage naming hexless-scala, a bad argument exits 2") {
    val out = new ByteArrayOutputStream
    val err = new ByteArrayOutputStream
    val (help, bad) = Console.withOut(new PrintStream(out, true, "UTF-8")) {
      Console.withErr(new PrintStream(err, true, "UTF-8")) { (ScalaMain.run(Seq("-h")), ScalaMain.run(Seq("--bogus"))) }
    }
    assertEquals(help, 0)
    assert(out.toString("UTF-8").startsWith("usage: hexless-scala"), out.toString("UTF-8"))
    assertEquals(bad, 2)
    assert(err.toString("UTF-8").startsWith("hexless-scala: unknown argument --bogus"), err.toString("UTF-8"))
  }

  test("ScalaMain.run: a version that is not a number, or a file that cannot be read, exits 2 naming it") {
    def run(args: String*): (Int, String) = {
      val err = new ByteArrayOutputStream
      val code = Console.withOut(new PrintStream(new ByteArrayOutputStream, true, "UTF-8")) {
        Console.withErr(new PrintStream(err, true, "UTF-8")) { ScalaMain.run(args) }
      }
      (code, err.toString("UTF-8"))
    }
    val (c1, e1) = run("--activated", "x", "-e", "1")
    assertEquals(c1, 2); assert(e1.startsWith("hexless-scala: --activated takes a number, not 'x'"), e1)
    val (c2, e2) = run("--tree", "x", "-e", "1")
    assertEquals(c2, 2); assert(e2.startsWith("hexless-scala: --tree takes a number, not 'x'"), e2)
    val (c3, e3) = run("no-such-file.scala")
    assertEquals(c3, 2); assert(e3.startsWith("hexless-scala: cannot read the file no-such-file.scala"), e3)
  }
}

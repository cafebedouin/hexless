package sigma.hexless

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, PrintStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}

import scala.collection.JavaConverters._

/** One test per directory under tests/cases: args (one per line, $ROOT = the repository), optional stdin,
  * stdout (exact), exit, optional stderr (exact; compared only when the file exists). A `requires` file holding `map` skips the case when no map directory exists; any other content fails the case. */
class GoldenSuite extends munit.FunSuite {
  private val root: Path = {
    val start = Paths.get("").toAbsolutePath
    Iterator.iterate(start)(_.getParent).takeWhile(_ != null)
      .find(p => Files.isDirectory(p.resolve("tests").resolve("cases")))
      .getOrElse(sys.error(s"no tests/cases above $start"))
  }

  private def text(p: Path): String = new String(Files.readAllBytes(p), UTF_8)

  private def haveMap: Boolean =
    sys.env.get("HEXLESS_MAP").filter(_.nonEmpty).map(Paths.get(_)).exists(Files.isDirectory(_)) ||
      Files.isDirectory(root.resolve("jvm").resolve("target").resolve("map"))

  private val cases: Seq[Path] = {
    val s = Files.list(root.resolve("tests").resolve("cases"))
    try s.iterator.asScala.filter(Files.isDirectory(_)).toList.sortBy(_.getFileName.toString) finally s.close()
  }

  cases.foreach { dir =>
    val name = dir.getFileName.toString
    test(name) {
      val req = dir.resolve("requires")
      val requires = if (Files.exists(req)) text(req).trim else ""
      if (requires.nonEmpty && requires != "map")
        fail(s"$name: unknown requires '$requires' (only 'map' is understood)")
      if (requires == "map" && !haveMap) {
        println(s"skipped $name: needs the map (set HEXLESS_MAP or build jvm/target/map)")
      } else {
        // One argument per line; the last line may lack its newline.
        val lines = text(dir.resolve("args")).split("\n", -1).toList
        val args = (if (lines.last.isEmpty) lines.dropRight(1) else lines).map(_.replace("$ROOT", root.toString))
        val stdinFile = dir.resolve("stdin")
        val stdin = if (Files.exists(stdinFile)) Files.readAllBytes(stdinFile) else Array.emptyByteArray
        val out = new ByteArrayOutputStream
        val ps = new PrintStream(out, true, "UTF-8")
        val err = new ByteArrayOutputStream
        val eps = new PrintStream(err, true, "UTF-8")
        val code = Console.withIn(new ByteArrayInputStream(stdin)) {
          Console.withErr(eps) { Console.withOut(ps) { Main.run(args) } }
        }
        ps.flush()
        assertEquals(out.toString("UTF-8"), text(dir.resolve("stdout")))
        val stderrFile = dir.resolve("stderr")
        if (Files.exists(stderrFile)) assertEquals(err.toString("UTF-8"), text(stderrFile))
        assertEquals(code, text(dir.resolve("exit")).trim.toInt)
      }
    }
  }
}

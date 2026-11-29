package sigma.hexless.map

import java.io.IOException
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{FileVisitOption, Files, Path, Paths}
import java.util.stream.Collectors

import scala.collection.JavaConverters._
import scala.collection.mutable

/** Build the reader-flow map for the hexless `map` command.
  *
  * Runs the ASM extractor (JvmMap) over a sigma-state jar plus a hierarchy jar
  * (scorex-util), then walks the companion source checkout to resolve every
  * method's source file (as `graph.py`'s `path()` does) and records the text
  * of every source line any method or event names.
  *
  * Writes:
  *   - `methods.tsv`: the extractor's columns plus `path`.
  *   - `events.tsv`:  the extractor's unchanged output.
  *   - `lines.tsv`:   `path`, `line`, `text` for every cited line.
  *
  * JVM-only (depends on ASM); kept out of the native binary. Run via
  * `bin/hexless-map-build` (or `sbt "runMain sigma.hexless.map.MapBuild ..."`).
  */
object MapBuild {
  def main(args: Array[String]): Unit = {
    if (args.length != 4) {
      System.err.println("usage: MapBuild <sigma-state.jar> <scorex-util.jar> <source-checkout> <out-dir>")
      sys.exit(2)
    }
    val sigmaJar = args(0)
    val scorexJar = args(1)
    val srcRoot = Paths.get(args(2)).toAbsolutePath.normalize
    val outDir = Paths.get(args(3)).toAbsolutePath.normalize
    Files.createDirectories(outDir)

    // 1. ASM extractor: methods.tsv (without path) + events.tsv.
    JvmMap.main(Array(outDir.toString, sigmaJar, scorexJar))

    // 2. Index source files, resolve `path` per method, rewrite methods.tsv.
    val index = new SourceIndex(srcRoot)
    val methodsPath = outDir.resolve("methods.tsv")
    val methodRows = readTsv(methodsPath)
    val methodsHeader = methodRows.head
    val methods = methodRows.tail.map(cols => methodsHeader.zip(cols).toMap)
    val resolved: Seq[(Seq[String], String)] = methods.map { row =>
      val src = row.getOrElse("source", "")
      val path = if (src.isEmpty) "" else index.pathFor(src)
      (methodsHeader.map(row).toSeq, path)
    }
    writeMethodsTsv(methodsPath, methodsHeader, resolved)

    // 3. Collect every cited (path, line) and write lines.tsv.
    val pathOf: Map[String, String] = methods.map { row =>
      val src = row.getOrElse("source", "")
      row("id") -> (if (src.isEmpty) "" else index.pathFor(src))
    }.toMap
    val cited = mutable.Set[(String, Int)]()
    for (row <- methods) {
      val p = pathOf(row("id"))
      if (p.nonEmpty) {
        val lo = parseInt(row.getOrElse("line_first", "0"))
        val hi = parseInt(row.getOrElse("line_last", "0"))
        if (lo > 0) cited += ((p, lo))
        if (hi > 0) cited += ((p, hi))
      }
    }
    val eventsPath = outDir.resolve("events.tsv")
    val eventRows = readTsv(eventsPath)
    if (eventRows.nonEmpty) {
      val eHeader = eventRows.head
      for (cols <- eventRows.tail) {
        val e = eHeader.zip(cols).toMap
        val p = pathOf.getOrElse(e.getOrElse("caller", ""), "")
        val ln = parseInt(e.getOrElse("line", "0"))
        if (p.nonEmpty && ln > 0) cited += ((p, ln))
      }
    }
    writeLinesTsv(outDir.resolve("lines.tsv"), cited.toSeq, srcRoot)
  }

  private def parseInt(s: String): Int = try if (s.isEmpty) 0 else s.toInt catch { case _: NumberFormatException => 0 }

  /** Reads a tab-separated file; returns header + rows. Fields are not escaped (as JvmMap produces). */
  private def readTsv(p: Path): Seq[Seq[String]] = {
    if (!Files.exists(p)) return Seq.empty
    val bytes = Files.readAllBytes(p)
    val text = new String(bytes, UTF_8)
    val rows = text.split("\n", -1).toSeq
    val stripped = if (rows.nonEmpty && rows.last.isEmpty) rows.dropRight(1) else rows
    stripped.map(_.split("\t", -1).toSeq)
  }

  private def writeMethodsTsv(p: Path, header: Seq[String], rows: Seq[(Seq[String], String)]): Unit = {
    val sb = new StringBuilder
    sb.append((header :+ "path").mkString("\t")).append('\n')
    for ((cols, path) <- rows) sb.append((cols :+ path).mkString("\t")).append('\n')
    Files.write(p, sb.toString.getBytes(UTF_8))
  }

  private def writeLinesTsv(p: Path, cited: Seq[(String, Int)], srcRoot: Path): Unit = {
    val byPath: Map[String, Seq[Int]] = cited.groupBy(_._1).mapValues(xs => xs.map(_._2).distinct.sorted.toSeq).toMap
    val sb = new StringBuilder
    sb.append("path\tline\ttext\n")
    for (path <- byPath.keys.toSeq.sorted) {
      val file = srcRoot.resolve(path)
      val lines: Seq[String] =
        if (Files.isRegularFile(file))
          try Files.readAllLines(file, UTF_8).asScala.toVector catch { case _: IOException => Vector.empty }
        else Vector.empty
      for (ln <- byPath(path)) {
        val text = if (ln >= 1 && ln <= lines.length) lines(ln - 1) else ""
        sb.append(path).append('\t').append(ln.toString).append('\t')
          .append(clean(text)).append('\n')
      }
    }
    Files.write(p, sb.toString.getBytes(UTF_8))
  }

  private def clean(s: String): String = s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ')

  /** Finds a source path for a `pkg/File.scala` source attribute, mirroring `graph.py`'s `_index_sources` + `path`. */
  private class SourceIndex(root: Path) {
    private val bySuffix = mutable.Map[String, mutable.ArrayBuffer[String]]()
    private val byBase = mutable.Map[String, mutable.ArrayBuffer[String]]()
    private val Skip = Set(".git", "test", "target", "js")
    if (Files.isDirectory(root)) {
      val stream = Files.walk(root, FileVisitOption.FOLLOW_LINKS)
      try {
        stream.iterator.asScala.foreach { p =>
          if (Files.isRegularFile(p) && p.getFileName.toString.endsWith(".scala")) {
            // Reject any file whose relative path crosses a skipped directory segment.
            val rel = root.relativize(p).toString.replace('\\', '/')
            val segments = rel.split('/')
            if (!segments.dropRight(1).exists(Skip.contains)) {
              val base = p.getFileName.toString
              byBase.getOrElseUpdate(base, mutable.ArrayBuffer.empty) += rel
              val marker = "/src/main/scala/"
              val i = rel.indexOf(marker)
              if (i >= 0) bySuffix.getOrElseUpdate(rel.substring(i + marker.length), mutable.ArrayBuffer.empty) += rel
            }
          }
        }
      } finally stream.close()
    }

    def pathFor(src: String): String = {
      val exact = bySuffix.getOrElse(src, mutable.ArrayBuffer.empty)
      val base = src.lastIndexOf('/') match { case -1 => src; case i => src.substring(i + 1) }
      val cands: Seq[String] = if (exact.nonEmpty) exact.toSeq else byBase.getOrElse(base, mutable.ArrayBuffer.empty).toSeq
      if (cands.isEmpty) src
      else cands.sortBy(p => ((if (p.contains("/shared/")) 0 else if (p.contains("/jvm/")) 1 else 2), p)).head
    }
  }
}

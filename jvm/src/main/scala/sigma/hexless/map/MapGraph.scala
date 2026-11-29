package sigma.hexless.map

import java.io.IOException
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scala.collection.mutable
import scala.util.matching.Regex

/** The reader-flow graph of a sigma-state build, as produced by `MapBuild`.
  *
  * Loads `methods.tsv`, `events.tsv` and `lines.tsv` from `dir`, folds
  * single-edge wrappers (Scala bridges, `$adapted` lambdas, forwarders) into
  * their targets, and groups events into:
  *   - `edges`:     the graph proper (CALL / DISPATCH / LAMBDA).
  *   - `state`:     reader-state reads and writes.
  *   - `reads`:     byte-read site counts (unused by the query but kept).
  *   - `newreader`: places that create a reader.
  *
  * All I/O lives here; `MapCmd` queries the loaded structure. Mirrors
  * `map/graph.py`'s `Graph`, with the source-file resolution moved to
  * `MapBuild` (the `path` column) so the queryable graph is JVM-free.
  */
final class MapGraph(dir: Path) {
  import MapGraph._

  private val methodsRows: Seq[Map[String, String]] = readTsv(dir.resolve("methods.tsv"))
  private val eventRows: Seq[Map[String, String]] = readTsv(dir.resolve("events.tsv"))

  /** Methods keyed by id. */
  val methods: Map[String, Map[String, String]] = methodsRows.map(r => r("id") -> r).toMap

  private val rawEdges = mutable.LinkedHashMap[String, mutable.ArrayBuffer[Event]]()
  /** reader-state sites: method -> [(line, label, op)]. LinkedHashMap to match graph.py's defaultdict insertion order. */
  val state: mutable.LinkedHashMap[String, Seq[(Int, String, String)]] = {
    val m = mutable.LinkedHashMap[String, mutable.ArrayBuffer[(Int, String, String)]]()
    for (e <- eventRows) {
      e.get("kind") match {
        case Some("STATE") =>
          m.getOrElseUpdate(e("caller"), mutable.ArrayBuffer.empty) += ((parseInt(e.getOrElse("line", "0")), e.getOrElse("target", ""), e.getOrElse("detail", "")))
        case _ =>
      }
    }
    m.map { case (k, v) => k -> v.toSeq }
  }
  /** Method -> number of byte-read sites (READ events). Access is by key, so order doesn't matter. */
  val reads: Map[String, Int] = {
    val m = mutable.HashMap[String, Int]().withDefaultValue(0)
    for (e <- eventRows if e.get("kind").contains("READ")) m(e("caller")) = m(e("caller")) + 1
    m.toMap
  }
  /** Method -> [(line, what)] for reader-creation sites. */
  val newreader: mutable.LinkedHashMap[String, Seq[(Int, String)]] = {
    val m = mutable.LinkedHashMap[String, mutable.ArrayBuffer[(Int, String)]]()
    for (e <- eventRows if e.get("kind").contains("NEWREADER"))
      m.getOrElseUpdate(e("caller"), mutable.ArrayBuffer.empty) += ((parseInt(e.getOrElse("line", "0")), e.getOrElse("target", "")))
    m.map { case (k, v) => k -> v.toSeq }
  }
  for (e <- eventRows if e.get("kind").exists(GRAPH_KINDS.contains)) {
    val caller = e("caller")
    rawEdges.getOrElseUpdate(caller, mutable.ArrayBuffer.empty) += Event(
      line = parseInt(e.getOrElse("line", "0")),
      kind = e("kind"),
      target = e.getOrElse("target", ""),
      reader = e.getOrElse("reader", ""),
      detail = e.getOrElse("detail", ""))
  }

  /** Alias folding: wrappers (bridges, `$adapted` lambdas, forwarders) with one plain-CALL edge, no state, no NEWREADER (unless forwarder). */
  val alias: Map[String, String] = {
    val a = mutable.HashMap[String, String]()
    for ((mid, es) <- rawEdges) {
      val m = methods.getOrElse(mid, Map.empty[String, String])
      val (_, name, _) = splitId(mid)
      val lineFirst = m.getOrElse("line_first", "0")
      val isForwarder = lineFirst == "0" || lineFirst.isEmpty // no source line: compiler-made
      val isWrapper = m.getOrElse("flags", "").split(",").contains("bridge") ||
        name.endsWith("$adapted") || isForwarder
      if (isWrapper && es.length == 1 && es.head.kind != "DISPATCH"
          && !state.contains(mid) && (isForwarder || !newreader.contains(mid))) {
        a(mid) = es.head.target.split(",", -1)(0)
      }
    }
    a.toMap
  }

  def resolve(mid: String): String = {
    var cur = mid
    val seen = mutable.HashSet[String]()
    while (alias.contains(cur) && !seen.contains(cur)) {
      seen += cur
      cur = alias(cur)
    }
    cur
  }

  /** Per-source-method edges: (line, kind, [targets], readerClass, raw reader, callee detail), sorted by line.
    * LinkedHashMap preserves caller insertion order (needed by cmd_callers' stable sort). */
  val edges: mutable.LinkedHashMap[String, Seq[Edge]] = {
    val out = mutable.LinkedHashMap[String, mutable.ArrayBuffer[Edge]]()
    for ((mid, es) <- rawEdges if !alias.contains(mid)) {
      val b = mutable.ArrayBuffer[Edge]()
      for (e <- es) {
        val targets = mutable.ArrayBuffer[String]()
        for (raw <- e.target.split(",", -1)) {
          val t = resolve(raw)
          if (!targets.contains(t)) targets += t
        }
        b += Edge(e.line, e.kind, targets.toVector, readerClass(e.reader), e.reader, e.detail)
      }
      out(mid) = b.sortBy(_.line)
    }
    out.map { case (k, v) => k -> v.toSeq }
  }

  /** Repository-relative source file of a method (as resolved by MapBuild); `""` when unknown. */
  def path(mid: String): String = methods.get(mid).flatMap(_.get("path")).getOrElse("")

  def loc(mid: String, line: Option[Int] = None): String = {
    val p = path(mid)
    val ln = line.getOrElse(parseInt(methods.get(mid).flatMap(_.get("line_first")).getOrElse("0")))
    if (p.nonEmpty) s"$p:$ln" else "(outside the jar)"
  }

  /** Source lines indexed by (path, line) -> text, from `lines.tsv`. */
  val lineText: Map[(String, Int), String] = {
    val m = mutable.HashMap[(String, Int), String]()
    val rows = readTsv(dir.resolve("lines.tsv"))
    for (r <- rows) {
      val p = r.getOrElse("path", "")
      val ln = parseInt(r.getOrElse("line", "0"))
      if (p.nonEmpty && ln > 0) m((p, ln)) = r.getOrElse("text", "")
    }
    m.toMap
  }

  /** Children on the same reader. */
  def sameReaderChildren(mid: String): Iterator[(Int, String, String)] =
    edges.getOrElse(mid, Seq.empty).iterator.flatMap { e =>
      if (e.readerClass == "same") e.targets.iterator.map(t => (e.line, e.kind, t)) else Iterator.empty
    }

  /** Every method reached from `start` on `start`'s own reader; parent[start] = None. */
  def reachable(start: String): Map[String, Option[(String, Int)]] = {
    val parent = mutable.LinkedHashMap[String, Option[(String, Int)]]()
    parent(start) = None
    val q = mutable.Queue[String](start)
    while (q.nonEmpty) {
      val m = q.dequeue()
      for ((line, _k, t) <- sameReaderChildren(m) if !parent.contains(t)) {
        parent(t) = Some((m, line))
        q.enqueue(t)
      }
    }
    parent.toMap
  }

  /** BFS; each parent entry also records the reader class of the traversed edge. */
  def bfs(start: String, sameOnly: Boolean = true): Map[String, Option[(String, Int, String)]] = {
    val parent = mutable.LinkedHashMap[String, Option[(String, Int, String)]]()
    parent(start) = None
    val q = mutable.Queue[String](start)
    while (q.nonEmpty) {
      val m = q.dequeue()
      for (e <- edges.getOrElse(m, Seq.empty)) {
        if (!sameOnly || e.readerClass == "same") {
          for (t <- e.targets if !parent.contains(t)) {
            parent(t) = Some((m, e.line, e.readerClass))
            q.enqueue(t)
          }
        }
      }
    }
    parent.toMap
  }

  /** Methods whose display name OR raw id matches `pattern` (regex), aliases filtered out, sorted by id. */
  def find(pattern: String): Seq[String] = {
    val rx = new Regex(pattern)
    val names = mutable.HashSet[String]()
    names ++= edges.keysIterator
    for ((_, es) <- edges; e <- es; t <- e.targets) names += t
    names ++= state.keysIterator
    names.iterator
      .filter(m => !alias.contains(m))
      .filter(m => rx.findFirstIn(MapGraph.display(m)).isDefined || rx.findFirstIn(m).isDefined)
      .toSeq.sorted
  }
}

object MapGraph {
  val GRAPH_KINDS: Set[String] = Set("CALL", "DISPATCH", "LAMBDA")

  private val _prim: Map[Char, String] = Map(
    'B' -> "byte", 'C' -> "char", 'D' -> "double", 'F' -> "float",
    'I' -> "int", 'J' -> "long", 'S' -> "short", 'Z' -> "boolean", 'V' -> "void")

  /** Simple type names of a JVM method descriptor's parameters. */
  def params(desc: String): Seq[String] = {
    val args = desc.substring(1, desc.indexOf(')'))
    val out = mutable.ArrayBuffer[String]()
    var i = 0
    while (i < args.length) {
      var dims = 0
      while (args(i) == '[') { dims += 1; i += 1 }
      val name =
        if (args(i) == 'L') {
          val j = args.indexOf(';', i)
          val raw = args.substring(i + 1, j)
          i = j + 1
          val simple = raw.lastIndexOf('/') match { case -1 => raw; case k => raw.substring(k + 1) }
          stripTrailingDots(simple.replace("$", "."))
        } else {
          val n = _prim(args(i))
          i += 1
          n
        }
      out += name + "[]" * dims
    }
    out.toSeq
  }

  private def stripTrailingDots(s: String): String = {
    var start = 0
    var end = s.length
    while (start < end && s.charAt(start) == '.') start += 1
    while (end > start && s.charAt(end - 1) == '.') end -= 1
    s.substring(start, end)
  }

  def splitId(mid: String): (String, String, String) = {
    val lp = mid.indexOf('(')
    val ownerName = mid.substring(0, lp)
    val desc = "(" + mid.substring(lp + 1)
    val dot = ownerName.lastIndexOf('.')
    val owner = ownerName.substring(0, dot)
    val name = ownerName.substring(dot + 1)
    (owner, name, desc)
  }

  private val Lambda = """\$anonfun\$(.+?)\$(\d+)(\$adapted)?$""".r

  /** Readable method name: `ErgoBox.sigmaSerializer.parse(SigmaByteReader)`. */
  def display(mid: String): String = {
    val (owner, nameRaw, desc) = splitId(mid)
    val lastSlash = owner.lastIndexOf('/')
    val tail = if (lastSlash < 0) owner else owner.substring(lastSlash + 1)
    val cls = tail.replace("$$", "$").pipe(stripDollars).replace("$", ".")
    val name = nameRaw match {
      case Lambda(base, n, _) => s"$base.lambda$n"
      case other => other
    }
    s"$cls.$name(${params(desc).mkString(", ")})"
  }

  private def stripDollars(s: String): String = {
    var start = 0
    var end = s.length
    while (start < end && s.charAt(start) == '$') start += 1
    while (end > start && s.charAt(end - 1) == '$') end -= 1
    s.substring(start, end)
  }

  /** `same | new | bytes | other` from the extractor's `reader` field. */
  def readerClass(raw: String): String = {
    val parts: Set[String] = if (raw.isEmpty) Set.empty else raw.split('|').toSet
    if (parts.contains("same")) "same"
    else if (parts.contains("new")) "new"
    else if (raw.isEmpty || raw == "none") "bytes"
    else "other"
  }

  private def parseInt(s: String): Int = try if (s.isEmpty) 0 else s.toInt catch { case _: NumberFormatException => 0 }

  private def readTsv(p: Path): Seq[Map[String, String]] = {
    if (!Files.exists(p)) return Seq.empty
    val text = try new String(Files.readAllBytes(p), UTF_8) catch { case _: IOException => return Seq.empty }
    val rows = text.split("\n", -1).toSeq
    val stripped = if (rows.nonEmpty && rows.last.isEmpty) rows.dropRight(1) else rows
    if (stripped.isEmpty) return Seq.empty
    val header = stripped.head.split("\t", -1).toSeq
    stripped.tail.map(row => header.zip(row.split("\t", -1).toSeq).toMap)
  }

  final case class Event(line: Int, kind: String, target: String, reader: String, detail: String)
  final case class Edge(line: Int, kind: String, targets: Seq[String], readerClass: String, reader: String, callee: String)

  // Small pipe helper; we target Scala 2.12, which doesn't have `|>`.
  private implicit class PipeOps[A](val a: A) extends AnyVal { def pipe[B](f: A => B): B = f(a) }
}

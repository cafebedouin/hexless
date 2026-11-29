package sigma.hexless

import java.nio.file.{Files, Path, Paths}

import scala.collection.mutable
import scala.util.matching.Regex

import sigma.hexless.map.{MapGraph => G}

/** `hexless map`: query the reader-flow map built by `MapBuild`.
  *
  * The subcommands and their output are byte-for-byte what `map/query.py`
  * printed in the Python prototype; `--text` is the one addition (it appends
  * each cited source line's text, read from `lines.tsv`).
  *
  * The map directory is found (in order) at `$HEXLESS_MAP`, at
  * `<binary dir>/../share/hexless/map`, or at `jvm/target/map` relative to the
  * project root — the last for in-repo developer use.
  */
object MapCmd extends Main.Command {
  val usage: String =
    """usage: hexless map path FROM TO [--via VIA] [--text]
      |       hexless map reach FROM [--text]
      |       hexless map callers NAME [--text]
      |       hexless map state LABEL [--text]
      |  Asks the reader-flow map (sigma-state 6.0.7 by default) which methods run on the
      |  same SigmaByteReader, and so share its state. FROM/TO/NAME/VIA/LABEL are regex
      |  (case-sensitive) matched against names such as ErgoBox.sigmaSerializer.parse(SigmaByteReader)
      |  and against raw JVM ids.
      |    path     every chain of same-reader calls from FROM to TO, shortest first (max 12);
      |             --via VIA requires passing through VIA first
      |    reach    every method reached from FROM on FROM's reader, with its state access
      |    callers  who calls NAME, at which line, with which reader
      |    state    every site touching reader state LABEL
      |    --text   after each cited `path:line`, print that source line's text
      |  The map is found at $HEXLESS_MAP, else <binary dir>/../share/hexless/map, else jvm/target/map.""".stripMargin

  private val MAX = 12

  def run(args: Seq[String]): Int = {
    if (args.isEmpty) Cli.usage("a subcommand is expected: path, reach, callers, state")
    val a = new Cli.Args(args, Set("--via"))
    a.unknownFlags(Set("--text"))
    val pos = a.positionals
    val text = a.flag("--text")
    val dir = findMapDir() match {
      case Some(p) => p
      case None => Console.err.println(
        "hexless map: no map data found (set HEXLESS_MAP, install share/hexless/map, or build jvm/target/map with bin/hexless-map-build)")
        return 1
    }
    val g = new G(dir)
    val out = new Out(g, text)
    try pos match {
      case Seq("path", from, to) => cmdPath(g, out, from, to, a.str("--via")); 0
      case Seq("reach", from) => cmdReach(g, out, from); 0
      case Seq("callers", name) => cmdCallers(g, out, name); 0
      case Seq("state", label) => cmdState(g, out, label); 0
      case Seq(other, _*) => Cli.usage(s"unknown subcommand '$other' (expected: path, reach, callers, state)")
      case _ => Cli.usage("a subcommand is expected: path, reach, callers, state")
    } catch {
      case e: Cli.UsageError => throw e
      case e: NoMatch => Console.err.println(s"hexless map: ${e.getMessage}"); 1
    }
  }

  /** Locates the map directory: $HEXLESS_MAP, then <binary dir>/../share/hexless/map, then jvm/target/map (walked up).
    *
    * In a native image, <binary dir> is the directory of the running executable, discovered via
    * GraalVM's ProcessProperties (or /proc/self/exe on Linux as a fallback). On the JVM, the launcher
    * may set it through -Dhexless.binDir=...; otherwise we skip the share/ lookup and fall through to
    * the in-repo jvm/target/map walk-up.
    */
  private def findMapDir(): Option[Path] = {
    sys.env.get("HEXLESS_MAP").filter(_.nonEmpty).map(Paths.get(_).toAbsolutePath.normalize)
      .filter(Files.isDirectory(_))
      .orElse {
        val binDir = sys.props.get("hexless.binDir").map(Paths.get(_)).orElse(detectNativeBinDir())
        binDir.map(_.resolve("..").resolve("share").resolve("hexless").resolve("map").normalize)
          .filter(Files.isDirectory(_))
      }
      .orElse {
        val start = Paths.get("").toAbsolutePath
        Iterator.iterate(start)(_.getParent).takeWhile(_ != null)
          .map(_.resolve("jvm").resolve("target").resolve("map"))
          .find(Files.isDirectory(_))
      }
  }

  /** In a native image, the running executable's directory; on the JVM, None. Uses only reflection so
    * `org.graalvm.nativeimage.*` does not need to be on the JVM classpath. */
  private def detectNativeBinDir(): Option[Path] = {
    val inImage = try {
      val cls = Class.forName("org.graalvm.nativeimage.ImageInfo")
      cls.getMethod("inImageRuntimeCode").invoke(null).asInstanceOf[java.lang.Boolean].booleanValue()
    } catch { case _: Throwable => false }
    if (!inImage) return None

    val fromGraal = try {
      val cls = Class.forName("org.graalvm.nativeimage.ProcessProperties")
      Option(cls.getMethod("getExecutableName").invoke(null).asInstanceOf[String])
        .map(p => Paths.get(p).toAbsolutePath.getParent)
    } catch { case _: Throwable => None }

    fromGraal.orElse {
      // Linux fallback: /proc/self/exe is a symlink to the running binary.
      try {
        val exe = Paths.get("/proc/self/exe")
        if (Files.isSymbolicLink(exe)) Some(Files.readSymbolicLink(exe).toAbsolutePath.getParent)
        else None
      } catch { case _: Throwable => None }
    }
  }

  // ---- query implementations (match map/query.py line by line) --------------

  private final class NoMatch(msg: String) extends Exception(msg)

  private def need(g: G, pattern: String, what: String): Seq[String] = {
    val found = g.find(pattern)
    if (found.isEmpty) throw new NoMatch(s"no method matches $what '$pattern'")
    found
  }

  private def chain(parent: Map[String, Option[(String, Int, String)]], endInit: String): Seq[Hop] = {
    val hops = mutable.ArrayBuffer[Hop]()
    var end = endInit
    while (parent(end).isDefined) {
      val (m, line, rc) = parent(end).get
      hops += Hop(m, line, rc, end)
      end = m
    }
    hops.reverse.toSeq
  }

  private def printChain(g: G, out: Out, start: String, hops: Seq[Hop]): Unit = {
    out.println(s"${G.display(start)}  ${g.loc(start)}")
    for (h <- hops) {
      val tag = if (h.rc == "same") "" else s"   [${h.rc.toUpperCase} READER: state does not carry over]"
      out.println(s"  ${g.loc(h.caller, Some(h.line))} -> ${G.display(h.target)}$tag")
    }
  }

  private def cmdPath(g: G, out: Out, a: String, b: String, via: Option[String]): Unit = {
    val starts = need(g, a, "FROM")
    val ends = need(g, b, "TO").toSet
    val vias = via.map(v => need(g, v, "VIA"))

    val found = mutable.LinkedHashMap[(String, Seq[(String, Int, String)]), (String, Seq[Hop])]()
    def show(s: String, hops: Seq[Hop]): Unit = {
      val key = (s, hops.map(h => (h.caller, h.line, h.target)))
      if (!found.contains(key)) found(key) = (s, hops)
    }

    for (s <- starts) {
      if (g.edges.contains(s)) {
        val par = g.bfs(s)
        vias match {
          case Some(vs) =>
            for (v <- vs if par.contains(v)) {
              val par2 = g.bfs(v)
              for (e <- ends.toSeq.sortBy(G.display) if par2.contains(e)) {
                show(s, chain(par, v) ++ chain(par2, e))
              }
            }
          case None =>
            for (e <- ends.toSeq.sortBy(G.display) if par.contains(e) && e != s) {
              show(s, chain(par, e))
            }
        }
      }
    }

    if (found.nonEmpty) {
      // Python sorts by (len, [display(target) for each hop]); emulated with a stable comparator.
      val chainsSorted = found.values.toSeq.sortWith { case ((_, h1), (_, h2)) =>
        if (h1.length != h2.length) h1.length < h2.length
        else listLess(h1.map(h => G.display(h.target)), h2.map(h => G.display(h.target)))
      }
      val shown = chainsSorted.take(MAX)
      for ((s, hops) <- shown) { printChain(g, out, s, hops); out.println() }
      val more = if (chainsSorted.length > MAX) s" (${chainsSorted.length - MAX} more not shown: narrow the patterns)" else ""
      val n = math.min(chainsSorted.length, MAX)
      out.println(s"$n path(s), shortest first$more. Every hop passes the same")
      out.println("reader object, so the methods on a path share its state.")
      return
    }

    out.println("No path on the same reader.")
    for (s <- starts) {
      val par = g.bfs(s, sameOnly = false)
      for (e <- ends.toSeq.sortBy(G.display) if par.contains(e) && e != s) {
        out.println("A path that crosses to another reader (state does not carry over there):")
        printChain(g, out, s, chain(par, e))
        return
      }
    }
    out.println("No path at all in the map (it records only reader-related calls).")
  }

  private def listLess(a: Seq[String], b: Seq[String]): Boolean = {
    val n = math.min(a.length, b.length)
    var i = 0
    while (i < n) {
      val c = a(i).compareTo(b(i))
      if (c != 0) return c < 0
      i += 1
    }
    a.length < b.length
  }

  private def cmdReach(g: G, out: Out, a: String): Unit = {
    for (s <- need(g, a, "FROM") if g.edges.contains(s)) {
      val par = g.reachable(s)
      out.println(s"## On the reader of ${G.display(s)}  ${g.loc(s)}: ${par.size} methods")
      out.println()
      val ordered = par.keysIterator.toSeq.sortBy(m => (g.path(m), G.display(m)))
      for (m <- ordered) {
        val st = g.state.getOrElse(m, Seq.empty).map(x => s"${x._2} ${x._3}").distinct.sorted
        val tag = if (st.nonEmpty) s"  [state: ${st.mkString("; ")}]" else ""
        out.println(s"- ${G.display(m)}  ${g.loc(m)}$tag")
      }
      out.println()
    }
  }

  private def cmdCallers(g: G, out: Out, name: String): Unit = {
    val targets = need(g, name, "NAME").toSet
    val rows = mutable.ArrayBuffer[(String, Int, String)]()
    for ((m, es) <- g.edges; e <- es; t <- e.targets if targets.contains(t)) {
      val readerText = if (e.readerClass == "same" || e.readerClass == "bytes") s"[${e.readerClass}]"
                       else s"[${e.readerClass}: ${e.reader}]"
      val dispatchText = if (e.kind == "DISPATCH") " (dispatch)" else ""
      rows += ((g.path(m), e.line,
        s"${g.loc(m, Some(e.line))} ${G.display(m)} -> ${G.display(t)} $readerText$dispatchText"))
    }
    if (rows.isEmpty) out.println("No callers in the map.")
    // Match Python's `sorted(rows)`: full (path, line, text) tuple. Text is ASCII, so
    // Scala's String.compareTo (code-unit order) agrees with Python's code-point order.
    else for ((_, _, text) <- rows.sortBy(r => (r._1, r._2, r._3))) out.println(text)
  }

  private def cmdState(g: G, out: Out, label: String): Unit = {
    val rx = new Regex(label)
    for ((m, sites) <- g.state.toSeq.sortBy { case (mid, _) => g.path(mid) };
         (line, lab, op) <- sites.toSet.toSeq.sortBy((t: (Int, String, String)) => (t._1, t._2, t._3))
         if rx.findFirstIn(lab).isDefined) {
      out.println(s"${g.loc(m, Some(line))} ${G.display(m)}: $lab $op")
    }
  }

  private final case class Hop(caller: String, line: Int, rc: String, target: String)

  /** Prints a line, and when `--text` was given, appends the text of any `path:line` the line cites. */
  private final class Out(g: G, withText: Boolean) {
    private val Cite = """([^\s()]+\.scala):(\d+)""".r
    def println(): Unit = Console.out.println()
    def println(line: String): Unit = {
      Console.out.println(line)
      if (withText) for (m <- Cite.findAllMatchIn(line)) {
        val p = m.group(1); val ln = m.group(2).toInt
        g.lineText.get((p, ln)) match {
          case Some(t) if t.nonEmpty => Console.out.println(s"    $t")
          case _ =>
        }
      }
    }
  }
}

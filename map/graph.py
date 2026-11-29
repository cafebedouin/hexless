"""Load the jvmmap TSVs (methods.tsv, events.tsv) into a reader-flow graph.

Shared by render.py (writes the map's markdown) and query.py (answers questions).
Scala compiles one source method into several JVM methods: a bridge, a static
forwarder, an `$adapted` lambda wrapper. Those wrappers have exactly one edge, so
they are folded into their target here, and everything else shows source methods.
"""

import csv
import os
import re
from collections import defaultdict, deque

GRAPH_KINDS = ("CALL", "DISPATCH", "LAMBDA")

# Where the parse of each top-level structure starts (method id prefixes).
ENTRIES = [
    ("transaction", "org/ergoplatform/ErgoLikeTransactionSerializer$.parse(Lsigma/serialization/SigmaByteReader;)"),
    ("box", "org/ergoplatform/ErgoBox$sigmaSerializer$.parse(Lsigma/serialization/SigmaByteReader;)"),
    ("box candidate", "org/ergoplatform/ErgoBoxCandidate$serializer$.parse(Lsigma/serialization/SigmaByteReader;)"),
    ("ErgoTree", "sigma/serialization/ErgoTreeSerializer.deserializeErgoTree("),
    ("value", "sigma/serialization/ValueSerializer$.deserialize("),
    ("data", "sigma/serialization/DataSerializer$.deserialize("),
    ("header", "org/ergoplatform/ErgoHeader$sigmaSerializer$.parse(Lsigma/serialization/SigmaByteReader;)"),
]

_PRIM = {"B": "byte", "C": "char", "D": "double", "F": "float", "I": "int",
         "J": "long", "S": "short", "Z": "boolean", "V": "void"}


def _params(desc):
    """Simple type names of a JVM method descriptor's parameters."""
    out, i, args = [], 0, desc[1:desc.index(")")]
    while i < len(args):
        dims = 0
        while args[i] == "[":
            dims += 1
            i += 1
        if args[i] == "L":
            j = args.index(";", i)
            name = args[i + 1:j].rsplit("/", 1)[-1].replace("$", ".").strip(".")
            i = j + 1
        else:
            name = _PRIM[args[i]]
            i += 1
        out.append(name + "[]" * dims)
    return out


def split_id(mid):
    owner_name, desc = mid.split("(", 1)
    owner, name = owner_name.rsplit(".", 1)
    return owner, name, "(" + desc


def display(mid):
    """A readable name: ErgoBox.sigmaSerializer.parse(SigmaByteReader)."""
    owner, name, desc = split_id(mid)
    cls = owner.rsplit("/", 1)[-1].replace("$$", "$").strip("$").replace("$", ".")
    m = re.match(r"\$anonfun\$(.+?)\$(\d+)(\$adapted)?$", name)
    if m:
        name = f"{m.group(1)}.lambda{m.group(2)}"
    return f"{cls}.{name}({', '.join(_params(desc))})"


class Graph:
    def __init__(self, outdir, srcroot):
        self.srcroot = srcroot
        self.methods = {}
        with open(os.path.join(outdir, "methods.tsv"), newline="") as f:
            for row in csv.DictReader(f, delimiter="\t"):
                self.methods[row["id"]] = row
        self.events = []
        with open(os.path.join(outdir, "events.tsv"), newline="") as f:
            for row in csv.DictReader(f, delimiter="\t"):
                row["line"] = int(row["line"] or 0)
                self.events.append(row)
        self._index_sources()

        raw_edges = defaultdict(list)
        self.state = defaultdict(list)       # method -> [(line, label, op)]
        self.reads = defaultdict(int)        # method -> number of byte-read sites
        self.newreader = defaultdict(list)   # method -> [(line, what)]
        for e in self.events:
            k = e["kind"]
            if k in GRAPH_KINDS:
                raw_edges[e["caller"]].append(e)
            elif k == "STATE":
                self.state[e["caller"]].append((e["line"], e["target"], e["detail"]))
            elif k == "READ":
                self.reads[e["caller"]] += 1
            elif k == "NEWREADER":
                self.newreader[e["caller"]].append((e["line"], e["target"]))

        # Fold wrappers: a method with one edge and nothing else of its own.
        self.alias = {}
        for mid, es in raw_edges.items():
            m = self.methods.get(mid, {})
            _, name, _ = split_id(mid)
            wrapper = ("bridge" in m.get("flags", "") or name.endswith("$adapted")
                       or m.get("line_first", "0") in ("0", ""))
            forwarder = m.get("line_first", "0") in ("0", "")  # no source line: compiler-made
            if (wrapper and len(es) == 1 and es[0]["kind"] != "DISPATCH"
                    and not self.state.get(mid) and (forwarder or not self.newreader.get(mid))):
                self.alias[mid] = es[0]["target"].split(",")[0]

        # Edges between source methods: (line, kind, [targets], reader class, raw reader, callee)
        self.edges = defaultdict(list)
        for mid, es in raw_edges.items():
            if mid in self.alias:
                continue
            for e in es:
                targets = []
                for t in e["target"].split(","):
                    t = self.resolve(t)
                    if t not in targets:
                        targets.append(t)
                self.edges[mid].append((e["line"], e["kind"], targets,
                                        reader_class(e["reader"]), e["reader"], e["detail"]))
        for mid in self.edges:
            self.edges[mid].sort(key=lambda x: x[0])

    def resolve(self, mid):
        seen = set()
        while mid in self.alias and mid not in seen:
            seen.add(mid)
            mid = self.alias[mid]
        return mid

    # ---- source locations -------------------------------------------------------
    def _index_sources(self):
        self.by_suffix, self.by_base = defaultdict(list), defaultdict(list)
        for dirpath, dirnames, filenames in os.walk(self.srcroot):
            dirnames[:] = [d for d in dirnames if d not in (".git", "test", "target", "js")]
            for fn in filenames:
                if fn.endswith(".scala"):
                    rel = os.path.relpath(os.path.join(dirpath, fn), self.srcroot)
                    self.by_base[fn].append(rel)
                    if "/src/main/scala/" in rel:
                        self.by_suffix[rel.split("/src/main/scala/", 1)[1]].append(rel)

    def path(self, mid):
        """Repository-relative source file of a method, '' when unknown."""
        src = self.methods.get(mid, {}).get("source", "")
        if not src:
            return ""
        cands = self.by_suffix.get(src) or self.by_base.get(src.rsplit("/", 1)[-1], [])
        if not cands:
            return src
        cands = sorted(cands, key=lambda p: (0 if "/shared/" in p else 1 if "/jvm/" in p else 2, p))
        return cands[0]

    def loc(self, mid, line=None):
        p = self.path(mid)
        if line is None:
            line = int(self.methods.get(mid, {}).get("line_first", "0") or 0)
        return f"{p}:{line}" if p else "(outside the jar)"

    # ---- traversal ----------------------------------------------------------------
    def same_reader_children(self, mid):
        for line, kind, targets, rc, _raw, _callee in self.edges.get(mid, []):
            if rc == "same":
                for t in targets:
                    yield line, kind, t

    def reachable(self, start):
        """Every method reached from start on start's own reader, with one parent each."""
        parent = {start: None}
        q = deque([start])
        while q:
            m = q.popleft()
            for line, _kind, t in self.same_reader_children(m):
                if t not in parent:
                    parent[t] = (m, line)
                    q.append(t)
        return parent

    def entry_ids(self):
        out = []
        for label, prefix in ENTRIES:
            for mid in sorted(self.methods):
                if mid.startswith(prefix) and mid not in self.alias and self.edges.get(mid):
                    out.append((label, mid))
        return out

    def find(self, pattern):
        """Methods whose display name or id matches pattern (regex, case-sensitive)."""
        rx = re.compile(pattern)
        names = set(self.edges) | {t for es in self.edges.values() for e in es for t in e[2]} | set(self.state)
        return sorted(m for m in names if m not in self.alias and (rx.search(display(m)) or rx.search(m)))


def reader_class(raw):
    """same | new | bytes | other, from the extractor's reader column."""
    parts = set(raw.split("|")) if raw else set()
    if "same" in parts:
        return "same"
    if "new" in parts:
        return "new"
    if raw in ("", "none"):
        return "bytes"
    return "other"

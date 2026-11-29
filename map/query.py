"""Ask the JVM reader-flow map (sigma-state 6.0.7) a question.

  python3 query.py path FROM TO [--via VIA]   chain of same-reader calls from FROM to TO
  python3 query.py reach FROM                 every method on FROM's reader, with its state
  python3 query.py callers NAME               who calls NAME, at which line, with which reader
  python3 query.py state LABEL                every site touching reader state LABEL

FROM/TO/NAME/VIA/LABEL are regular expressions matched against names such as
ErgoBox.sigmaSerializer.parse(SigmaByteReader) (and against raw JVM ids).
MAP and SRC can be overridden with the environment variables JVMMAP and JVMSRC.
"""

import os
import re
import sys
from collections import deque

sys.dont_write_bytecode = True
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from graph import Graph, display  # noqa: E402

MAP = os.environ.get("JVMMAP", "/DATA/llm/reference/jvmmap-6.0.7")
SRC = os.environ.get("JVMSRC", "/DATA/llm/reference/sigmastate-v6.0.7")
MAX = 12


def bfs(g, start, same_only=True):
    parent = {start: None}
    q = deque([start])
    while q:
        m = q.popleft()
        for line, kind, targets, rc, raw, callee in g.edges.get(m, []):
            if same_only and rc != "same":
                continue
            for t in targets:
                if t not in parent:
                    parent[t] = (m, line, rc)
                    q.append(t)
    return parent


def chain(parent, end):
    hops = []
    while parent[end] is not None:
        m, line, rc = parent[end]
        hops.append((m, line, rc, end))
        end = m
    return list(reversed(hops))


def print_chain(g, start, hops):
    print(f"{display(start)}  {g.loc(start)}")
    for m, line, rc, t in hops:
        tag = "" if rc == "same" else f"   [{rc.upper()} READER: state does not carry over]"
        print(f"  {g.loc(m, line)} -> {display(t)}{tag}")


def need(g, pattern, what):
    found = g.find(pattern)
    if not found:
        sys.exit(f"no method matches {what} {pattern!r}")
    return found


def cmd_path(g, a, b, via=None):
    starts, ends = need(g, a, "FROM"), set(need(g, b, "TO"))
    vias = need(g, via, "VIA") if via else None
    found = {}

    def show(s, hops):
        found.setdefault((s, tuple((m, line, t) for m, line, _rc, t in hops)), (s, hops))

    for s in starts:
        if not g.edges.get(s):
            continue
        par = bfs(g, s)
        if vias:
            for v in vias:
                if v not in par:
                    continue
                par2 = bfs(g, v)
                for e in sorted(ends, key=display):
                    if e in par2:
                        show(s, chain(par, v) + chain(par2, e))
        else:
            for e in sorted(ends, key=display):
                if e in par and e != s:
                    show(s, chain(par, e))
    if found:
        chains = sorted(found.values(), key=lambda c: (len(c[1]), [display(h[3]) for h in c[1]]))
        for s, hops in chains[:MAX]:
            print_chain(g, s, hops)
            print()
        more = f" ({len(chains) - MAX} more not shown: narrow the patterns)" if len(chains) > MAX else ""
        print(f"{min(len(chains), MAX)} path(s), shortest first{more}. Every hop passes the same")
        print("reader object, so the methods on a path share its state.")
        return
    print("No path on the same reader.")
    for s in starts:
        par = bfs(g, s, same_only=False)
        for e in sorted(ends, key=display):
            if e in par and e != s:
                print("A path that crosses to another reader (state does not carry over there):")
                print_chain(g, s, chain(par, e))
                return
    print("No path at all in the map (it records only reader-related calls).")


def cmd_reach(g, a):
    for s in need(g, a, "FROM"):
        if not g.edges.get(s):
            continue
        par = bfs(g, s)
        print(f"## On the reader of {display(s)}  {g.loc(s)}: {len(par)} methods\n")
        for m in sorted(par, key=lambda m: (g.path(m), display(m))):
            st = sorted({f"{lab} {op}" for _l, lab, op in g.state.get(m, [])})
            print(f"- {display(m)}  {g.loc(m)}" + (f"  [state: {'; '.join(st)}]" if st else ""))
        print()


def cmd_callers(g, name):
    targets = set(need(g, name, "NAME"))
    rows = []
    for m, es in g.edges.items():
        for line, kind, ts, rc, raw, callee in es:
            for t in ts:
                if t in targets:
                    rows.append((g.path(m), line, f"{g.loc(m, line)} {display(m)} -> {display(t)} "
                                 f"[{rc}{'' if rc in ('same', 'bytes') else ': ' + raw}]"
                                 + (" (dispatch)" if kind == "DISPATCH" else "")))
    for _p, _l, text in sorted(rows):
        print(text)
    if not rows:
        print("No callers in the map.")


def cmd_state(g, label):
    rx = re.compile(label)
    for m, sites in sorted(g.state.items(), key=lambda x: g.path(x[0])):
        for line, lab, op in sorted(set(sites)):
            if rx.search(lab):
                print(f"{g.loc(m, line)} {display(m)}: {lab} {op}")


def main(argv):
    if len(argv) < 2 or argv[0] in ("-h", "--help"):
        sys.exit(__doc__)
    g = Graph(MAP, SRC)
    cmd, args = argv[0], argv[1:]
    via = None
    if "--via" in args:
        i = args.index("--via")
        via = args[i + 1]
        args = args[:i] + args[i + 2:]
    if cmd == "path" and len(args) == 2:
        cmd_path(g, args[0], args[1], via)
    elif cmd == "reach" and len(args) == 1:
        cmd_reach(g, args[0])
    elif cmd == "callers" and len(args) == 1:
        cmd_callers(g, args[0])
    elif cmd == "state" and len(args) == 1:
        cmd_state(g, args[0])
    else:
        sys.exit(__doc__)


if __name__ == "__main__":
    main(sys.argv[1:])

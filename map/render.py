"""Render the jvmmap TSVs into the map's markdown files.

python3 render.py <map-dir> <sigmastate-source-root>    (build.sh runs it)
"""

import os
import sys
from collections import defaultdict

sys.dont_write_bytecode = True
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from graph import Graph, display  # noqa: E402

READER_TEXT = {"same": "same reader", "new": "NEW reader: state starts empty",
               "bytes": "callee makes its own reader from bytes", "other": "reader from elsewhere"}


def main(outdir, srcroot):
    g = Graph(outdir, srcroot)
    entries = g.entry_ids()
    reach = {mid: g.reachable(mid) for _, mid in entries}
    reached_from = defaultdict(list)
    for label, mid in entries:
        for m in reach[mid]:
            reached_from[m].append(label)

    files = {
        "flow.md": flow(g, entries),
        "edges.md": edges(g),
        "state.md": state(g, reached_from),
        "readers.md": readers(g),
        "dispatch.md": dispatch(g),
    }
    for name, text in files.items():
        with open(os.path.join(outdir, name), "w") as f:
            f.write(text)
    with open(os.path.join(outdir, "README.md"), "w") as f:
        f.write(readme(g, entries, {k: v.count("\n") for k, v in files.items()}))


def flow(g, entries):
    out = ["# Reader flow from each entry point", "",
           "Each tree follows one reader: a child is called with the SAME reader object as its",
           "parent, so it shares the parent's reader state (valDefTypeStore, constantStore,",
           "level, ...). `@N` is the call's line in the parent's file. A method is expanded",
           "the first time it appears; later it shows `^ expanded above`. Legend:",
           "- `. state X op @N`: reads or writes reader state X at line N",
           "- `=> @N X`: X gets a NEW reader or makes its own; its state starts empty",
           "- `? @N X`: X gets a reader that is not this method's own (a field, a call result)",
           "- `~ recursion`: the method is already on the path above", ""]
    expanded = set()

    def emit(mid, depth, via, stack):
        ind = "  " * depth
        label = f"{via}{display(mid)}  {g.loc(mid)}"
        if mid in stack:
            out.append(f"{ind}- {label}  ~ recursion")
            return
        if mid in expanded:
            out.append(f"{ind}- {label}  ^ expanded above")
            return
        expanded.add(mid)
        out.append(f"{ind}- {label}")
        ind2 = "  " * (depth + 1)
        for line, lab, op in sorted(set(g.state.get(mid, []))):
            out.append(f"{ind2}. state {lab} {op} @{line}")
        for line, what in sorted(set(g.newreader.get(mid, []))):
            out.append(f"{ind2}. creates a new reader @{line}")
        grouped = {}  # one row per distinct call, its lines joined: @150,153,156
        for line, kind, targets, rc, raw, callee in g.edges.get(mid, []):
            key = (kind, tuple(targets), rc, raw, callee)
            grouped.setdefault(key, []).append(line)
        for (kind, targets, rc, raw, callee), lines in grouped.items():
            line = ",".join(str(n) for n in sorted(set(lines)))
            if rc != "same":
                mark = "=>" if rc in ("new", "bytes") else "?"
                for t in targets[:3]:
                    out.append(f"{ind2}{mark} @{line} {display(t)}: {READER_TEXT[rc]}")
                if len(targets) > 3:
                    out.append(f"{ind2}{mark} @{line} ... and {len(targets) - 3} more targets (dispatch.md)")
                continue
            if kind == "DISPATCH":
                out.append(f"{ind2}- @{line} dispatch {display(callee)}: {len(targets)} implementations")
                leaves = [t for t in targets if not g.edges.get(t) and not g.state.get(t) and t not in expanded]
                if leaves:
                    out.append(f"{ind2}  - no nested parse or state: "
                               + ", ".join(sorted(display(t).split("(")[0] for t in leaves)))
                for t in targets:
                    if t not in leaves:
                        emit(t, depth + 2, "", stack | {mid})
            else:
                for t in targets:
                    emit(t, depth + 1, f"@{line} ", stack | {mid})

    for label, mid in entries:
        out += ["", f"## {label}: {display(mid)}", ""]
        emit(mid, 0, "", frozenset())
    return "\n".join(out) + "\n"


def edges(g):
    out = ["# Calls that hand on a reader, by file and line", "",
           "Every call, lambda and dispatch that receives a reader (or reaches a method that",
           "makes its own), at its call site. `[same reader]` means the callee works on the",
           "caller's own reader object and shares its state. grep this file by method or",
           "file name.", ""]
    rows = []
    for mid, es in g.edges.items():
        for line, kind, targets, rc, raw, callee in es:
            if kind == "DISPATCH":
                what = f"dispatch {display(callee)}: {len(targets)} implementations (dispatch.md)"
            elif kind == "LAMBDA":
                what = f"lambda {display(targets[0])}"
            else:
                what = display(targets[0])
            note = READER_TEXT[rc] + ("" if rc in ("same", "bytes") else f" ({raw})")
            rows.append((g.path(mid), line, f"- {g.loc(mid, line)} {display(mid)} -> {what} [{note}]"))
    cur = None
    for path, line, text in sorted(rows):
        if path != cur:
            out += ["", f"## {path}", ""]
            cur = path
        out.append(text)
    return "\n".join(out) + "\n"


def state(g, reached_from):
    out = ["# Reader state: every read and write", "",
           "Per piece of state, every site that touches it. `reached on:` lists the entry points",
           "(flow.md) whose own reader reaches the site through same-reader calls only: a",
           "site reached on `transaction` shares that state across the whole transaction.",
           "For the stores (valDefTypeStore, constantStore) the reader accessor and the",
           "store's own method are separate rows: `read` gets the store, `apply`/`update`/",
           "`get`/`put` use it.", ""]
    by_label = defaultdict(list)
    for mid, sites in g.state.items():
        for line, lab, op in set(sites):
            by_label[lab].append((g.path(mid), line, mid, op))
    for lab in sorted(by_label):
        out += ["", f"## {lab}", ""]
        for path, line, mid, op in sorted(by_label[lab]):
            m = g.methods.get(mid, {})
            if m.get("reader_params", "").startswith("[0") and "static" not in m.get("flags", ""):
                r = "a member of the reader itself"
            else:
                r = ", ".join(sorted(set(reached_from.get(mid, [])))) or "none of the entries"
            out.append(f"- {g.loc(mid, line)} {display(mid)} {op}  (reached on: {r})")
    return "\n".join(out) + "\n"


def readers(g):
    out = ["# Where readers are created: state starts empty", "",
           "A new reader has its own valDefTypeStore, constantStore and level. Anything",
           "parsed on it shares nothing with the reader of the caller.", "",
           "## Creation sites", ""]
    for mid, sites in sorted(g.newreader.items(), key=lambda x: g.path(x[0])):
        if mid in g.alias:
            continue  # a compiler-made forwarder; its target is listed
        for line, what in sorted(set(sites)):
            out.append(f"- {g.loc(mid, line)} {display(mid)}: {what.replace('new ', 'new ', 1)}")
    out += ["", "## Calls that hand over a new reader, or bytes to a method that makes one", ""]
    rows = []
    for mid, es in g.edges.items():
        for line, kind, targets, rc, raw, callee in es:
            if rc in ("new", "bytes"):
                rows.append(f"- {g.loc(mid, line)} {display(mid)} -> {display(targets[0])}"
                            f" [{READER_TEXT[rc]}]")
    out += sorted(rows)
    return "\n".join(out) + "\n"


def dispatch(g):
    out = ["# Dispatch: one call site, many implementations", "",
           "A call through a serializer table (by opcode, by type) can reach any of these.",
           "The list is every non-abstract override in the jar (class hierarchy analysis), so",
           "it can include implementations a given opcode never selects.", ""]
    for mid, es in sorted(g.edges.items(), key=lambda x: g.path(x[0])):
        for line, kind, targets, rc, raw, callee in es:
            if kind != "DISPATCH":
                continue
            out += ["", f"## {g.loc(mid, line)} {display(mid)} -> {display(callee)}",
                    f"reader: {READER_TEXT[rc]}", ""]
            for t in sorted(targets, key=display):
                out.append(f"- {display(t)}  {g.loc(t)}")
    return "\n".join(out) + "\n"


def readme(g, entries, sizes):
    ent = "\n".join(f"- {label}: `{display(mid)}`  {g.loc(mid)}" for label, mid in entries)
    size = "\n".join(f"- `{k}` ({v} lines)" for k, v in sizes.items())
    return f"""# JVM reader-flow map: sigma-state 6.0.7

Generated from the bytecode of the sigma-state 6.0.7 jar the JVM probe runs (the
oracle SANTA blesses against), by `/DATA/llm/agents/tools/jvmmap/build.sh`. Source
paths are relative to `/DATA/llm/reference/sigmastate-v6.0.7/`; line numbers come
from the bytecode and match that source.

## What it answers
A JVM parse threads one reader object (`SigmaByteReader`) through many serializers, and
state lives on that reader: `valDefTypeStore` (ValDef types by id), `constantStore`,
`level` (depth), `positionLimit`, and more. Two things parsed on the same reader share
that state; a new reader starts empty. This map says, for every call, which reader the
callee gets, so "does X share Y's state?" is a lookup instead of a guess.

It answers WHERE to look. The source line it points to is the evidence: open it and
cite it. A path the map shows is possible in the code; whether some input takes it is
for the probe or a SANTA vector to show.

## Files
{size}
- `methods.tsv`, `events.tsv`: the raw extract (formats below)

## How to ask it
- Does method X run on transaction T's reader?
  `python3 /DATA/llm/agents/tools/jvmmap/query.py path 'ErgoLikeTransactionSerializer.parse' 'X'`
  prints the chain of calls, each with its file:line, or says there is none.
  Add `--via 'DataSerializer'` to force the path through a method.
- Everything on one reader: `query.py reach 'ErgoLikeTransactionSerializer.parse'`
- Who calls X, with which reader: `query.py callers 'X'`
- Who touches a piece of state: `query.py state valDefTypeStore`
- Or grep: `edges.md` (one line per call site), `state.md` (one line per state access).
Patterns are regular expressions matched against names like
`ErgoBox.sigmaSerializer.parse(SigmaByteReader)`.

## Entry points (flow.md)
{ent}

## The node side (ergo 6.0.8, not in the jar; read from source by hand)
In `/DATA/llm/reference/ergo-v6.0.8/`:
- `ergo-core/src/main/scala/org/ergoplatform/modifiers/mempool/ErgoTransaction.scala:538-542`:
  `ErgoTransactionSerializer.parse(r)` wraps the incoming reader in a NEW
  `SigmaByteReader(r, new ConstantStore(), resolvePlaceholdersToConstants = false)` and
  calls `ErgoLikeTransactionSerializer.parse` on it: every transaction gets fresh reader
  state, while the byte position continues in the underlying reader.
- `ergo-core/src/main/scala/org/ergoplatform/modifiers/history/BlockTransactions.scala:186-201`:
  each transaction of a block section is parsed with `ErgoTransactionSerializer.parse(r)`,
  inside `VersionContext.withVersions(...)` for blocks from version 6.0 on.
So reader state is per transaction, never shared between transactions of a block.

## Limits
- Static analysis. A dispatch (a serializer looked up by opcode or type) lists every
  override in the jar; one opcode selects one of them.
- Calls through a Scala function value are seen where the lambda is created (`LAMBDA`
  rows), not where it is applied.
- Only reader-related calls are recorded; a call that passes no reader and reaches no
  reader-creating method is not in the map.
- sigma-state only: the node side above is by hand.

## Raw formats
`events.tsv`: `caller  line  kind  target  reader  detail`. kind is CALL, DISPATCH (target:
comma-separated implementations), LAMBDA, STATE (target: state name, detail: op), READ
(byte reads, target: method), NEWREADER. reader is `same` (the caller's own reader
parameter, or `this` in a reader class), `new` (created in the caller), `none` (no reader
passed), or `other:...` (with where it came from); several are joined by `|`.
`methods.tsv`: one row per method the events mention, with source file and line range.
"""


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2])

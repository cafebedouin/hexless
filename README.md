# hexless

Build, read and compare Ergo bytes through the reference implementation, so agents never touch hex.

Language models, frontier ones included, get bytes wrong. VLQ and ZigZag make every offset
depend on every number before it, so one slip shifts everything after it. A hand-built tree
or transaction then tests something other than its name, and a hand-traced one burns
thousands of tokens before it goes wrong. hexless gives an agent, or a person, one command
for each of those jobs. Every byte it makes comes from the reference implementation's own
objects and serializers (sigma-state, the JVM).

Who it is for: anyone building on Ergo, and their agents, who need to make the strings their code
uses and read the strings their code produced; and reviewers of ports of the reference (sigma-rust,
ergots, others), who need to know what the reference does along a code path.

hexless adds no Ergo logic of its own: it builds nothing by hand, takes no private key and makes no
network call.

## The tools

Each command prints its own usage with `-h`. Construction commands print only the result on the
first line, so they pipe; `-` reads standard input (once per command); `--show` adds the breakdown
after it. Errors go to stderr. Exit codes: 0 success, 1 the reference rejects the input or a value
fails, 2 a bad command line.

| Command | What it does |
|---|---|
| `hexless compile '<ergoscript>'` | ErgoScript to an ErgoTree's hex with the reference's compiler (`--address` for its address, `--segregate`, `--env name=<hex>`). |
| `hexless value '<expression>'` | An expression to a constant's hex, type then data, as a register or context variable holds it. `value -d <hex>` decodes. |
| `hexless box --value N --tree <hex> ...` | A box from flags (tokens, registers `--r4`..`--r9`, `--tx-id` for a full box) or from the reference's JSON. `hexless box <hex>` reads one, with byte ranges. |
| `hexless tx --input <box id> --output <box hex> ...` | A transaction's bytes from inputs, data inputs and outputs, or from the reference's JSON. `hexless tx <hex>` reads one: every element with its byte range, the registers and nested boxes included, then the transaction and box ids. |
| `hexless tree <hex>` | An ErgoTree spelled out: header flags, size, each constant with its range, type and value, the root as an indented tree, and the reference's verdict. |
| `hexless address <address or tree hex>` | An address to its tree, network and kind, or a tree to its address. |
| `hexless bytes <cmd>` | One field at a time: `len`, `slice`, `vlq`, `zz`, `enc`, `hash`, `diff` (where two byte strings first differ), `walk` (read fields in order). |
| `hexless eval <tree hex>` | Runs a tree in a SELF-only context and prints its value and cost; `eval --tx` runs one input's script in the context of its transaction, as the reference does when validating it. |
| `hexless map path\|reach\|callers\|state` | Which reference methods run on the same reader, and so share its state, with the `file:line` of every call, read from the reference's bytecode. |
| `hexless-scala -e '<scala>'` | Optional, JVM only: Scala run against the reference, for shapes no other command makes (a deliberately broken tree). |

A value is always a constant's hex, whether it goes to `--r4`, `--var`, `--env` or an input's
extension; `hexless value` makes it from an expression:

```
$ hexless value 'Coll(1, 2, 3)'
1003020406
$ hexless box --value 1000000 --tree 0008d3 --r4 "$(hexless value 'Coll(1, 2, 3)')"
```

The 6.0.7 compiler has no UTF-8 text conversion. Text as a `Coll[Byte]` goes through Base64:

```
$ hexless value "fromBase64(\"$(printf '%s' hello | base64)\")"
0e0568656c6c6f
```

The full reference, with a worked example for every command, is the skill:
[skills/hexless/SKILL.md](skills/hexless/SKILL.md).

## Install

No release has been published yet. Once there is one, it will work like this: a GitHub release
carries a tarball per platform (Linux x86_64, Linux arm64, macOS arm64) holding `bin/hexless`, a
native binary that needs no Java, and `share/hexless/map/`, the data `hexless map` reads. Unpack
it and put `bin` on your `PATH`. `hexless-scala` is a separate download (`hexless-scala.jar` and
`bin/hexless-scala`) and needs Java 17 or later.

## Build from source

What works today. You need Java 17 or later and [sbt](https://www.scala-sbt.org).

```
git clone https://github.com/mwaddip/hexless && cd hexless
bin/hexless -h
```

`bin/hexless` runs on the JVM and builds itself with sbt the first time (and when the sources
change), so it takes about a second per call. `bin/hexless-scala` works the same way.

The native binary needs GraalVM 21: `native/trace.sh` records the reflection the golden cases
use, then `native/build.sh` writes `native/out/hexless` (see the scripts' headers).

`hexless map` needs its map data. A release tarball has it; from source, build it with
`bin/hexless-map-build <sigma-state checkout at the matching tag>`. hexless looks for it in
`$HEXLESS_MAP`, then `<binary dir>/../share/hexless/map`, then `jvm/target/map`.

hexless is built against sigma-state 6.0.7. To build against a local checkout instead (nothing is
downloaded for sigma-state), set `HEXLESS_SIGMA_SRC`:

```
HEXLESS_SIGMA_SRC=~/src/sigmastate-interpreter bin/hexless -h
```

The checkout is published locally under a distinct `-local-<sha>` version, once per commit.

`tests/doc-examples.sh` runs every example in this README and in the skill against `bin/hexless`.

## For your agent

Paste this into your `AGENTS.md`, `CLAUDE.md` or equivalent, and install the skill
(`skills/hexless`) for the full command reference:

```markdown
## Bytes: never by eye
Never read, count, decode or write Ergo bytes in your head or by hand. VLQ and ZigZag make
every offset depend on every earlier number, and hand-built hex tests something other than
what you meant. Use hexless:
- to make bytes: `hexless compile` (a tree), `hexless value` (a constant or register value),
  `hexless box`, `hexless tx`, `hexless address`
- to see what bytes hold: `hexless tx <hex>`, `hexless box <hex>`, `hexless tree <hex>`,
  `hexless value -d <hex>`, `hexless bytes walk ...`
- to run a contract: `hexless eval <tree hex>`, or `hexless eval --tx` against a transaction
- to learn what the reference does along a code path: `hexless map ...`
If you catch yourself manually constructing a transaction, tree or box, stop and build it.
```

## Known issues and TODO

This first version passed a review after each piece of work, but not yet a review of the whole codebase.
Known gaps, smallest first:

- `--activated`, `--tree`, `--version` and `--height` are not range-checked: an out-of-range value wraps
  or passes through (`compile --version -1` writes a bogus header and exits 0). It should be a usage
  error (exit 2).
- `address --tree` and `box --tree` take a tree, while other commands use `--tree N` for the tree version;
  the skill does not make the difference clear.
- A few errors still show the reference's raw exception text (a `compile` script that is not a SigmaProp,
  a function nested in a tuple in `value`), and some golden cases pin long reference messages that will
  change with a sigma-state version bump.
- `value` has no direct way from UTF-8 text to bytes (the 6.0.7 compiler has none): go through
  `fromBase64`.
- A repeated `--var` or `--reg` silently keeps the last one; `tx --bytes` and `--no-context` are ignored
  when building.
- `eval --tx` always runs with empty `CONTEXT.headers`; taking headers as input is not supported yet.
- `map` reports "unknown subcommand" for a wrong argument count.
- `tests/doc-examples.sh` checks exit codes only, not outputs; it has no `pipefail` and skips indented
  or multi-line examples.
- The native build's reflection list (`native/reflect-extra.json`, about 900 entries) is broad;
  narrowing it would shrink the binary.

## License

MIT, see [LICENSE](LICENSE).

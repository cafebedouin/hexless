# Known issues

Found in review and not fixed yet. A pull request that fixes an item removes it from this list in the
same pull request.

## Command line and errors

- `--activated`, `--tree`, `--version` and `--height` are not range-checked: an out-of-range value wraps
  through `.toByte` or passes through (`compile --version -1` writes a bogus header and exits 0;
  `--activated 300` becomes 44). It should be a usage error (exit 2); one shared check in `Cli.Args`
  would cover every command.
- `address --tree` and `box --tree` take a tree, while other commands use `--tree N` for the tree version.
- A repeated `--var` or `--reg` silently keeps the last one.
- `tx --bytes` and `--no-context` are accepted but ignored when building.
- `value -d` with `--show` silently ignores `--show`, and `-d` is detected anywhere in the arguments.
- An address with a valid checksum but an unknown network prefix gets the generic "neither an address
  nor hex" usage error.
- `map` reports "unknown subcommand" for a wrong argument count, and its stderr prefix differs from the
  original Python tool's.
- `Cli.readText` followed by `Cli.readHex` re-reads a file whose content starts with `@` or is `-`; an
  invalid path (`InvalidPathException`) is not a usage error.
- `hexless-scala`'s `-h` check also fires when `-h` is the value of `-e`.

## Error messages

- Some errors still show the reference's raw exception text: a `compile` script that is not a SigmaProp
  (`requirement failed: ... SInt$ ... Height$(163)`), a function nested in a tuple or collection in
  `value` (a `MatchError`).
- `Cli.compilerText` relies on the reference's `" in env Map("` wording to cut the environment dump, and
  `Address` removes the reference's `" with args ..."` text with a regex.
- Truncation detection: an `ArrayIndexOutOfBoundsException` counts as truncation only when its length
  equals the input's (`Cli.ranOut`), so a table of exactly that length would be misread; a bare
  `IndexOutOfBoundsException` from the reader shows the raw error instead of the offset line.
- `box <hex> --json` read failures give no stop offset.

## Values and evaluation

- `value` has no direct way from UTF-8 text to bytes (the 6.0.7 compiler has none): go through
  `fromBase64`.
- `eval --tx` always runs with empty `CONTEXT.headers`; taking headers as input is not supported yet.
- `eval` builds `Eval.proposition(tree)` twice per run.
- `ProveDHTuple` prints with `g`/`h`/`u`/`v` labels.

## Tests

- Several golden cases pin long reference messages or JDK exception strings (`tree-not-sigmaprop`,
  `eval-version-above`, `box-truncated`, `tx-ext-not-constant`, `address-not-sigmaprop`): a sigma-state or
  JDK change will break them.
- Untested: `value -d -` with empty stdin; the truncation message for `eval --var`/`--reg`; a SigmaProp or
  function expression in `value`; malformed extension hex in `tx` (exit 2). The stdin-twice and wrong-box
  cases check exit codes only. Skipped map cases (no map data) show as passed.
- `tests/doc-examples.sh` checks exit codes only, not outputs; it has no `pipefail` and skips indented or
  multi-line examples. The `map state` example and the `tx` recipe in the docs show no output.
- No automated test runs `bin/hexless-scala` or the assembled jar.

## Build and release

- `native/reflect-extra.json` (about 900 `sigma.compiler`, `sigma.data` and `sigma.kiama` entries) is broad;
  narrowing it would shrink the 82 MB binary.
- `Pretty` reads case-class field names with `getDeclaredFields`, whose order the JDK does not specify
  (HotSpot and GraalVM keep declaration order, and the golden tests on both would catch a change).
- `native/graalvm.sh`'s PATH branch does not check the Java version. `release.yml` runs sbt on GraalVM 21,
  while `ci.yml` uses 17, and on x86 it runs `sbt assembly` before the trace.
- `native/ast-fields.sh`: under `set -e`, a `grep` with no match aborts before the script's own message.
- `hexless-scala` assembly: `assemblyJarName` is redundant next to `assemblyOutputPath`, and the "first"
  merge strategy keeps `INDEX.LIST`.
- A packaged `hexless-scala` used with `HEXLESS_SIGMA_SRC` needs a writable `jvm/target` for its cache.
- The macOS arm64 build was checked only by a dry run of its flags before the first release run.

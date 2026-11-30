---
name: hexless
description: Build and read Ergo byte strings with the reference implementation (sigma-state) instead of by hand. Use whenever you need to make or read an ErgoTree, a constant or register value, a box, a transaction or an address; compile ErgoScript to a tree; decode a register or context-extension value; read VLQ or ZigZag numbers or find where two byte strings differ; run a contract against a transaction; or ask which reference methods share a reader. Also use whenever you catch yourself manually constructing, counting or decoding Ergo hex in your head, which is the moment to run a command instead.
---

# hexless

Small command-line tools for Ergo's byte strings. Every byte they print comes from the reference
implementation's own objects and serializers (sigma-state 6.0.7); hexless never assembles bytes
itself, takes no private key and makes no network call. Never write, count or decode Ergo hex by
hand: VLQ and ZigZag make every offset depend on every earlier number.

`hexless -h` lists the commands; `hexless <command> -h` prints that command's usage. In the
examples below, `$ ` is the prompt and the lines after a command are what it prints.

## Rules that apply everywhere

- **A value is a constant's hex** (type, then data), as `hexless value` prints it. A register or
  extension value built by `box --r4`..`--r9` or an input's `var=hex` may also be another node
  the reference's parsers accept there, such as a tuple, since the reference's box and extension parsers read one
  with `getValue`; `eval`'s `--reg`/`--var` and `--env` take a constant only. `hexless value` is the one converter from
  an expression to a constant's hex; `value -d` reads either back. As a register or extension value (`--r4`..`--r9`, `--reg`, `--var`, an input's
  `var=hex`), an Option, Header or UnsignedBigInt, also inside a collection or tuple, is refused
  (rule 1019), as the reference's box and extension parsers refuse it.
- **Construction commands print only the result on the first line**, so they pipe and compose in
  `$(...)`. `-` reads standard input, once per command. `--show` adds the breakdown (what the
  matching read command prints) after the first line.
- **Exit codes:** 0 success; 1 the reference rejects the input or a value fails (an error on
  stderr); 2 a bad command line (usage on stderr).
- **Text as `Coll[Byte]`:** the 6.0.7 compiler has no UTF-8 conversion. Write the text's Base64 into
  `fromBase64("...")`:

```
$ hexless value "fromBase64(\"$(printf '%s' hello | base64)\")"
0e0568656c6c6f
```

- Offsets and ranges are 0-based byte offsets, `[start,end)`.
- `--activated N` and `--tree N` set the activated script version and the tree version (default 3
  and 3, a version-4 block) where they matter. `--testnet` selects testnet addresses.

## compile: ErgoScript to a tree

```
hexless compile <script | @file | -> [--version N] [--segregate] [--env name=<hex>]... [--address] [--testnet] [--show]
```

The script must have type SigmaProp. `--segregate` moves constants into the constants table.
`--env name=hex` binds `name` to a constant. `--address` prints the address instead.

```
$ hexless compile 'sigmaProp(HEIGHT > 100)'
0b06d191a304c801
$ hexless compile 'sigmaProp(HEIGHT > 100)' --segregate
1b090104c801d191a37300
$ hexless compile 'sigmaProp(HEIGHT > limit)' --env limit=$(hexless value 100)
0b06d191a304c801
$ hexless compile 'sigmaProp(HEIGHT > 100)' --address
Fheqh9Rbub97jvUFL
$ hexless compile 'sigmaProp(HEIGHT >'   # exit 1
```

## value: an expression to a constant, and back

```
hexless value <expression> [--activated N] [--tree N] [--show]
hexless value -d <value hex | @file | ->
```

The expression is ErgoScript with no context: `Coll(1, 2, 3)`, `(1, true)`, `1L`,
`fromBase16("0a0b")`, `fromBase58(...)`, `fromBase64(...)`. Anything that is not already a
constant is evaluated in a SELF-only context. `-d` prints `<value> : <type>`; bytes after the
constant are an error (exit 1).

```
$ hexless value 'Coll(1, 2, 3)'
1003020406
$ hexless value 'Coll(1, 2, 3)' --show
1003020406
Coll(1, 2, 3) : Coll[Int]
$ hexless value '(1, true)'
40010201
$ hexless value -d 0e0568656c6c6f
Coll[Byte](68656c6c6f) : Coll[Byte]
$ hexless value 'foo +'   # exit 1
```

## address: an address and its tree

```
hexless address <address | tree hex | @file | -> [--testnet] [--address | --tree] [--activated N]
```

An address prints its tree's hex, the network, the kind (P2PK, P2SH, P2S) and, for P2PK, the
public key. A tree prints its address (`--testnet` for the testnet one). The argument is taken as
an address when it has a valid checksum; `--address` or `--tree` forces a reading. A tree that is
no address (its root is not a SigmaProp) or has trailing bytes is exit 1; a broken address or hex
is exit 2.

```
$ hexless address 9fSgJ7BmUxBQJ454prQDQ7fQMBkXPLaAmDnimgTtjym6FYPHjAV
0008cd0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798
network mainnet
kind P2PK
public key 0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798
$ hexless address 0008cd0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798 --testnet
3WwXpssaZwcNzaGMv3AgxBdTPJQBt5gCmqBsg3DykQ39bYdhJBsN
$ hexless address 0008cd0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798 --address   # exit 2
```

## tree: an ErgoTree spelled out

```
hexless tree <hex | @file> [--activated N]
```

The header flags, the size, each segregated constant with its range, type and value, and the root
as an indented tree; then the reference's verdict twice, lenient and as a box's tree (the root must
be a SigmaProp).

```
$ hexless tree 1b090104c801d191a37300
tree 11 bytes, read under activated version 3; ranges are [start,end) byte offsets
[0,1)        header 0x1b: version 3, size bit set, constant segregation
[1,2)        size 9: the constants and the root take bytes [2,11)
[2,3)        constants: 1
[3,6)        constant 0: 100 : Int
[6,11)       root:
               BoolToSigmaProp
                 value: GT
                   left: Height
                   right: ConstantPlaceholder id=0 tpe=Int
lenient (no root-type check): parsed, root type SigmaProp
as a box's tree (the root must be a SigmaProp): parsed, root type SigmaProp
```

## box: build one, or read one

```
hexless box --value N --tree <hex | @file | -> [--height H] [--token <id>:<amount>]... [--r4 <hex>]... [--r9 <hex>]
            [--tx-id <hex> [--index N]] [--id | --json] [--show]
hexless box --from-json <file | -> [--id | --json] [--show]
hexless box <hex | @file | -> [--json]
```

Without `--tx-id` it builds a candidate (what a transaction output is); with `--tx-id` a full box
(the transaction id and output index follow), and `--id` then prints its box id. A token id is 32
bytes of hex. Registers must be contiguous from R4 (R5 without R4 is exit 1). Reading prints each
field with its byte range, the registers decoded, and the box id of a full box; `--json` prints the
reference's JSON, which `--from-json` takes back. A box hex and the building flags cannot be mixed
(exit 2).

```
$ hexless box --value 1000000 --tree 0008d3 --height 1
c0843d0008d3010000
$ hexless box --value 1000000 --tree 0008d3 --r4 $(hexless value 'fromBase64("aGVsbG8=")')
c0843d0008d30000010e0568656c6c6f
$ hexless box c0843d0008d30000010e0568656c6c6f
candidate 16 bytes, read under activated 3, tree 3; ranges are [start,end) byte offsets
[0,3)        value 1000000
[3,6)        tree 0008d3
[6,7)        creation height 0
[7,8)        tokens: 0
[8,9)        registers: 1
[9,16)       R4: Coll[Byte](68656c6c6f) : Coll[Byte]
the reference parses it as a candidate
$ hexless box c0843d0008d3010000 --json
{"value":1000000,"ergoTree":"0008d3","assets":[],"creationHeight":1,"additionalRegisters":{}}
$ hexless box c0843d0008d3010000 --json | hexless box --from-json -
c0843d0008d3010000
```

## tx: build one, or read one

```
hexless tx <hex | @file | -> [--activated N] [--tree N] [--no-context] [--bytes] [--json]
hexless tx --input <box id>[,<var id>=<hex>]... [--data-input <box id>]... --output <box hex | @file | ->...
           [--id | --json] [--show] [--activated N] [--tree N]
hexless tx --from-json <file | -> [--id | --json] [--show] [--activated N] [--tree N]
```

Building prints the transaction's bytes with empty proofs (the bytes to sign). `--input` takes
a box id and optional context-extension values `var=hex` (var 0..127, hex a constant);
`--output` takes a box's hex from `hexless box` (a candidate, or a full box turned back into its
candidate), `@file`, or `-`. The reference's writer builds the token table and the indexes. `--id`
prints the transaction id, `--json` the reference's JSON, `--from-json` builds from that JSON.
Reading prints every element with its byte range: inputs, data inputs, the token table, each
output with tokens and registers, then the transaction id, each output's box id, and whether the
reference writes the same bytes back. `--bytes` adds each element's hex.

```
$ hexless tx --input 1111111111111111111111111111111111111111111111111111111111111111,1=0402 --output c0843d0008d3010000 --show
0111111111111111111111111111111111111111111111111111111111111111110001010402000001c0843d0008d3010000
tx 50 bytes, under activated 3, tree 3; ranges are [start,end) byte offsets
[0,1)        inputs: 1
[1,38)       input 0: box 1111111111111111111111111111111111111111111111111111111111111111, proof 0 bytes, extension 1 value(s)
               var 1: 1 : Int
[38,39)      data inputs: 0
[39,40)      token table: 0
[40,41)      outputs: 1
[41,50)      output 0: value 1000000, creation height 1, 0 token(s), 0 register(s)
               tree [44,47) 0008d3
the reference parses it
tx id: 5c6104bd674259a60e0c4965cea935ecca34de21719a1a1a0f50ff9bbbd7db39
output 0 box id: 9af07fed2671165591893739f4479af82309e9564daefa225d20eea6a168fb25
written back: the same bytes
$ hexless tx --input 1111111111111111111111111111111111111111111111111111111111111111 --output c0843d0008d3010000 --id
21389c6db5272c54c81d3aae6af2f7cf26201ae2a950be67d3a4e393be65f899
$ hexless tx --input 1111111111111111111111111111111111111111111111111111111111111111 --output c0843d0008d3010000 --json | hexless tx --from-json -
0111111111111111111111111111111111111111111111111111111111111111110000000001c0843d0008d3010000
$ hexless tx 0111111111111111111111111111111111111111111111111111111111111111110000000001c0843d0008d3010000 --bytes
```

## bytes: one field at a time

```
hexless bytes len <hex>
hexless bytes slice <hex> <start> [<end>]
hexless bytes vlq <hex> [--at N]          hexless bytes zz <hex> [--at N]
hexless bytes enc <number> [--zz]
hexless bytes hash <hex>
hexless bytes diff <hex-a> <hex-b> [--tx] [--activated N --tree N]
hexless bytes walk <hex> [--at N] [--activated N --tree N] <field>...
```

`vlq` and `zz` read one unsigned VLQ or signed ZigZag VLQ number at an offset and name the next
offset; `enc` writes one. `hash` prints blake2b256 (a box id is the blake2b256 of the box) and
sha256. `diff` prints where two strings first differ (exit 1 when they do; `--tx` also names the
element of transaction a holding that byte). `walk` reads fields in order and prints each with its
range. Fields: `u8 bool vlq zz uint ushort bytes:<n> tree stype const value rest` (`const` is a
constant as a register value is written; `value` is what the reference's `getValue` reads, a
constant or an expression). Any hex argument may be `@file`.

```
$ hexless bytes enc 1000000
1000000 as VLQ: c0843d (3 byte(s))
$ hexless bytes enc -5 --zz
-5 as ZigZag VLQ: 09 (1 byte(s))
$ hexless bytes vlq c0843d
[0,3)      VLQ = 1000000 (3 byte(s): c0843d; fits getUInt and getULong, not getUShort)
           the next field starts at 3
$ hexless bytes zz 0a
[0,1)      ZigZag VLQ = 5 (1 byte(s): 0a; fits an Int (getInt))
           the next field starts at 1
$ hexless bytes len c0843d0008d3010000
9
$ hexless bytes slice c0843d0008d3010000 3 6
[3,6)      3 bytes: 0008d3
$ hexless bytes hash c0843d0008d3010000
blake2b256: 47172d099bb7abefc2354c81e95a6e3a2e50d698dea5583e0d575f5f23496515
sha256:     dd68caf36c2589f02191466f7f78a320440d51715b700a25311bf57306540c56
(of 9 bytes)
$ hexless bytes walk c0843d0008d3010000 vlq tree u8 u8 u8
[0,3)      vlq       VLQ = 1000000: c0843d
[3,6)      tree      ErgoTree (header 0x00: version 0, no size bit, no constant segregation): 0008d3
[6,7)      u8        u8 = 1: 01
[7,8)      u8        u8 = 0: 00
[8,9)      u8        u8 = 0: 00
$ hexless bytes diff 0102030405 0102930405   # exit 1
first difference at byte 2 (lengths 5 and 5; 1 of the 3 overlapping bytes from there differ)
  a: 0102|030405
  b: 0102|930405
  ('|' marks byte 2; the context starts at byte 0)
```

(The output of the `diff` example follows its command line; the comment `# exit 1` is part of
the convention in `tests/doc-examples.sh`, not of the command.)

## eval: run a tree

```
hexless eval <tree hex | @file> [--var N=<hex>]... [--reg R<n>=<hex>]... [--height H] [--activated N]
hexless eval --tx <hex | json | @file | -> --boxes <box>... [--data-boxes <box>...] [--input N] [--height H]
             [--timestamp T] [--miner-pk <hex>] [--block-version V] [--activated N]
```

First form: the tree's expression in a context holding only SELF (value 1000000, creation height
0, no tokens, registers from `--reg`, context variables from `--var`, HEIGHT from `--height`,
default 0); prints `value: <data> : <type>` and `cost:`. Bytes after the tree are an error (exit 1).

Second form: input N's script (default 0) in the context of the transaction that spends it, as
the reference builds it when validating that input. `--boxes` gives the boxes the inputs spend,
one per input in input order, as full boxes (hex or JSON: a candidate has no id and is refused),
and each id must equal its input's box id (else exit 2); `--data-boxes` the same for data inputs.
It holds no keys, so the result is the reduced proposition: `TrueProp`, `FalseProp`, or what still
needs a signature, such as `ProveDlog(<pk>)`, then `cost:`. A script that fails prints
`error: ...` and exits 1. Only one of `--tx` and `--boxes` may read stdin.

```
$ hexless eval 1b0501040a7300
value: 5 : Int
cost: 0
$ hexless eval 0b06d191a304c801 --height 101
value: SigmaProp(TrueProp) : SigmaProp
cost: 6
$ hexless eval 0b06d191a304c801 --height 100
value: SigmaProp(FalseProp) : SigmaProp
cost: 6
$ hexless eval $(hexless compile 'sigmaProp(SELF.R4[Int].get > 5)') --reg R4=$(hexless value 7)
value: SigmaProp(TrueProp) : SigmaProp
cost: 11
$ hexless eval $(hexless compile 'sigmaProp(getVar[Int](1).get > 5)') --var 1=$(hexless value 7)
value: SigmaProp(TrueProp) : SigmaProp
cost: 6
$ hexless eval --tx 010023a96c1a8b5e4f97205122a04af4e89b3d4892209f6c4884bb492cdfb120020000000001c0843d0008d3010000 --boxes c0843d0b06d191a304c801010000111111111111111111111111111111111111111111111111111111111111111100 --height 101
reduces to: TrueProp
cost: 6
```

## map: which reference methods share a reader

```
hexless map path FROM TO [--via VIA] [--text]
hexless map reach FROM [--text]
hexless map callers NAME [--text]
hexless map state LABEL [--text]
```

For people reviewing a port. The map comes from the reference's bytecode; it says which methods
run on the same `SigmaByteReader` and so share its state. FROM, TO, NAME, VIA and LABEL are
case-sensitive regexes against names like `ErgoBox.sigmaSerializer.parse(SigmaByteReader)`. `path`
lists every chain of same-reader calls from FROM to TO, shortest first (at most 12), `--via`
requiring a hop through VIA; `reach` every method reached from FROM, with its state access;
`callers` who calls NAME, at which `path:line`; `state` every site touching a reader-state LABEL
(for example `valDefTypeStore`). `--text` prints each cited source line's text. The map data is
found at `$HEXLESS_MAP`, else `<binary dir>/../share/hexless/map` (the release tarball), else
`jvm/target/map` (built from source with `bin/hexless-map-build <sigma-state checkout at the
matching tag>`).

```
$ hexless map callers 'ValDefSerializer'
data/shared/src/main/scala/sigma/serialization/SigmaSerializer.scala:82 SigmaSerializer.fromBytes(byte[]) -> ValDefSerializer.parse(SigmaByteReader) [new: new] (dispatch)
data/shared/src/main/scala/sigma/serialization/ValueSerializer.scala:407 ValueSerializer.deserialize(SigmaByteReader) -> ValDefSerializer.parse(SigmaByteReader) [same] (dispatch)
$ hexless map state valDefTypeStore
```

## hexless-scala: shapes no other command makes

```
hexless-scala [--activated N] [--tree N] (-e '<scala>' | <file.scala> | -)
```

A JVM-only extra (needs Java 17 or later; a release ships it as `hexless-scala.jar` and
`bin/hexless-scala`). It compiles the Scala against the reference, runs it under the given versions
and prints the value of its last expression with its exact bytes. The kit: `tree`, `rawTree`,
`compile`, `compileExpr`, `const`, `candidate`, `box`, `input`, `dataInput`, `tx`, `parseTx`,
`parseBox`, `parseTree`, `parseConst`, `parseValue`, `hex`, `toHex`, `label`, `blake2b256`, `show`.
Use it for things the commands above refuse to make, such as a deliberately broken tree. The text
below is not run by `tests/doc-examples.sh`.

```
hexless-scala -e 'tree(ValUse(1, SSigmaProp), version = 0)'
ErgoTree
  hex            007201
  length         3 bytes
  header         0x00 = version 0, size bit 0, constant segregation 0
  constants      0
  root           ValUse(1,SSigmaProp)
  root type      SSigmaProp
```

## Recipes

**A P2PK address from a public key.** `compile` of a bare SigmaProp constant gives the P2PK tree:

```
$ hexless compile 'pk' --env pk=$(hexless value 'proveDlog(decodePoint(fromBase16("0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798")))') --address
9fSgJ7BmUxBQJ454prQDQ7fQMBkXPLaAmDnimgTtjym6FYPHjAV
```

**A box with a register.** The register value is a constant's hex from `value`:

```
$ hexless box --value 1000000 --tree 0008d3 --height 1 --r4 $(hexless value 'fromBase64("aGVsbG8=")')
c0843d0008d30100010e0568656c6c6f
```

**A transaction from two outputs.** Build each output, then name them (one `--output -` may read
stdin). The token table and indexes come from the reference:

```
$ hexless tx --input 1111111111111111111111111111111111111111111111111111111111111111 --output $(hexless box --value 1000000 --tree 0008d3 --height 1) --output $(hexless box --value 2000000 --tree 0008d3 --height 1 --token 2222222222222222222222222222222222222222222222222222222222222222:5) --show
```

**Checking a contract against a transaction.** Build the spent box as a full box (`--tx-id`), take
its id with `--id`, spend it in a transaction, and run input 0 at a height. Here the contract is
`sigmaProp(HEIGHT > 100)`, whose tree is `0b06d191a304c801`:

```
$ hexless eval --tx "$(hexless tx --input "$(hexless box --value 1000000 --tree 0b06d191a304c801 --tx-id 1111111111111111111111111111111111111111111111111111111111111111 --id)" --output "$(hexless box --value 900000 --tree 0008d3 --height 101)")" --boxes "$(hexless box --value 1000000 --tree 0b06d191a304c801 --tx-id 1111111111111111111111111111111111111111111111111111111111111111)" --height 101
reduces to: TrueProp
cost: 6
```

The same with `--height 100` reduces to `FalseProp` (exit 0: the contract is evaluated, not
violated). `hexless tx ... --json | hexless eval --tx - --boxes <box hex>` takes the transaction as
JSON from a pipe.

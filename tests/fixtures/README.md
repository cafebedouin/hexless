# Fixtures

Public chain data, one hex string per file (a trailing newline is fine: hexless ignores whitespace).

| file | network | transaction id | height |
|---|---|---|---|
| `testnet-tx-e215efc1.hex` | testnet | `e215efc10aecd03933cf1c967d65a653f618bbac49c1e13c926bcc382c59df50` | 402554 |
| `testnet-tx-dd949174.hex` | testnet | `dd94917407f419ed02971b7c4b1a882030e638992eaf433aabaa380d5bb33409` | 402604 |

Each is the transaction's serialized bytes as a node returns them; the transaction id is the blake2b256 of the
transaction with its proofs and extensions left out, and `hexless tx` prints it for comparison.

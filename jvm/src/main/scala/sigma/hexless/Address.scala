package sigma.hexless

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Paths}

import org.ergoplatform.{ErgoAddress, ErgoAddressEncoder, P2PKAddress, Pay2SAddress, Pay2SHAddress}
import sigma.VersionContext
import sigma.ast.ErgoTree
import sigma.serialization.{ErgoTreeSerializer, SigmaSerializer}

/** `hexless address`: an ErgoTree to its address and an address to its tree, mainnet or testnet, through the reference's
  * `ErgoAddressEncoder`. */
object Address extends Main.Command {
  val usage: String =
    """usage: hexless address <address | tree hex | @file | -> [--testnet] [--address | --tree] [--activated N]
      |  An address prints its tree's hex, then `network <mainnet|testnet>`, `kind <P2PK|P2SH|P2S>` and, for P2PK,
      |  `public key <hex>`. A tree prints its address. The argument is an address when it decodes with a valid
      |  checksum under either network; otherwise it must be tree hex. --address and --tree force a reading.
      |  --testnet   the network of the address made from a tree (default mainnet); an address carries its own
      |  --activated N   the activated script version the tree is read under (default 3)
      |  A tree is parsed by the reference's deserializer first; bytes after it, or a tree that is no address
      |  (a root that is not a SigmaProp), are an error (exit 1). A broken address or hex is a usage error (exit 2).""".stripMargin

  private def encoder(testnet: Boolean): ErgoAddressEncoder = if (testnet) ErgoAddressEncoder.Testnet else ErgoAddressEncoder.Mainnet

  /** The address of a tree, in Base58, as the reference encodes it. */
  def encode(tree: ErgoTree, testnet: Boolean): String = {
    val enc = encoder(testnet)
    enc.toString(enc.fromProposition(tree).get)
  }

  /** An address and its network prefix, when `s` decodes with a valid checksum under mainnet or testnet. */
  def decode(s: String): Option[(ErgoAddress, Byte)] =
    Seq(ErgoAddressEncoder.Mainnet, ErgoAddressEncoder.Testnet).iterator
      .flatMap(e => e.fromString(s).toOption.map(a => (a, e.networkPrefix))).toStream.headOption

  /** The argument's text: itself, the contents of `@file`, or stdin for `-`; whitespace is dropped. */
  private def text(arg: String): String = {
    val raw =
      if (arg == "-") Cli.readStdin()
      else if (arg.startsWith("@")) new String(Files.readAllBytes(Paths.get(arg.drop(1))), StandardCharsets.UTF_8)
      else arg
    raw.replaceAll("\\s", "")
  }

  private def isHex(s: String): Boolean = {
    val h = s.toLowerCase
    (if (h.startsWith("0x")) h.drop(2) else h).matches("([0-9a-f]{2})*")
  }

  private def fromAddress(a: ErgoAddress, prefix: Byte): Unit = {
    println(Cli.hex(a.script.bytes))
    println(s"network ${if (prefix == ErgoAddressEncoder.TestnetNetworkPrefix) "testnet" else "mainnet"}")
    a match {
      case p: P2PKAddress  => println("kind P2PK"); println(s"public key ${Cli.hex(p.pubkeyBytes)}")
      case _: Pay2SHAddress => println("kind P2SH")
      case _: Pay2SAddress  => println("kind P2S")
    }
  }

  private def fromTree(hexArg: String, testnet: Boolean, activated: Int): Unit = VersionContext.withVersions(activated.toByte, activated.toByte) {
    val bytes = Cli.readHex(hexArg, "the tree hex")
    val r = SigmaSerializer.startReader(bytes)
    def truncated(t: Throwable): Boolean = Iterator.iterate(t)(_.getCause).takeWhile(_ != null).exists {
      case _: java.nio.BufferUnderflowException | _: IndexOutOfBoundsException => true
      case c => Option(c.getMessage).exists(_.contains("Not enough bytes in the buffer"))
    }
    val tree = try ErgoTreeSerializer.DefaultSerializer.deserializeErgoTree(r, SigmaSerializer.MaxPropositionSize, true) catch {
      case t: Throwable if truncated(t) =>
        throw new IllegalArgumentException(s"the tree is truncated: the bytes end early, reading stopped at byte ${r.position} of ${bytes.length}")
    }
    val used = tree.bytes.length
    if (used != bytes.length)
      throw new IllegalArgumentException(s"${bytes.length - used} byte(s) left after the tree (it ends at byte $used of ${bytes.length})")
    tree.root.left.foreach { u =>
      throw new IllegalArgumentException(s"the tree has no address, the reference keeps it unparsed: ${Cli.errText(u.error).replaceAll(" with args .*?(?= <- |$)", "")}")
    }
    println(encode(tree, testnet))
  }

  def run(args: Seq[String]): Int = {
    val a = new Cli.Args(args, Set("--activated"))
    a.unknownFlags(Set("--testnet", "--address", "--tree"))
    if (a.positionals.size != 1) Cli.usage("one address or tree hex expected")
    if (a.flag("--address") && a.flag("--tree")) Cli.usage("--address and --tree exclude each other")
    val arg = a.positionals.head
    val activated = a.int("--activated", 3)
    try {
      val s = text(arg)
      if (s.isEmpty) Cli.usage("missing the address or tree hex")
      if (a.flag("--tree")) fromTree(s, a.flag("--testnet"), activated)
      else decode(s) match {
        case Some((addr, prefix)) => fromAddress(addr, prefix)
        case None if a.flag("--address") => Cli.usage("not an address: Base58 with a valid checksum under mainnet or testnet expected")
        case None if !isHex(s) => Cli.usage("neither an address with a valid checksum nor an even-length hex string")
        case None => fromTree(s, a.flag("--testnet"), activated)
      }
      0
    } catch {
      case t: Cli.UsageError => throw t
      case e: IllegalArgumentException => Console.err.println(s"hexless address: ${e.getMessage}"); 1
      case t: Throwable if !t.isInstanceOf[VirtualMachineError] => Console.err.println(s"hexless address: ${Cli.errText(t)}"); 1
    }
  }
}

package sigma.hexless

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets

class CliSuite extends munit.FunSuite {
  private val ab = Array[Byte](0x0a, 0x0b)

  test("readHex accepts a 0x prefix and upper case") {
    assertEquals(Cli.readHex("0x0A0b").toSeq, ab.toSeq)
  }

  test("readHex ignores whitespace and a trailing newline") {
    assertEquals(Cli.readHex(" 0a\n0b ").toSeq, ab.toSeq)
  }

  test("readHex rejects odd length") {
    intercept[Cli.UsageError](Cli.readHex("abc"))
  }

  test("readHex rejects non-hex characters") {
    intercept[Cli.UsageError](Cli.readHex("zz"))
  }

  test("readHex(-) reads stdin") {
    val in = new ByteArrayInputStream("0008d3\n".getBytes(StandardCharsets.UTF_8))
    val got = Console.withIn(in)(Cli.readHex("-"))
    assertEquals(got.toSeq, Seq[Byte](0x00, 0x08, 0xd3.toByte))
  }
}

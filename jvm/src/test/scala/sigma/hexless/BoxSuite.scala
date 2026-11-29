package sigma.hexless

class BoxSuite extends munit.FunSuite {
  private val z = "00" * 32

  test("parse: the full box first, then the candidate") {
    assert(Box.parse(Cli.readHex("c0843d0008d3010000")).isLeft)
    assert(Box.parse(Cli.readHex("c0843d0008d3010000" + z + "00")).isRight)
  }

  test("parse: every byte must be used") {
    val e = intercept[IllegalArgumentException](Box.parse(Cli.readHex("c0843d0008d3010000" + z + "0000")))
    assert(e.getMessage.contains("neither a box nor a candidate"), e.getMessage)
    intercept[IllegalArgumentException](Box.parse(Cli.readHex("c0843d0008d30100")))
  }

  test("read: the fields with their ranges") {
    val els = Box.read(Cli.readHex("c0843d0008d3010000"))
    assertEquals(els.map(e => (e.start, e.end)), Seq((0, 3), (3, 6), (6, 7), (7, 8), (8, 9)))
  }
}

package sigma.hexless

import io.circe.{Decoder, Encoder}
import io.circe.parser.{decode => circeDecode}

import org.ergoplatform.{ErgoBox, ErgoBoxCandidate, ErgoLikeTransaction, UnsignedErgoLikeTransaction}
import org.ergoplatform.sdk.JsonCodecs

/** The reference's JSON for boxes and transactions: sigma-state's `org.ergoplatform.sdk.JsonCodecs` (circe),
  * printed compact on one line. */
object Json extends JsonCodecs {
  /** The JSON text is malformed, or is not a box or transaction in the reference's JSON (a bad command line, not a
    * refusal by the reference's byte code). */
  final class BadJson(msg: String) extends Exception(msg)

  private def print[T](x: T, e: Encoder[T]): String = e(x).noSpaces

  private def parse[T](s: String, d: Decoder[T]): Either[String, T] =
    circeDecode[T](s)(d).left.map(_.getMessage)

  def box(b: ErgoBox): String = print(b, ergoBoxEncoder)
  def candidate(c: ErgoBoxCandidate): String = print(c, ergoBoxCandidateEncoder)
  def tx(t: ErgoLikeTransaction): String = print(t, ergoLikeTransactionEncoder)

  /** A box (the JSON has `transactionId` and `index`) or else a candidate. */
  def parseBox(s: String): Either[ErgoBoxCandidate, ErgoBox] =
    parse(s, ergoBoxDecoder) match {
      case Right(b) => Right(b)
      case Left(_) =>
        parse(s, ergoBoxCandidateDecoder) match {
          case Right(c)  => Left(c)
          case Left(err) => throw new BadJson(s"not a box in the reference's JSON: $err")
        }
    }

  /** A signed transaction (inputs with `spendingProof`) or else an unsigned one. */
  def parseTx(s: String): Either[UnsignedErgoLikeTransaction, ErgoLikeTransaction] =
    parse(s, ergoLikeTransactionDecoder) match {
      case Right(t) => Right(t)
      case Left(_) =>
        parse(s, unsignedErgoLikeTransactionDecoder) match {
          case Right(u)  => Left(u)
          case Left(err) => throw new BadJson(s"not a transaction in the reference's JSON: $err")
        }
    }
}

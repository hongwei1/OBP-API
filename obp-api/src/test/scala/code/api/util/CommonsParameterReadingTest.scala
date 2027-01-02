package code.api.util

import com.openbankproject.commons.model.{BankAccountBalanceTraitCommons, ChallengeCommons}
import com.openbankproject.commons.util.JsonAliases
import org.json4s.{jvalue2extractable, MappingException}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * A class of obp-commons, as a bank's answer or a request body gives it, is read parameter by parameter as json4s
 * reads the parameters of any other class.
 */
class CommonsParameterReadingTest extends AnyFlatSpec with Matchers {

  private def balance(lastChange: String) = JsonAliases.parse(
    s"""{"bankId": {"value": "b"}, "accountId": {"value": "a"}, "balanceId": {"value": "c"},
       | "balanceType": "closing", "balanceAmount": "10.5", "referenceDate": "today"$lastChange}""".stripMargin)
    .extract[BankAccountBalanceTraitCommons](CustomJsonFormats.nullTolerateFormats, implicitly[Manifest[BankAccountBalanceTraitCommons]])

  private def challenge(attemptCounter: String, id: String = "\"challengeId\": \"c\",") = JsonAliases.parse(
    s"""{$id "transactionRequestId": "t", "expectedAnswer": "a", "expectedUserId": "u", "salt": "s",
       | "successful": true, "challengeType": "x"$attemptCounter}""".stripMargin)
    .extract[ChallengeCommons](CustomJsonFormats.nullTolerateFormats, implicitly[Manifest[ChallengeCommons]])

  "An optional parameter with a value that cannot be read" should "be empty and leave the rest as it is" in {
    for (date <- List("2026-01-02T03:04:05.678Z", "2026-01-02", "")) {
      val read = balance(s""", "lastChangeDateTime": "$date"""")

      read.lastChangeDateTime shouldBe None
      read.referenceDate shouldBe Some("today")
      read.balanceAmount shouldBe BigDecimal("10.5")
    }
    balance(""", "lastChangeDateTime": "2026-01-02T03:04:05Z"""").lastChangeDateTime shouldBe defined
    balance("").lastChangeDateTime shouldBe None
  }

  "A parameter with a default value" should "take it where the value is missing or null" in {
    challenge("").attemptCounter shouldBe 0
    challenge(""", "attemptCounter": null""").attemptCounter shouldBe 0
    challenge(""", "attemptCounter": 2""").attemptCounter shouldBe 2
  }

  "A required parameter" should "still have to be there in a request body" in {
    // The formats of a request body, which unlike those of a bank's answer supply nothing for a missing value.
    val body = JsonAliases.parse("""{"challengeType": "x"}""")

    val refused = the[MappingException] thrownBy
      body.extract[ChallengeCommons](CustomJsonFormats.formats, implicitly[Manifest[ChallengeCommons]])
    refused.getMessage should startWith("No usable value for challengeId")
  }

  "Any value of a parameter" should "be read as json4s reads it for a class it builds itself" in {
    // A class outside obp-commons, which json4s builds without the deserializer of OBP.
    val values = List("", "null", "2", "\"2\"", "\"two\"", "2.5", "true", "[]", "{}", "[1]")
    for (value <- values) {
      val field = if (value.isEmpty) "" else s""", "attemptCounter": $value"""
      val counted = JsonAliases.parse(s"""{"challengeId": "c"$field}""")
      def outcome(read: => Int) = try Right(read) catch { case e: MappingException => Left(e.getMessage) }

      withClue(s"attemptCounter $value: ") {
        outcome(challenge(field).attemptCounter) shouldBe
          outcome(counted.extract[CountedChallenge](CustomJsonFormats.nullTolerateFormats,
            implicitly[Manifest[CountedChallenge]]).attemptCounter)
      }
    }
  }
}

case class CountedChallenge(challengeId: String, attemptCounter: Int = 0)

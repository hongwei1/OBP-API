package code.api.util

import com.openbankproject.commons.model.{BankCommons, BankId}
import org.json4s.{Extraction, JObject}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class CommonsProductFieldOrderTest extends AnyFlatSpec with Matchers {

  // Stored code and adapters read these as text, so the order is part of what they receive.
  "a class of obp-commons" should "be written with its fields in declaration order" in {
    val bank = BankCommons(BankId("b"), "short", "full", "logo", "site", "OBP", "addr", "bic", "nid")

    Extraction.decompose(bank)(CustomJsonFormats.formats) match {
      case JObject(fields) => fields.map(_._1.replace("_", "").toLowerCase) should equal(
        bank.productElementNames.map(_.toLowerCase).toList)
      case other => fail(s"not an object: $other")
    }
  }
}

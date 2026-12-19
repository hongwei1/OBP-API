package com.tesobe.obpservicekit

import com.openbankproject.commons.dto.{InBoundGetTaxResidence, InBoundTrait, OutBoundGetTaxResidence}
import com.openbankproject.commons.model.{ErrorMessage, OutboundAdapterCallContext, TaxResidenceCommons}
import com.openbankproject.commons.util.JsonSerializers
import org.json4s._
import org.json4s.native.JsonMethods.parse
import org.json4s.native.Serialization.write
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class ConnectorHandlerSpec extends AnyFlatSpec with Matchers {
  private implicit val formats: org.json4s.Formats = JsonSerializers.nullTolerateFormats

  private object Handler extends ConnectorHandler("test-service") {
    override protected def calls: Map[String, JValue => InBoundTrait[_]] = Map(
      "obp_get_tax_residence" -> { json =>
        val request = json.extract[OutBoundGetTaxResidence]
        InBoundGetTaxResidence(inbound(request.outboundAdapterCallContext), okStatus,
          List(TaxResidenceCommons(request.customerId, "t-1", "DE", "123")))
      },
      "obp_fails" -> (_ => throw new IllegalStateException("the table is gone")),
      "obp_refuses" -> (_ => throw new Refused(400, "OBP-30663: Another customer already has this id."))
    )
  }

  private val request = write(OutBoundGetTaxResidence(OutboundAdapterCallContext(correlationId = "corr-1"), "customer-1"))

  "A connector call" should "be answered with the InBound message OBP-API expects" in {
    val answer = parse(Handler.handle("obp_get_tax_residence", request)).extract[InBoundGetTaxResidence]
    answer.inboundAdapterCallContext.correlationId shouldBe "corr-1"
    answer.status.hasNoError shouldBe true
    answer.data.map(_.customerId) shouldBe List("customer-1")
  }

  "A call the service does not know" should "get an error message at once" in {
    val json = parse(Handler.handle("obp_get_bank", request))
    ErrorMessage.isErrorMessage(json) shouldBe true
    json.extract[ErrorMessage].code shouldBe 501
  }

  "A call that throws" should "get an error message with the cause" in {
    val json = parse(Handler.handle("obp_fails", request))
    ErrorMessage.isErrorMessage(json) shouldBe true
    json.extract[ErrorMessage].message should include("the table is gone")
  }

  "A call that refuses the request" should "get the message unchanged, so OBP-API shows it to the client" in {
    val answer = parse(Handler.handle("obp_refuses", request)).extract[ErrorMessage]
    answer shouldBe ErrorMessage(400, "OBP-30663: Another customer already has this id.")
  }
}

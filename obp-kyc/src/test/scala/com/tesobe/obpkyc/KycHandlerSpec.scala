package com.tesobe.obpkyc

import com.openbankproject.commons.dto._
import com.openbankproject.commons.model._
import com.openbankproject.commons.util.JsonSerializers
import com.tesobe.obpservicekit.{ApiError, Database, DbConfig, ObpIdentity, Request}
import org.json4s._
import org.json4s.native.JsonMethods.parse
import org.json4s.native.Serialization.write
import org.scalatest.BeforeAndAfterEach
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.Date

/**
  * Sends each connector call as OBP-API does: the OutBound message written with the Formats of
  * the connector. Reads the answer as OBP-API does: as the InBound message of the call.
  */
class KycHandlerSpec extends AnyFlatSpec with Matchers with BeforeAndAfterEach {
  private implicit val formats: Formats = JsonSerializers.nullTolerateFormats

  private var db: Database = _
  private var store: KycStore = _
  private var handler: KycHandler = _

  override def beforeEach(): Unit = {
    db = new Database(DbConfig(s"jdbc:h2:mem:kyc_test_${System.nanoTime()};MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "", 2), "test", Schema.all)
    db.migrate()
    store = new KycStore(db)
    handler = new KycHandler(store)
  }

  override def afterEach(): Unit = db.close()

  private val cc = OutboundAdapterCallContext(correlationId = "corr-1")
  private val day = new Date(1765000000000L)
  private def call(name: String, request: AnyRef): JValue = parse(handler.handle(name, write(request)))

  "The tables" should "be created again without an error, as on every start" in {
    db.migrate()
  }

  "A KYC check" should "be stored and listed for its customer" in {
    val saved = call("obp_create_or_update_kyc_check", OutBoundCreateOrUpdateKycCheck(cc, "bank-1", "cust-1", "check-1", "100",
      day, "online_meeting", "staff-1", "Sam Staff", mSatisfied = true, "all fine")).extract[InBoundCreateOrUpdateKycCheck]
    saved.status.hasNoError shouldBe true
    saved.data.idKycCheck shouldBe "check-1"

    val listed = call("obp_get_kyc_checks", OutBoundGetKycChecks(cc, "cust-1")).extract[InBoundGetKycChecks]
    listed.inboundAdapterCallContext.correlationId shouldBe "corr-1"
    listed.data.map(c => (c.idKycCheck, c.how, c.satisfied, c.date)) shouldBe List(("check-1", "online_meeting", true, day))
    call("obp_get_kyc_checks", OutBoundGetKycChecks(cc, "cust-2")).extract[InBoundGetKycChecks].data shouldBe Nil
  }

  it should "be replaced when it is saved again with the same id" in {
    def save(comments: String) = call("obp_create_or_update_kyc_check", OutBoundCreateOrUpdateKycCheck(cc, "bank-1", "cust-1",
      "check-1", "100", day, "phone", "staff-1", "Sam Staff", mSatisfied = false, comments))
    save("first")
    save("second")
    store.checks("cust-1").map(_.comments) shouldBe List("second")
  }

  "A KYC document" should "be stored and listed for its customer" in {
    call("obp_create_or_update_kyc_document", OutBoundCreateOrUpdateKycDocument(cc, "bank-1", "cust-1", "doc-1", "100",
      "passport", "C01X00T47", day, "Berlin", new Date(day.getTime + 1000))).extract[InBoundCreateOrUpdateKycDocument].status.hasNoError shouldBe true
    val listed = call("obp_get_kyc_documents", OutBoundGetKycDocuments(cc, "cust-1")).extract[InBoundGetKycDocuments]
    listed.data.map(d => (d.idKycDocument, d.`type`, d.number, d.issuePlace)) shouldBe List(("doc-1", "passport", "C01X00T47", "Berlin"))
  }

  it should "be refused when another customer already uses the id" in {
    def save(customerId: String) = call("obp_create_or_update_kyc_document", OutBoundCreateOrUpdateKycDocument(cc, "bank-1",
      customerId, "doc-1", "100", "passport", "C01X00T47", day, "Berlin", day))
    save("cust-1")
    val refused = save("cust-2")
    (refused \ "status" \ "errorCode").extract[String] shouldBe "400"
    (refused \ "status" \ "backendMessages")(0).\("text").extract[String] should startWith("OBP-30663")
    store.documents("cust-2") shouldBe Nil
    store.documents("cust-1").size shouldBe 1
  }

  "KYC media" should "be stored, listed, and refused when another customer uses the id" in {
    def save(customerId: String) = call("obp_create_or_update_kyc_media", OutBoundCreateOrUpdateKycMedia(cc, "bank-1", customerId,
      "media-1", "100", "image", "https://example.com/passport.png", day, "doc-1", "check-1"))
    save("cust-1").extract[InBoundCreateOrUpdateKycMedia].data.url shouldBe "https://example.com/passport.png"
    call("obp_get_kyc_medias", OutBoundGetKycMedias(cc, "cust-1")).extract[InBoundGetKycMedias].data.map(_.relatesToKycDocumentId) shouldBe List("doc-1")
    (save("cust-2") \ "status" \ "backendMessages")(0).\("text").extract[String] should startWith("OBP-30664")
  }

  "A KYC status" should "be one for each customer of a bank, so the second save replaces the first" in {
    def save(ok: Boolean) = call("obp_create_or_update_kyc_status", OutBoundCreateOrUpdateKycStatus(cc, "bank-1", "cust-1", "100", ok, day))
    save(false).extract[InBoundCreateOrUpdateKycStatus].data.ok shouldBe false
    save(true)
    call("obp_get_kyc_statuses", OutBoundGetKycStatuses(cc, "cust-1")).extract[InBoundGetKycStatuses].data.map(_.ok) shouldBe List(true)
  }

  "A tax residence" should "be created, listed and deleted" in {
    val created = call("obp_create_tax_residence", OutBoundCreateTaxResidence(cc, "cust-1", "DE", "12/345/67890")).extract[InBoundCreateTaxResidence]
    created.data.taxResidenceId should not be empty
    call("obp_get_tax_residence", OutBoundGetTaxResidence(cc, "cust-1")).extract[InBoundGetTaxResidence].data.map(t => (t.domain, t.taxNumber)) shouldBe List(("DE", "12/345/67890"))

    call("obp_delete_tax_residence", OutBoundDeleteTaxResidence(cc, created.data.taxResidenceId)).extract[InBoundDeleteTaxResidence].data shouldBe true
    store.taxResidences("cust-1") shouldBe Nil
  }

  it should "answer an error when the id to delete is not known" in {
    val answer = call("obp_delete_tax_residence", OutBoundDeleteTaxResidence(cc, "no-such-id"))
    (answer \ "status" \ "errorCode").extract[String] shouldBe "404"
  }

  it should "be refused when the customer already has the same domain and tax number" in {
    call("obp_create_tax_residence", OutBoundCreateTaxResidence(cc, "cust-1", "DE", "1"))
    ErrorMessage.isErrorMessage(call("obp_create_tax_residence", OutBoundCreateTaxResidence(cc, "cust-1", "DE", "1"))) shouldBe true
    store.taxResidences("cust-1").size shouldBe 1
  }

  // ---- the service's own endpoint

  private val identity = new ObpIdentity("http://unused", cacheSeconds = 0, fetch = Some { credentials =>
    credentials.getOrElse("authorization", "") match {
      case "DirectLogin token=officer" =>
        (200, """{"user_id":"u-1","username":"officer","entitlements":{"list":[{"role_name":"CanGetAnyKycChecks","bank_id":""}]}}""")
      case "DirectLogin token=plain" => (200, """{"user_id":"u-2","username":"plain","entitlements":{"list":[]}}""")
      case _ => (401, """{"code":401,"message":"OBP-20001: User not logged in. Authentication is required!"}""")
    }
  })

  private def summary(authorization: String) = {
    val route = new KycApi(store, identity).routes.head
    val path = "/obp-kyc/v1/banks/bank-1/customers/cust-1/kyc-summary"
    val params = route.matches("GET", path.split("/").toList.filter(_.nonEmpty)).get
    route.handler(Request("GET", path, params, Map.empty, if (authorization.isEmpty) Map.empty else Map("authorization" -> authorization), ""))
  }

  "GET kyc-summary" should "need a user with one of the KYC roles" in {
    intercept[ApiError](summary("")).status shouldBe 401
    intercept[ApiError](summary("DirectLogin token=plain")).status shouldBe 403
  }

  it should "count what the customer has at this bank" in {
    store.saveCheck(KycCheckCommons("bank-1", "cust-1", "c1", "100", day, "phone", "s", "S", satisfied = true, ""))
    store.saveCheck(KycCheckCommons("bank-1", "cust-1", "c2", "100", day, "phone", "s", "S", satisfied = false, ""))
    store.saveCheck(KycCheckCommons("bank-2", "cust-1", "c3", "100", day, "phone", "s", "S", satisfied = true, ""))
    store.saveDocument(KycDocumentCommons("bank-1", "cust-1", "d1", "100", "passport", "1", day, "Berlin", new Date(1000L)))
    store.saveDocument(KycDocumentCommons("bank-1", "cust-1", "d2", "100", "id_card", "2", day, "Berlin", new Date(System.currentTimeMillis() + 86400000L)))
    store.saveStatus(KycStatusCommons("bank-1", "cust-1", "100", ok = true, day))
    store.createTaxResidence("cust-1", "DE", "1")

    val response = summary("DirectLogin token=officer")
    response.status shouldBe 200
    response.json.extract[KycSummaryJson] shouldBe KycSummaryJson("bank-1", "cust-1", Some(true), checks = 2, satisfied_checks = 1,
      documents = 2, expired_documents = 1, media = 0, tax_residences = 1)
  }
}

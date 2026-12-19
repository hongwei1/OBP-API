package com.tesobe.obpfx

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

/** Sends each connector call as OBP-API does and reads the answer as OBP-API does. */
class FxHandlerSpec extends AnyFlatSpec with Matchers with BeforeAndAfterEach {
  private implicit val formats: Formats = JsonSerializers.nullTolerateFormats

  private var db: Database = _
  private var store: FxStore = _
  private var handler: FxHandler = _

  override def beforeEach(): Unit = {
    db = new Database(DbConfig(s"jdbc:h2:mem:fx_${System.nanoTime()};MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "", 2), "test", FxStore.schema)
    db.migrate()
    store = new FxStore(db)
    handler = new FxHandler(store)
  }

  override def afterEach(): Unit = db.close()

  private val cc = OutboundAdapterCallContext(correlationId = "corr-1")
  private val day = new Date(1765000000000L)
  private def call(name: String, request: AnyRef): JValue = parse(handler.handle(name, write(request)))
  private def save(from: String, to: String, value: Double, inverse: Double, bank: String = "bank-1") =
    call("obp_create_or_update_fx_rate", OutBoundCreateOrUpdateFXRate(cc, bank, from, to, value, inverse, day)).extract[InBoundCreateOrUpdateFXRate]
  private def rate(from: String, to: String) = call("obp_get_current_fx_rate", OutBoundGetCurrentFxRate(cc, BankId("bank-1"), from, to))

  "The tables" should "be created again without an error, as on every start" in {
    db.migrate()
  }

  "A rate" should "be stored, read back and replaced" in {
    save("EUR", "USD", 1.1, 0.9).data.conversionValue shouldBe 1.1
    save("EUR", "USD", 1.2, 0.8)
    val read = rate("EUR", "USD").extract[InBoundGetCurrentFxRate]
    read.inboundAdapterCallContext.correlationId shouldBe "corr-1"
    (read.data.conversionValue, read.data.inverseConversionValue, read.data.effectiveDate) shouldBe ((1.2, 0.8, day))
  }

  it should "be given as stored for the opposite pair when only that one exists, as in OBP-API" in {
    save("EUR", "GBP", 0.85, 1.18)
    val read = rate("GBP", "EUR").extract[InBoundGetCurrentFxRate].data
    (read.fromCurrencyCode, read.toCurrencyCode, read.conversionValue) shouldBe (("EUR", "GBP", 0.85))
  }

  it should "come back as null data, which OBP-API reads as not found, when unknown" in {
    (rate("EUR", "JPY") \ "data") shouldBe JNull
    save("EUR", "JPY", 160, 0.00625, bank = "bank-2")
    (rate("EUR", "JPY") \ "data") shouldBe JNull
  }

  "The currencies of a bank" should "be every currency a rate converts from or to" in {
    save("EUR", "USD", 1.1, 0.9)
    save("EUR", "GBP", 0.85, 1.18)
    save("CHF", "EUR", 1.05, 0.95, bank = "bank-2")
    call("obp_get_current_currencies", OutBoundGetCurrentCurrencies(cc, BankId("bank-1"))).extract[InBoundGetCurrentCurrencies]
      .data shouldBe List("EUR", "USD", "GBP")
  }

  "The handler" should "answer every FX call of the connector" in {
    handler.callNames shouldBe List("obp_create_or_update_fx_rate", "obp_get_current_currencies", "obp_get_current_fx_rate")
  }

  // ---- the service's own endpoint

  private val identity = new ObpIdentity("http://unused", cacheSeconds = 0, fetch = Some { credentials =>
    credentials.getOrElse("authorization", "") match {
      case "DirectLogin token=plain" => (200, """{"user_id":"u-2","username":"plain","entitlements":{"list":[]}}""")
      case _ => (401, """{"code":401,"message":"OBP-20001: User not logged in. Authentication is required!"}""")
    }
  })

  private def convert(from: String, to: String, amount: Option[String], authorization: String) = {
    val route = new FxApi(store, identity).routes.head
    val path = s"/obp-fx/v1/banks/bank-1/fx/$from/$to/convert"
    val params = route.matches("GET", path.split("/").toList.filter(_.nonEmpty)).get
    route.handler(Request("GET", path, params, amount.map("amount" -> _).toMap,
      if (authorization.isEmpty) Map.empty else Map("authorization" -> authorization), ""))
  }

  "GET convert" should "need a logged in user, a number and a known pair" in {
    intercept[ApiError](convert("EUR", "USD", Some("10"), "")).status shouldBe 401
    intercept[ApiError](convert("EUR", "USD", Some("ten"), "DirectLogin token=plain")).status shouldBe 400
    intercept[ApiError](convert("EUR", "USD", Some("10"), "DirectLogin token=plain")).status shouldBe 404
  }

  it should "convert with the rate, or with the inverse value of the opposite pair" in {
    save("EUR", "USD", 1.1, 0.9)
    (convert("EUR", "USD", Some("100"), "DirectLogin token=plain").json \ "converted_amount") shouldBe JString("110.00")
    (convert("USD", "EUR", Some("100"), "DirectLogin token=plain").json \ "converted_amount") shouldBe JString("90.00")
  }
}

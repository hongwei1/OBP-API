package com.tesobe.obpatms

import com.openbankproject.commons.model._
import com.openbankproject.commons.util.JsonSerializers
import com.tesobe.obpservicekit.{ApiError, Database, DbConfig, ObpIdentity, Request}
import org.json4s._
import org.json4s.native.Serialization.write
import org.scalatest.BeforeAndAfterEach
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class AtmApiSpec extends AnyFlatSpec with Matchers with BeforeAndAfterEach {
  private implicit val formats: Formats = JsonSerializers.nullTolerateFormats

  private var db: Database = _
  private var repo: AtmRepo = _
  private var api: AtmApi = _

  private val identity = new ObpIdentity("http://unused", cacheSeconds = 0, fetch = Some { credentials =>
    credentials.getOrElse("authorization", "") match {
      case "DirectLogin token=staff" =>
        (200, """{"user_id":"u-1","username":"staff","entitlements":{"list":[{"role_name":"CanCreateAtm","bank_id":"bank-1"}]}}""")
      case "DirectLogin token=plain" => (200, """{"user_id":"u-2","username":"plain","entitlements":{"list":[]}}""")
      case _ => (401, """{"code":401,"message":"OBP-20001: User not logged in. Authentication is required!"}""")
    }
  })

  override def beforeEach(): Unit = {
    db = new Database(DbConfig(s"jdbc:h2:mem:api_test_${System.nanoTime()};MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "", 2), "test", Schema.all)
    db.migrate()
    repo = new AtmRepo(db)
    api = new AtmApi(repo, identity)
  }

  override def afterEach(): Unit = db.close()

  private def atm(id: String, latitude: Double, longitude: Double, bankId: String = "bank-1"): AtmTCommons = AtmTCommons(
    atmId = AtmId(id), bankId = BankId(bankId), name = s"ATM $id",
    address = Address("1 Main St", "", "", "Munich", None, "Bavaria", "80331", "DE"),
    location = Location(latitude, longitude, None, None),
    meta = Meta(License("license-1", "Open Data License")),
    OpeningTimeOnMonday = None, ClosingTimeOnMonday = None, OpeningTimeOnTuesday = None, ClosingTimeOnTuesday = None,
    OpeningTimeOnWednesday = None, ClosingTimeOnWednesday = None, OpeningTimeOnThursday = None, ClosingTimeOnThursday = None,
    OpeningTimeOnFriday = None, ClosingTimeOnFriday = None, OpeningTimeOnSaturday = None, ClosingTimeOnSaturday = None,
    OpeningTimeOnSunday = None, ClosingTimeOnSunday = None,
    isAccessible = None, locatedAt = None, moreInfo = None, hasDepositCapability = None,
    supportedLanguages = None, services = None, accessibilityFeatures = None,
    supportedCurrencies = None, notes = None, locationCategories = None, minimumWithdrawal = None,
    branchIdentification = None, siteIdentification = None, siteName = None, cashWithdrawalNationalFee = None,
    cashWithdrawalInternationalFee = None, balanceInquiryFee = None, atmType = None, phone = None
  )

  private def call(method: String, path: String, query: Map[String, String] = Map.empty, authorization: String = "", body: String = "") = {
    val segments = path.split("/").toList.filter(_.nonEmpty)
    val (route, params) = api.routes.sortBy(-_.fixedSegments).flatMap(r => r.matches(method, segments).map(r -> _)).head
    val headers = if (authorization.isEmpty) Map.empty[String, String] else Map("authorization" -> authorization)
    route.handler(Request(method, path, params, query, headers, body))
  }

  "The distance" should "be about 504 km from Munich to Berlin" in {
    AtmApi.distanceKm(48.1372, 11.5756, 52.5200, 13.4050) shouldBe 504.0 +- 2.0
  }

  "GET atms/nearest" should "list the ATMs of the bank by distance and leave out other banks" in {
    repo.upsert(atm("berlin", 52.5200, 13.4050))
    repo.upsert(atm("munich", 48.1372, 11.5756))
    repo.upsert(atm("augsburg", 48.3705, 10.8978))
    repo.upsert(atm("other-bank", 48.1372, 11.5756, bankId = "bank-2"))

    val response = call("GET", "/obp-atms/v1/banks/bank-1/atms/nearest", Map("latitude" -> "48.14", "longitude" -> "11.58", "limit" -> "2"))
    response.status shouldBe 200
    (response.json \ "atms" \ "atm_id").extract[List[String]] shouldBe List("munich", "augsburg")
    (response.json \ "atms")(0).\("distance_km").extract[Double] should be < 1.0
  }

  it should "answer 400 when a coordinate is missing" in {
    val error = intercept[ApiError](call("GET", "/obp-atms/v1/banks/bank-1/atms/nearest", Map("latitude" -> "48.14")))
    error.status shouldBe 400
  }

  private def bulkBody(atms: AtmTCommons*): String = write(Map("atms" -> atms.toList))

  "POST atms/bulk" should "answer 401 without credentials and store nothing" in {
    intercept[ApiError](call("POST", "/obp-atms/v1/banks/bank-1/atms/bulk", body = bulkBody(atm("a", 1, 1)))).status shouldBe 401
    repo.findByBank(BankId("bank-1")) shouldBe empty
  }

  it should "answer 403 for a user without the role" in {
    val error = intercept[ApiError](call("POST", "/obp-atms/v1/banks/bank-1/atms/bulk", authorization = "DirectLogin token=plain", body = bulkBody(atm("a", 1, 1))))
    error.status shouldBe 403
    error.message should include("CanCreateAtm or CanCreateAtmAtAnyBank")
  }

  it should "store every ATM for a user with the role at this bank" in {
    val response = call("POST", "/obp-atms/v1/banks/bank-1/atms/bulk", authorization = "DirectLogin token=staff", body = bulkBody(atm("a", 1, 1), atm("b", 2, 2)))
    response.status shouldBe 201
    (response.json \ "atm_ids").extract[List[String]] shouldBe List("a", "b")
    repo.findByBank(BankId("bank-1")).map(_.atmId.value) shouldBe List("a", "b")
  }

  it should "answer 400 when an ATM belongs to another bank" in {
    val error = intercept[ApiError](call("POST", "/obp-atms/v1/banks/bank-1/atms/bulk", authorization = "DirectLogin token=staff", body = bulkBody(atm("a", 1, 1, bankId = "bank-2"))))
    error.status shouldBe 400
  }

  it should "answer 400 for a body that is not the expected JSON" in {
    intercept[ApiError](call("POST", "/obp-atms/v1/banks/bank-1/atms/bulk", authorization = "DirectLogin token=staff", body = "{ not json")).status shouldBe 400
  }

  "GET atms/statistics" should "need a logged in user" in {
    intercept[ApiError](call("GET", "/obp-atms/v1/banks/bank-1/atms/statistics")).status shouldBe 401
  }

  it should "count the ATMs of the bank, their cities and those that take deposits" in {
    repo.upsert(atm("a", 1, 1))
    repo.upsert(atm("b", 2, 2).copy(hasDepositCapability = Some(true)))
    repo.upsert(atm("c", 3, 3).copy(address = Address("2 Side St", "", "", "Augsburg", None, "Bavaria", "86150", "DE")))
    repo.upsert(atm("other-bank", 4, 4, bankId = "bank-2"))

    val response = call("GET", "/obp-atms/v1/banks/bank-1/atms/statistics", authorization = "DirectLogin token=plain")
    response.status shouldBe 200
    response.json.extract[AtmStatisticsJson] shouldBe AtmStatisticsJson("bank-1", atms = 3, cities = 2, with_deposit = 1)
  }
}

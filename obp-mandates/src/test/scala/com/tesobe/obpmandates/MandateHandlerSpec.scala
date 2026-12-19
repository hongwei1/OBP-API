package com.tesobe.obpmandates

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
class MandateHandlerSpec extends AnyFlatSpec with Matchers with BeforeAndAfterEach {
  private implicit val formats: Formats = JsonSerializers.nullTolerateFormats

  private var db: Database = _
  private var store: MandateStore = _
  private var handler: MandateHandler = _

  override def beforeEach(): Unit = {
    db = new Database(DbConfig(s"jdbc:h2:mem:mandates_${System.nanoTime()};MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "", 2), "test", MandateStore.schema)
    db.migrate()
    store = new MandateStore(db)
    handler = new MandateHandler(store)
  }

  override def afterEach(): Unit = db.close()

  private val cc = OutboundAdapterCallContext(correlationId = "corr-1")
  private val from = new Date(1765000000000L)
  private val to = new Date(1865000000000L)
  private def call(name: String, request: AnyRef): JValue = parse(handler.handle(name, write(request)))

  private def createMandate(name: String, status: String = "ACTIVE", account: String = "acc-1", validTo: Date = to) =
    call("obp_create_mandate", OutBoundCreateMandate(cc, BankId("bank-1"), AccountId(account), "cust-1", name, s"ref-$name",
      "legal", "desc", status, from, validTo, "user-1")).extract[InBoundCreateMandate].data
  private def mandates(account: String = "acc-1") =
    call("obp_get_mandates_by_bank_and_account", OutBoundGetMandatesByBankAndAccount(cc, BankId("bank-1"), AccountId(account)))
      .extract[InBoundGetMandatesByBankAndAccount].data
  private def update(m: MandateCommons, name: String, status: String) =
    call("obp_update_mandate", OutBoundUpdateMandate(cc, m.mandateId, name, m.mandateReference, m.legalText, m.description, status,
      m.validFrom, m.validTo, "user-2"))
  private def createProvision(mandateId: String, name: String, sortOrder: Int) =
    call("obp_create_mandate_provision", OutBoundCreateMandateProvision(cc, mandateId, name, "d", "law 1", "AMOUNT", "{}", "any 2",
      "owner", "", "", isActive = true, sortOrder)).extract[InBoundCreateMandateProvision].data
  private def createPanel(mandateId: String, name: String) =
    call("obp_create_signatory_panel", OutBoundCreateSignatoryPanel(cc, mandateId, name, "d", "u1,u2")).extract[InBoundCreateSignatoryPanel].data

  "The tables" should "be created again without an error, as on every start" in {
    db.migrate()
  }

  "A mandate" should "be created with a new id, read back, and updated by another user" in {
    val created = createMandate("m1")
    created.mandateId should not be empty
    (created.createdByUserId, created.updatedByUserId) shouldBe (("user-1", "user-1"))
    val read = call("obp_get_mandate_by_id", OutBoundGetMandateById(cc, created.mandateId)).extract[InBoundGetMandateById]
    read.inboundAdapterCallContext.correlationId shouldBe "corr-1"
    read.data shouldBe created
    val updated = update(created, "m1b", "SUSPENDED").extract[InBoundUpdateMandate].data
    (updated.mandateName, updated.status, updated.createdByUserId, updated.updatedByUserId) shouldBe (("m1b", "SUSPENDED", "user-1", "user-2"))
  }

  it should "come back as null data, which OBP-API reads as not found, when unknown" in {
    (call("obp_get_mandate_by_id", OutBoundGetMandateById(cc, "nope")) \ "data") shouldBe JNull
    (update(createMandate("m1").copy(mandateId = "nope"), "x", "ACTIVE") \ "data") shouldBe JNull
  }

  "The mandates of an account" should "be listed by last change, newest first, and filtered to the active ones" in {
    val a = createMandate("a"); Thread.sleep(5)
    createMandate("b", status = "DRAFT"); Thread.sleep(5)
    createMandate("other", account = "acc-2"); Thread.sleep(5)
    update(a, "a2", "ACTIVE")
    mandates().map(_.mandateName) shouldBe List("a2", "b")
    call("obp_get_active_mandates_by_bank_and_account", OutBoundGetActiveMandatesByBankAndAccount(cc, BankId("bank-1"), AccountId("acc-1")))
      .extract[InBoundGetActiveMandatesByBankAndAccount].data.map(_.mandateName) shouldBe List("a2")
  }

  "A delete" should "answer true once and false when there is nothing to delete" in {
    val m = createMandate("m1")
    call("obp_delete_mandate", OutBoundDeleteMandate(cc, m.mandateId)).extract[InBoundDeleteMandate].data shouldBe true
    call("obp_delete_mandate", OutBoundDeleteMandate(cc, m.mandateId)).extract[InBoundDeleteMandate].data shouldBe false
    mandates() shouldBe Nil
  }

  "Provisions" should "be listed by sort order, updated and deleted" in {
    val m = createMandate("m1")
    createProvision(m.mandateId, "second", 2)
    val first = createProvision(m.mandateId, "first", 1)
    createProvision("other-mandate", "x", 0)
    def list = call("obp_get_mandate_provisions_by_mandate_id", OutBoundGetMandateProvisionsByMandateId(cc, m.mandateId))
      .extract[InBoundGetMandateProvisionsByMandateId].data
    list.map(_.provisionName) shouldBe List("first", "second")
    val updated = call("obp_update_mandate_provision", OutBoundUpdateMandateProvision(cc, first.provisionId, "first", "d", "law 2",
      "AMOUNT", "{}", "any 2", "owner", "", "", isActive = false, 9)).extract[InBoundUpdateMandateProvision].data
    (updated.legalReference, updated.isActive, updated.sortOrder) shouldBe (("law 2", false, 9))
    list.map(_.provisionName) shouldBe List("second", "first")
    call("obp_get_mandate_provision_by_id", OutBoundGetMandateProvisionById(cc, first.provisionId)).extract[InBoundGetMandateProvisionById]
      .data.mandateId shouldBe m.mandateId
    call("obp_delete_mandate_provision", OutBoundDeleteMandateProvision(cc, first.provisionId)).extract[InBoundDeleteMandateProvision].data shouldBe true
    list.map(_.provisionName) shouldBe List("second")
  }

  "Signatory panels" should "be listed by name, updated and deleted" in {
    val m = createMandate("m1")
    val board = createPanel(m.mandateId, "Board")
    createPanel(m.mandateId, "Audit")
    def list = call("obp_get_signatory_panels_by_mandate_id", OutBoundGetSignatoryPanelsByMandateId(cc, m.mandateId))
      .extract[InBoundGetSignatoryPanelsByMandateId].data
    list.map(_.panelName) shouldBe List("Audit", "Board")
    call("obp_update_signatory_panel", OutBoundUpdateSignatoryPanel(cc, board.panelId, "Board", "d2", "u3"))
      .extract[InBoundUpdateSignatoryPanel].data.userIds shouldBe "u3"
    call("obp_get_signatory_panel_by_id", OutBoundGetSignatoryPanelById(cc, board.panelId)).extract[InBoundGetSignatoryPanelById]
      .data.description shouldBe "d2"
    call("obp_delete_signatory_panel", OutBoundDeleteSignatoryPanel(cc, board.panelId)).extract[InBoundDeleteSignatoryPanel].data shouldBe true
    call("obp_delete_signatory_panel", OutBoundDeleteSignatoryPanel(cc, board.panelId)).extract[InBoundDeleteSignatoryPanel].data shouldBe false
  }

  "A standing order and a direct debit" should "be created active, without an end date when none is given" in {
    val order = call("obp_create_standing_order", OutBoundCreateStandingOrder(cc, "bank-1", "acc-1", "cust-1", "user-1", "cp-1",
      BigDecimal("12.50"), "EUR", "MONTHLY", "1", from, from, None)).extract[InBoundCreateStandingOrder].data
    (order.active, order.dateExpires, order.dateCancelled, order.amountValue, order.whenDetail) shouldBe ((true, null, null, BigDecimal("12.50"), "1"))
    val debit = call("obp_create_direct_debit", OutBoundCreateDirectDebit(cc, "bank-1", "acc-1", "cust-1", "user-1", "cp-1",
      from, from, Some(to))).extract[InBoundCreateDirectDebit].data
    (debit.active, debit.dateExpires, debit.counterpartyId) shouldBe ((true, to, "cp-1"))
    store.standingOrders("bank-1", "acc-1").map(_.standingOrderId) shouldBe List(order.standingOrderId)
    store.directDebits("bank-1", "acc-1").map(_.directDebitId) shouldBe List(debit.directDebitId)
  }

  "The handler" should "answer every mandate, standing order and direct debit call of the connector" in {
    handler.callNames.size shouldBe 18
    handler.callNames should contain allOf ("obp_create_mandate", "obp_get_active_mandates_by_bank_and_account",
      "obp_delete_signatory_panel", "obp_create_standing_order", "obp_create_direct_debit")
  }

  // ---- the service's own endpoint

  private val identity = new ObpIdentity("http://unused", cacheSeconds = 0, fetch = Some { credentials =>
    credentials.getOrElse("authorization", "") match {
      case "DirectLogin token=plain" => (200, """{"user_id":"u-2","username":"plain","entitlements":{"list":[]}}""")
      case "DirectLogin token=reader" => (200,
        """{"user_id":"u-3","username":"reader","entitlements":{"list":[{"entitlement_id":"e","role_name":"CanGetMandate","bank_id":"bank-1"}]}}""")
      case _ => (401, """{"code":401,"message":"OBP-20001: User not logged in. Authentication is required!"}""")
    }
  })

  private def summary(authorization: String) = {
    val route = new MandateApi(store, identity).routes.head
    val path = "/obp-mandates/v1/banks/bank-1/accounts/acc-1/mandates/summary"
    val params = route.matches("GET", path.split("/").toList.filter(_.nonEmpty)).get
    route.handler(Request("GET", path, params, Map.empty, if (authorization.isEmpty) Map.empty else Map("authorization" -> authorization), ""))
  }

  "GET mandates summary" should "need a login and the role CanGetMandate at the bank" in {
    intercept[ApiError](summary("")).status shouldBe 401
    intercept[ApiError](summary("DirectLogin token=plain")).status shouldBe 403
  }

  it should "count the mandates of the account and what belongs to them" in {
    val m = createMandate("a")
    createMandate("b", status = "DRAFT", validTo = new Date(1000L))
    createMandate("other", account = "acc-2")
    createProvision(m.mandateId, "p", 1)
    createPanel(m.mandateId, "Board")
    store.createStandingOrder("bank-1", "acc-1", "c", "u", "cp", BigDecimal(1), "EUR", "MONTHLY", "1", from, from, None)
    val json = summary("DirectLogin token=reader").json
    List("mandates", "active_mandates", "expired_mandates", "provisions", "signatory_panels", "standing_orders", "direct_debits")
      .map(f => (json \ f).extract[Int]) shouldBe List(2, 1, 1, 1, 1, 1, 0)
  }
}

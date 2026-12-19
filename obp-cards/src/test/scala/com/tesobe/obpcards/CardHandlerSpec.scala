package com.tesobe.obpcards

import com.openbankproject.commons.dto._
import com.openbankproject.commons.model._
import com.openbankproject.commons.model.enums.CardAttributeType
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
class CardHandlerSpec extends AnyFlatSpec with Matchers with BeforeAndAfterEach {
  private implicit val formats: Formats = JsonSerializers.nullTolerateFormats

  private var db: Database = _
  private var store: CardStore = _
  private var handler: CardHandler = _

  override def beforeEach(): Unit = {
    db = new Database(DbConfig(s"jdbc:h2:mem:cards_${System.nanoTime()};MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "", 2), "test", CardStore.schema)
    db.migrate()
    store = new CardStore(db)
    handler = new CardHandler(store)
  }

  override def afterEach(): Unit = db.close()

  private val cc = OutboundAdapterCallContext(correlationId = "corr-1")
  private val day = 86400000L
  private val now = 1765000000000L
  private def call(name: String, request: AnyRef): JValue = parse(handler.handle(name, write(request)))

  private def create(number: String, serial: String = "s-1", account: String = "acc-1", customer: String = "cust-1",
                     bank: String = "bank-1", expires: Date = new Date(now + 400 * day), cancelled: Boolean = false) =
    call("obp_create_physical_card", OutBoundCreatePhysicalCard(cc, number, "Ada Lovelace", "Debit", "1", serial, new Date(now - day),
      expires, true, cancelled, false, "chip", List("visa"), List("credit", "debit"), account, bank,
      Some(CardReplacementInfo(new Date(now), CardReplacementReason.LOST)), List(PinResetInfo(new Date(now), PinResetReason.FORGOT)),
      Some(CardCollectionInfo(new Date(now))), None, customer, "123", "VISA"))

  "The tables" should "be created again without an error, as on every start" in {
    db.migrate()
  }

  "A card" should "be created with its account ids, its enums and a hashed CVV" in {
    val made = create("4000-1").extract[InBoundCreatePhysicalCard]
    made.inboundAdapterCallContext.correlationId shouldBe "corr-1"
    val card = made.data
    (card.account.bankId.value, card.account.accountId.value) shouldBe (("bank-1", "acc-1"))
    card.allows shouldBe List(CardAction.CREDIT, CardAction.DEBIT)
    card.replacement.map(_.reasonRequested) shouldBe Some(CardReplacementReason.LOST)
    card.pinResets.map(_.reasonRequested) shouldBe List(PinResetReason.FORGOT)
    card.cvv shouldBe Some(CardStore.sha256("123"))
    card.brand shouldBe Some("VISA")
  }

  it should "be refused with OBP-30060 when the number and serial number are taken at the bank" in {
    create("4000-1")
    (create("4000-1") \ "status" \ "errorCode") should not be JString("")
    (create("4000-1").toString) should include("OBP-30060")
    create("4000-1", serial = "s-2").extract[InBoundCreatePhysicalCard].data.bankCardNumber shouldBe "4000-1"
    create("4000-1", bank = "bank-2").extract[InBoundCreatePhysicalCard].data.bankId shouldBe "bank-2"
  }

  it should "be read by bank and id, and by number, and come back as null when unknown" in {
    val id = create("4000-1").extract[InBoundCreatePhysicalCard].data.cardId
    call("obp_get_physical_card_for_bank", OutBoundGetPhysicalCardForBank(cc, BankId("bank-1"), id))
      .extract[InBoundGetPhysicalCardForBank].data.cardId shouldBe id
    (call("obp_get_physical_card_for_bank", OutBoundGetPhysicalCardForBank(cc, BankId("bank-2"), id)) \ "data") shouldBe JNull
    call("obp_get_physical_card_by_card_number", OutBoundGetPhysicalCardByCardNumber(cc, "4000-1"))
      .extract[InBoundGetPhysicalCardByCardNumber].data.cardId shouldBe id
    (call("obp_get_physical_card_by_card_number", OutBoundGetPhysicalCardByCardNumber(cc, "nope")) \ "data") shouldBe JNull
  }

  it should "be updated, keeping its CVV, and the update of an unknown card is refused with OBP-30059" in {
    val id = create("4000-1").extract[InBoundCreatePhysicalCard].data.cardId
    def update(cardId: String) = call("obp_update_physical_card", OutBoundUpdatePhysicalCard(cc, cardId, "4000-1", "Ada King", "Credit",
      "2", "s-1", new Date(now), new Date(now + day), true, false, true, "nfc", Nil, List("cash_withdrawal"), "acc-2", "bank-1", None,
      Nil, None, None, "cust-1"))
    val updated = update(id).extract[InBoundUpdatePhysicalCard].data
    (updated.nameOnCard, updated.account.accountId.value, updated.allows, updated.cvv) shouldBe
      (("Ada King", "acc-2", List(CardAction.CASH_WITHDRAWAL), Some(CardStore.sha256("123"))))
    update("unknown").toString should include("OBP-30059")
  }

  it should "be deleted once" in {
    val id = create("4000-1").extract[InBoundCreatePhysicalCard].data.cardId
    def delete() = call("obp_delete_physical_card_for_bank", OutBoundDeletePhysicalCardForBank(cc, BankId("bank-1"), id))
      .extract[InBoundDeletePhysicalCardForBank].data
    delete() shouldBe true
    delete() shouldBe false
  }

  "The cards of a bank" should "be filtered by customer and account, and the cards of accounts by bank and account" in {
    create("1", account = "acc-1", customer = "cust-1")
    create("2", account = "acc-2", customer = "cust-1")
    create("3", account = "acc-1", customer = "cust-2")
    create("4", account = "acc-1", bank = "bank-2")
    def atBank(customer: Option[String], account: Option[String]) =
      call("obp_get_physical_cards_at_bank", OutBoundGetPhysicalCardsAtBank(cc, BankId("bank-1"), customer, account))
        .extract[InBoundGetPhysicalCardsAtBank].data.map(_.bankCardNumber).sorted
    atBank(None, None) shouldBe List("1", "2", "3")
    atBank(Some("cust-1"), None) shouldBe List("1", "2")
    atBank(Some("cust-1"), Some("acc-1")) shouldBe List("1")
    call("obp_get_physical_cards_for_accounts", OutBoundGetPhysicalCardsForAccounts(cc,
      List(BankIdAccountId(BankId("bank-2"), AccountId("acc-1")), BankIdAccountId(BankId("bank-1"), AccountId("acc-2")))))
      .extract[InBoundGetPhysicalCardsForAccounts].data.map(_.bankCardNumber).sorted shouldBe List("2", "4")
  }

  "A card attribute" should "be created, updated, listed, read and deleted" in {
    def save(id: Option[String], value: String) = call("obp_create_or_update_card_attribute", OutBoundCreateOrUpdateCardAttribute(cc,
      Some(BankId("bank-1")), Some("card-1"), id, "colour", CardAttributeType.STRING, value))
    val id = save(None, "blue").extract[InBoundCreateOrUpdateCardAttribute].data.cardAttributeId.get
    save(Some(id), "green").extract[InBoundCreateOrUpdateCardAttribute].data.value shouldBe "green"
    save(Some("unknown"), "red").toString should include("OBP-30061")
    call("obp_get_card_attributes_from_provider", OutBoundGetCardAttributesFromProvider(cc, "card-1"))
      .extract[InBoundGetCardAttributesFromProvider].data.map(_.value) shouldBe List("green")
    call("obp_get_card_attribute_by_id", OutBoundGetCardAttributeById(cc, id)).extract[InBoundGetCardAttributeById].data.name shouldBe "colour"
    call("obp_delete_card_attribute", OutBoundDeleteCardAttribute(cc, id)).extract[InBoundDeleteCardAttribute].data shouldBe true
    (call("obp_get_card_attribute_by_id", OutBoundGetCardAttributeById(cc, id)) \ "data") shouldBe JNull
  }

  "The handler" should "answer every card call of the connector" in {
    handler.callNames.size shouldBe 13
  }

  // ---- the service's own endpoint

  private val identity = new ObpIdentity("http://unused", cacheSeconds = 0, fetch = Some { credentials =>
    credentials.getOrElse("authorization", "") match {
      case "DirectLogin token=reader" =>
        (200, """{"user_id":"u-1","username":"reader","entitlements":{"list":[{"bank_id":"bank-1","role_name":"CanGetCardsForBank"}]}}""")
      case "DirectLogin token=plain" => (200, """{"user_id":"u-2","username":"plain","entitlements":{"list":[]}}""")
      case _ => (401, """{"code":401,"message":"OBP-20001: User not logged in. Authentication is required!"}""")
    }
  })

  private def expiring(days: Option[String], authorization: String) = {
    val route = new CardApi(store, identity, () => now).routes.head
    val path = "/obp-cards/v1/banks/bank-1/cards/expiring"
    val params = route.matches("GET", path.split("/").toList.filter(_.nonEmpty)).get
    route.handler(Request("GET", path, params, days.map("days" -> _).toMap,
      if (authorization.isEmpty) Map.empty else Map("authorization" -> authorization), ""))
  }

  "GET expiring cards" should "need a login and the role" in {
    intercept[ApiError](expiring(None, "")).status shouldBe 401
    intercept[ApiError](expiring(None, "DirectLogin token=plain")).status shouldBe 403
    intercept[ApiError](expiring(Some("0"), "DirectLogin token=reader")).status shouldBe 400
  }

  it should "list the cards that are not cancelled and expire within the days, soonest first" in {
    create("late", serial = "a", expires = new Date(now + 20 * day))
    create("soon", serial = "b", expires = new Date(now + 3 * day))
    create("cancelled", serial = "c", expires = new Date(now + 3 * day), cancelled = true)
    create("far", serial = "d", expires = new Date(now + 90 * day))
    create("past", serial = "e", expires = new Date(now - day))
    val json = expiring(None, "DirectLogin token=reader").json
    (json \ "cards" \ "card_id").children.size shouldBe 2
    ((json \ "cards")(0) \ "days_left") shouldBe JInt(3)
    ((expiring(Some("100"), "DirectLogin token=reader").json \ "cards").children.size) shouldBe 3
  }
}

package com.tesobe.obpcustomers

import com.openbankproject.commons.dto._
import com.openbankproject.commons.model._
import com.openbankproject.commons.model.enums.CustomerAttributeType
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
class CustomerHandlerSpec extends AnyFlatSpec with Matchers with BeforeAndAfterEach {
  private implicit val formats: Formats = JsonSerializers.nullTolerateFormats

  private var db: Database = _
  private var store: CustomerStore = _
  private var handler: CustomerHandler = _
  private var clock = 1765000000000L

  override def beforeEach(): Unit = {
    db = new Database(DbConfig(s"jdbc:h2:mem:customers_${System.nanoTime()};MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "", 2), "test", CustomerStore.schema)
    db.migrate()
    store = new CustomerStore(db, () => { clock += 1000; new Date(clock) })
    handler = new CustomerHandler(store, () => new Date(clock))
  }

  override def afterEach(): Unit = db.close()

  private val cc = OutboundAdapterCallContext(correlationId = "corr-1")
  private val dob = new Date(500000000000L)
  private def call(name: String, request: AnyRef): JValue = parse(handler.handle(name, write(request)))
  private val wide = ("1970-01-01T00:00:00.000Z", "2100-01-01T00:00:00.000Z")

  private def createC2(number: String, name: String = "Ada", phone: String = "+49 170 1", bank: String = "bank-1",
                       customerType: String = "INDIVIDUAL", parent: String = "") =
    call("obp_create_customer_c2", OutBoundCreateCustomerC2(cc, BankId(bank), name, number, phone, "ada@example.com",
      CustomerFaceImage(dob, "http://face"), dob, "single", 2, List(dob), "MSc", "employed", true, dob,
      Some(CreditRating("A", "agency")), Some(CreditLimit("EUR", "1000")), "Dr", "branch-1", "", customerType, parent))
  private def id(json: JValue) = json.extract[InBoundCreateCustomerC2].data.customerId

  "The tables" should "be created again without an error, as on every start" in {
    db.migrate()
  }

  "A customer" should "be created with a number, read back by id and number, and the number is then taken" in {
    val made = createC2("100").extract[InBoundCreateCustomerC2]
    made.inboundAdapterCallContext.correlationId shouldBe "corr-1"
    val c = made.data
    (c.number, c.legalName, c.creditRating.rating, c.creditLimit.amount, c.dependents.intValue, c.customerType) shouldBe
      (("100", "Ada", "A", "1000", 2, Some("INDIVIDUAL")))
    call("obp_get_customer_by_customer_id", OutBoundGetCustomerByCustomerId(cc, c.customerId)).extract[InBoundGetCustomerByCustomerId].data.number shouldBe "100"
    call("obp_get_customer_by_customer_number", OutBoundGetCustomerByCustomerNumber(cc, "100", BankId("bank-1")))
      .extract[InBoundGetCustomerByCustomerNumber].data.customerId shouldBe c.customerId
    call("obp_check_customer_number_available", OutBoundCheckCustomerNumberAvailable(cc, BankId("bank-1"), "100"))
      .extract[InBoundCheckCustomerNumberAvailable].data shouldBe false
    createC2("100").toString should include("OBP-30006")
    id(createC2("100", bank = "bank-2")) should not be c.customerId
  }

  it should "get a number when created without one" in {
    val c = call("obp_create_customer", OutBoundCreateCustomer(cc, BankId("bank-1"), "Bob", "+1", "b@example.com",
      CustomerFaceImage(dob, ""), dob, "single", 0, Nil, "", "", false, dob, None, None, "", "", "")).extract[InBoundCreateCustomer].data
    c.number should not be empty
    (c.creditRating.rating, c.creditLimit.currency) shouldBe (("", ""))
  }

  it should "come back as null data when unknown" in {
    (call("obp_get_customer_by_customer_id", OutBoundGetCustomerByCustomerId(cc, "nope")) \ "data") shouldBe JNull
    (call("obp_get_customer_by_customer_id_legacy", OutBoundGetCustomerByCustomerIdLegacy(cc, "nope")) \ "data") shouldBe JNull
  }

  it should "keep the fields an update leaves out, and an update of an unknown customer is refused with OBP-30046" in {
    val cid = id(createC2("100"))
    val sca = call("obp_update_customer_sca_data", OutBoundUpdateCustomerScaData(cc, cid, Some("+49 2"), None, None))
      .extract[InBoundUpdateCustomerScaData].data
    (sca.mobileNumber, sca.email, sca.number) shouldBe (("+49 2", "ada@example.com", "100"))
    val credit = call("obp_update_customer_credit_data", OutBoundUpdateCustomerCreditData(cc, cid, Some("B"), None, Some(AmountOfMoney("USD", "5"))))
      .extract[InBoundUpdateCustomerCreditData].data
    (credit.creditRating.rating, credit.creditRating.source, credit.creditLimit.currency) shouldBe (("B", "agency", "USD"))
    val general = call("obp_update_customer_general_data", OutBoundUpdateCustomerGeneralData(cc, cid, Some("Ada King"), None, None, None,
      Some(3), None, None, None, None, None, Some("CORPORATE"), None)).extract[InBoundUpdateCustomerGeneralData].data
    (general.legalName, general.dependents.intValue, general.customerType, general.title) shouldBe (("Ada King", 3, Some("CORPORATE"), "Dr"))
    call("obp_update_customer_sca_data", OutBoundUpdateCustomerScaData(cc, "nope", Some("x"), None, None)).toString should include("OBP-30046")
  }

  "The customer lists" should "filter by bank, type, parent, ids, phone and legal name, and page" in {
    val a = id(createC2("1", name = "Ada Lovelace", phone = "+49 170 1"))
    val b = id(createC2("2", name = "Bob Ross", phone = "+49 171 2", customerType = "CORPORATE"))
    val c = id(createC2("3", name = "Ada Byron", phone = "+44 20 3", parent = a))
    id(createC2("4", bank = "bank-2"))
    def list(r: JValue) = r.extract[InBoundGetCustomers].data.map(_.customerId)
    list(call("obp_get_customers", OutBoundGetCustomers(cc, BankId("bank-1"), 100, 0, wide._1, wide._2))) shouldBe List(a, b, c)
    list(call("obp_get_customers", OutBoundGetCustomers(cc, BankId("bank-1"), 2, 1, wide._1, wide._2))) shouldBe List(b, c)
    list(call("obp_get_customers", OutBoundGetCustomers(cc, BankId("bank-1"), 100, 0, "2099-01-01T00:00:00.000Z", wide._2))) shouldBe Nil
    call("obp_get_customers_at_all_banks", OutBoundGetCustomersAtAllBanks(cc, 100, 0, wide._1, wide._2))
      .extract[InBoundGetCustomersAtAllBanks].data.size shouldBe 4
    call("obp_get_customers_by_customer_types", OutBoundGetCustomersByCustomerTypes(cc, BankId("bank-1"), List("CORPORATE"), 100, 0, wide._1, wide._2))
      .extract[InBoundGetCustomersByCustomerTypes].data.map(_.customerId) shouldBe List(b)
    call("obp_get_customers_by_parent_customer_id", OutBoundGetCustomersByParentCustomerId(cc, BankId("bank-1"), a))
      .extract[InBoundGetCustomersByParentCustomerId].data.map(_.customerId) shouldBe List(c)
    call("obp_get_customers_by_customer_ids", OutBoundGetCustomersByCustomerIds(cc, List(c, "nope", a)))
      .extract[InBoundGetCustomersByCustomerIds].data.map(_.customerId) shouldBe List(c, a)
    call("obp_get_customers_by_customer_phone_number", OutBoundGetCustomersByCustomerPhoneNumber(cc, BankId("bank-1"), "+49%"))
      .extract[InBoundGetCustomersByCustomerPhoneNumber].data.map(_.customerId) shouldBe List(a, b)
    call("obp_get_customers_by_customer_legal_name", OutBoundGetCustomersByCustomerLegalName(cc, BankId("bank-1"), "Ada%"))
      .extract[InBoundGetCustomersByCustomerLegalName].data.map(_.customerId) shouldBe List(a, c)
  }

  "A customer attribute" should "be saved, found by name and value, listed for customers and deleted" in {
    val a = id(createC2("1"))
    val b = id(createC2("2"))
    def save(cid: String, attrId: Option[String], name: String, value: String) = call("obp_create_or_update_customer_attribute",
      OutBoundCreateOrUpdateCustomerAttribute(cc, BankId("bank-1"), CustomerId(cid), attrId, name, CustomerAttributeType.STRING, value))
    val first = save(a, None, "tier", "gold").extract[InBoundCreateOrUpdateCustomerAttribute].data.customerAttributeId
    save(b, None, "tier", "silver")
    save(a, Some(first), "tier", "platinum").extract[InBoundCreateOrUpdateCustomerAttribute].data.value shouldBe "platinum"
    save(a, Some("unknown"), "tier", "x").toString should include("OBP-30069")
    call("obp_get_customer_ids_by_attribute_name_values", OutBoundGetCustomerIdsByAttributeNameValues(cc, BankId("bank-1"),
      Map("tier" -> List("platinum", "silver")))).extract[InBoundGetCustomerIdsByAttributeNameValues].data.sorted shouldBe List(a, b).sorted
    call("obp_get_customer_ids_by_attribute_name_values", OutBoundGetCustomerIdsByAttributeNameValues(cc, BankId("bank-1"),
      Map("tier" -> List("gold")))).extract[InBoundGetCustomerIdsByAttributeNameValues].data shouldBe Nil
    val customerA = store.customer(a).get
    val forCustomers = call("obp_get_customer_attributes_for_customers", OutBoundGetCustomerAttributesForCustomers(cc, List(customerA)))
    (((forCustomers \ "data")(0) \ "attributes")(0) \ "value") shouldBe JString("platinum")
    call("obp_delete_customer_attribute", OutBoundDeleteCustomerAttribute(cc, first)).extract[InBoundDeleteCustomerAttribute].data shouldBe true
    call("obp_get_customer_attributes", OutBoundGetCustomerAttributes(cc, BankId("bank-1"), CustomerId(a)))
      .extract[InBoundGetCustomerAttributes].data shouldBe Nil
  }

  "A customer address" should "need a known customer, be updated, listed and deleted once" in {
    val a = id(createC2("1"))
    def create(cid: String) = call("obp_create_customer_address", OutBoundCreateCustomerAddress(cc, cid, "1 Road", "", "", "Munich", "",
      "Bavaria", "80331", "DE", "home", "current"))
    create("nope").toString should include("OBP-30046")
    val addressId = create(a).extract[InBoundCreateCustomerAddress].data.customerAddressId
    call("obp_update_customer_address", OutBoundUpdateCustomerAddress(cc, addressId, "2 Road", "", "", "Berlin", "", "Berlin", "10115", "DE",
      "work", "current")).extract[InBoundUpdateCustomerAddress].data.city shouldBe "Berlin"
    call("obp_get_customer_address", OutBoundGetCustomerAddress(cc, a)).extract[InBoundGetCustomerAddress].data.map(_.line1) shouldBe List("2 Road")
    call("obp_delete_customer_address", OutBoundDeleteCustomerAddress(cc, addressId)).extract[InBoundDeleteCustomerAddress].data shouldBe true
    call("obp_delete_customer_address", OutBoundDeleteCustomerAddress(cc, addressId)).toString should include("OBP-30310")
  }

  "A link between a customer and an account" should "be created, found three ways, updated and deleted" in {
    val made = call("obp_create_customer_account_link", OutBoundCreateCustomerAccountLink(cc, "cust-1", "bank-1", "acc-1", "owner"))
      .extract[InBoundCreateCustomerAccountLink].data
    call("obp_get_customer_account_link", OutBoundGetCustomerAccountLink(cc, "cust-1", "acc-1"))
      .extract[InBoundGetCustomerAccountLink].data.customerAccountLinkId shouldBe made.customerAccountLinkId
    call("obp_get_customer_account_links_by_bank_id_account_id", OutBoundGetCustomerAccountLinksByBankIdAccountId(cc, "bank-1", "acc-1"))
      .extract[InBoundGetCustomerAccountLinksByBankIdAccountId].data.size shouldBe 1
    call("obp_update_customer_account_link_by_id", OutBoundUpdateCustomerAccountLinkById(cc, made.customerAccountLinkId, "holder"))
      .extract[InBoundUpdateCustomerAccountLinkById].data.relationshipType shouldBe "holder"
    call("obp_get_customer_account_links_by_customer_id", OutBoundGetCustomerAccountLinksByCustomerId(cc, "cust-1"))
      .extract[InBoundGetCustomerAccountLinksByCustomerId].data.map(_.relationshipType) shouldBe List("holder")
    call("obp_update_customer_account_link_by_id", OutBoundUpdateCustomerAccountLinkById(cc, "nope", "x")).toString should include("OBP-30204")
    call("obp_delete_customer_account_link_by_id", OutBoundDeleteCustomerAccountLinkById(cc, made.customerAccountLinkId))
      .extract[InBoundDeleteCustomerAccountLinkById].data shouldBe true
    (call("obp_get_customer_account_link_by_id", OutBoundGetCustomerAccountLinkById(cc, made.customerAccountLinkId)) \ "data") shouldBe JNull
  }

  "A link between customers" should "be created, listed by bank and customer, updated and deleted once" in {
    val made = call("obp_create_customer_link", OutBoundCreateCustomerLink(cc, "bank-1", "cust-1", "bank-1", "cust-2", "spouse"))
      .extract[InBoundCreateCustomerLink].data
    call("obp_get_customer_links_by_bank_id", OutBoundGetCustomerLinksByBankId(cc, "bank-1")).extract[InBoundGetCustomerLinksByBankId].data.size shouldBe 1
    call("obp_update_customer_link_by_id", OutBoundUpdateCustomerLinkById(cc, made.customerLinkId, "partner"))
      .extract[InBoundUpdateCustomerLinkById].data.relationshipTo shouldBe "partner"
    call("obp_get_customer_links_by_customer_id", OutBoundGetCustomerLinksByCustomerId(cc, "cust-1"))
      .extract[InBoundGetCustomerLinksByCustomerId].data.map(_.relationshipTo) shouldBe List("partner")
    call("obp_get_customer_link_by_id", OutBoundGetCustomerLinkById(cc, made.customerLinkId)).extract[InBoundGetCustomerLinkById].data.otherCustomerId shouldBe "cust-2"
    call("obp_delete_customer_link_by_id", OutBoundDeleteCustomerLinkById(cc, made.customerLinkId)).extract[InBoundDeleteCustomerLinkById].data shouldBe true
    call("obp_delete_customer_link_by_id", OutBoundDeleteCustomerLinkById(cc, made.customerLinkId)).toString should include("OBP-30147")
  }

  "The messages to a customer" should "be kept per bank, newest first, and need a known customer" in {
    val customer = store.customer(id(createC2("1"))).get
    def send(text: String, bank: String = "bank-1") = call("obp_create_customer_message",
      OutBoundCreateCustomerMessage(cc, customer, BankId(bank), "SMS", text, "Support", "Eve"))
    send("first"); send("second"); send("other bank", "bank-2")
    call("obp_get_customer_messages", OutBoundGetCustomerMessages(cc, customer, BankId("bank-1")))
      .extract[InBoundGetCustomerMessages].data.map(_.message) shouldBe List("second", "first")
    call("obp_create_customer_message", OutBoundCreateCustomerMessage(cc, customer.copy(customerId = "nope"), BankId("bank-1"), "", "x", "", ""))
      .toString should include("OBP-30046")
  }

  "The handler" should "answer every customer call of the connector but the user's customers, which OBP-API works out" in {
    handler.callNames.size shouldBe 49
    handler.callNames should not contain "obp_get_customers_by_user_id"
  }

  // ---- agents

  private def createAgent(number: String) =
    call("obp_create_agent", OutBoundCreateAgent(cc, "bank-1", s"Agent $number", "+49 170 9", number)).extract[InBoundCreateAgent].data

  "An agent" should "be a new customer that is pending and not confirmed, found by id and by number" in {
    val agent = createAgent("A-1")
    (agent.number, agent.isPendingAgent, agent.isConfirmedAgent) shouldBe (("A-1", true, false))
    store.customer(agent.agentId).map(_.legalName) shouldBe Some("Agent A-1")
    call("obp_get_agent_by_agent_id", OutBoundGetAgentByAgentId(cc, agent.agentId)).extract[InBoundGetAgentByAgentId].data shouldBe agent
    call("obp_get_agent_by_agent_number", OutBoundGetAgentByAgentNumber(cc, BankId("bank-1"), "A-1")).extract[InBoundGetAgentByAgentNumber]
      .data shouldBe agent
    (call("obp_get_agent_by_agent_id", OutBoundGetAgentByAgentId(cc, "nope")) \ "data") shouldBe JNull
  }

  it should "share the customer numbers of the bank" in {
    createC2("C-1")
    def available(n: String) = call("obp_check_agent_number_available", OutBoundCheckAgentNumberAvailable(cc, BankId("bank-1"), n))
      .extract[InBoundCheckAgentNumberAvailable].data
    (available("C-1"), available("A-2")) shouldBe ((false, true))
    createAgent("A-2")
    available("A-2") shouldBe false
  }

  it should "keep a changed status, and every customer of the bank is listed as an agent" in {
    val agent = createAgent("A-3")
    createC2("C-3")
    call("obp_update_agent_status", OutBoundUpdateAgentStatus(cc, agent.agentId, isPendingAgent = false, isConfirmedAgent = true))
      .extract[InBoundUpdateAgentStatus].data.isConfirmedAgent shouldBe true
    (call("obp_update_agent_status", OutBoundUpdateAgentStatus(cc, "nope", false, true)) \ "data") shouldBe JNull
    val all = call("obp_get_agents", OutBoundGetAgents(cc, "bank-1", 0, 0, "", "")).extract[InBoundGetAgents].data
    all.map(a => (a.number, a.isPendingAgent, a.isConfirmedAgent)).toSet shouldBe Set(("A-3", false, true), ("C-3", true, false))
  }

  it should "be linked to accounts as the Owner, through the customer account links" in {
    val agent = createAgent("A-4")
    val link = call("obp_create_agent_account_link", OutBoundCreateAgentAccountLink(cc, agent.agentId, "bank-1", "acc-1"))
      .extract[InBoundCreateAgentAccountLink].data
    (link.agentId, link.accountId) shouldBe ((agent.agentId, "acc-1"))
    val links = call("obp_get_agent_account_links_by_agent_id", OutBoundGetAgentAccountLinksByAgentId(cc, agent.agentId))
      .extract[InBoundGetAgentAccountLinksByAgentId].data
    links.map(l => (l.customerAccountLinkId, l.relationshipType)) shouldBe List((link.agentAccountLinkId, "Owner"))
  }

  // ---- the service's own endpoint

  private val identity = new ObpIdentity("http://unused", cacheSeconds = 0, fetch = Some { credentials =>
    credentials.getOrElse("authorization", "") match {
      case "DirectLogin token=reader" =>
        (200, """{"user_id":"u-1","username":"reader","entitlements":{"list":[{"bank_id":"bank-1","role_name":"CanGetCustomerLinks"}]}}""")
      case "DirectLogin token=plain" => (200, """{"user_id":"u-2","username":"plain","entitlements":{"list":[]}}""")
      case "DirectLogin token=approver" =>
        (200, """{"user_id":"u-3","username":"approver","entitlements":{"list":[{"bank_id":"","role_name":"CanUpdateAgentStatusAtAnyBank"}]}}""")
      case _ => (401, """{"code":401,"message":"OBP-20001: User not logged in. Authentication is required!"}""")
    }
  })

  private def network(customerId: String, authorization: String) = {
    val route = new CustomerApi(store, identity).routes.head
    val path = s"/obp-customers/v1/banks/bank-1/customers/$customerId/network"
    val params = route.matches("GET", path.split("/").toList.filter(_.nonEmpty)).get
    route.handler(Request("GET", path, params, Map.empty, if (authorization.isEmpty) Map.empty else Map("authorization" -> authorization), ""))
  }

  "GET network" should "need a login, the role and a customer of the bank" in {
    val a = id(createC2("1"))
    val other = id(createC2("2", bank = "bank-2"))
    intercept[ApiError](network(a, "")).status shouldBe 401
    intercept[ApiError](network(a, "DirectLogin token=plain")).status shouldBe 403
    intercept[ApiError](network(other, "DirectLogin token=reader")).status shouldBe 404
  }

  it should "show the links in both directions, the children and the accounts" in {
    val a = id(createC2("1", name = "Ada"))
    val b = id(createC2("2", name = "Bob"))
    val child = id(createC2("3", name = "Kid", parent = a))
    call("obp_create_customer_link", OutBoundCreateCustomerLink(cc, "bank-1", a, "bank-1", b, "spouse"))
    call("obp_create_customer_link", OutBoundCreateCustomerLink(cc, "bank-1", b, "bank-1", a, "spouse"))
    call("obp_create_customer_account_link", OutBoundCreateCustomerAccountLink(cc, a, "bank-1", "acc-9", "owner"))
    val json = network(a, "DirectLogin token=reader").json
    ((json \ "links_to")(0) \ "legal_name") shouldBe JString("Bob")
    ((json \ "linked_from")(0) \ "customer_id") shouldBe JString(b)
    (json \ "child_customer_ids") shouldBe JArray(List(JString(child)))
    (json \ "account_ids") shouldBe JArray(List(JString("acc-9")))
  }

  private def pendingAgents(authorization: String) = {
    val route = new CustomerApi(store, identity).routes(1)
    val path = "/obp-customers/v1/banks/bank-1/agents/pending"
    val params = route.matches("GET", path.split("/").toList.filter(_.nonEmpty)).get
    route.handler(Request("GET", path, params, Map.empty, if (authorization.isEmpty) Map.empty else Map("authorization" -> authorization), ""))
  }

  "GET pending agents" should "need a login and a role to change agent status, at the bank or at any bank" in {
    intercept[ApiError](pendingAgents("")).status shouldBe 401
    intercept[ApiError](pendingAgents("DirectLogin token=reader")).status shouldBe 403
  }

  it should "list the agents still to be decided on, with their accounts" in {
    val waiting = createAgent("A-5")
    val confirmed = createAgent("A-6")
    call("obp_update_agent_status", OutBoundUpdateAgentStatus(cc, confirmed.agentId, isPendingAgent = false, isConfirmedAgent = true))
    call("obp_create_agent_account_link", OutBoundCreateAgentAccountLink(cc, waiting.agentId, "bank-1", "acc-9"))
    val agents = (pendingAgents("DirectLogin token=approver").json \ "agents").extract[List[PendingAgentJson]]
    agents.map(a => (a.agent_number, a.account_ids)) shouldBe List(("A-5", List("acc-9")))
  }
}

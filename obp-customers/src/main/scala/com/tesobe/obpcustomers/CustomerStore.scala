package com.tesobe.obpcustomers

import com.openbankproject.commons.dto.CustomerLinkCommons
import com.openbankproject.commons.model._
import com.openbankproject.commons.model.enums.CustomerAttributeType
import com.openbankproject.commons.util.JsonSerializers
import com.tesobe.obpservicekit.{Database, DocumentTable, Documents, Refused}
import org.json4s.Formats

import java.text.SimpleDateFormat
import java.util.{Date, TimeZone, UUID}
import scala.util.{Random, Try}

/** A customer as this service stores it: the customer and when it last changed, for the date filters. */
case class CustomerRecord(customer: CustomerCommons, updatedAt: Date)

/** A message to a customer as this service stores it. */
case class MessageRecord(message: CustomerMessageCommons, customerId: String, bankId: String)

/** The filters and paging of the customer lists, as the connector sends them. */
/** Whether a customer is an agent. In OBP-API every new customer is a pending agent that is not confirmed. */
case class AgentFlagsRecord(isPendingAgent: Boolean, isConfirmedAgent: Boolean)

case class ListParams(limit: Int, offset: Int, fromDate: String, toDate: String)

object CustomerStore {
  val Customers = DocumentTable("customers", List("bank_id", "customer_number", "parent_customer_id", "customer_type"))
  val Attributes = DocumentTable("customer_attributes", List("bank_id", "customer_id"))
  val Addresses = DocumentTable("customer_addresses", List("customer_id"))
  val AccountLinks = DocumentTable("customer_account_links", List("customer_id", "bank_id", "account_id"))
  val Links = DocumentTable("customer_links", List("bank_id", "customer_id", "other_customer_id"))
  val Messages = DocumentTable("customer_messages", List("customer_id", "bank_id"))
  /** The two agent flags of a customer, under the customer id. A customer without a record has the flags of a new customer. */
  val AgentFlags = DocumentTable("agent_flags", Nil)
  val schema: Seq[String] = Seq(Customers, Attributes, Addresses, AccountLinks, Links, Messages, AgentFlags).flatMap(_.ddl)

  val CustomerNotFoundByCustomerId = "OBP-30046: Customer not found. Please specify a valid value for CUSTOMER_ID."
  val CustomerNumberAlreadyExists = "OBP-30006: Customer Number already exists. Please specify a different value for BANK_ID or CUSTOMER_NUMBER."
  val CustomerAttributeNotFound = "OBP-30069: Customer Attribute not found. Please specify a valid value for CUSTOMER_ATTRIBUTE_ID."
  val CustomerAddressNotFound = "OBP-30310: Customer's Address not found by CUSTOMER_ADDRESS_ID. "
  val CustomerAccountLinkNotFound = "OBP-30204: Customer Account Link not found"
  val CustomerLinkNotFound = "OBP-30147: Customer Link not found. Please specify a valid value for CUSTOMER_LINK_ID."

  /** The date format of the connector's fromDate and toDate. */
  private def parseDate(text: String): Option[Date] = Try {
    val format = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
    format.setTimeZone(TimeZone.getTimeZone("UTC"))
    format.parse(text)
  }.toOption

  /** SQL LIKE as OBP-API's mapper uses it: % is any text, _ is one character. */
  def like(pattern: String, value: String): Boolean = {
    val regex = Option(pattern).getOrElse("").flatMap {
      case '%' => ".*"
      case '_' => "."
      case c => java.util.regex.Pattern.quote(c.toString)
    }
    Option(value).exists(_.matches(regex))
  }

  def page(records: List[CustomerRecord], p: ListParams): List[CustomerCommons] = {
    val from = parseDate(p.fromDate)
    val to = parseDate(p.toDate)
    records.filter(r => from.forall(d => !r.updatedAt.before(d)) && to.forall(d => !r.updatedAt.after(d)))
      .drop(math.max(p.offset, 0)).take(if (p.limit > 0) p.limit else Int.MaxValue).map(_.customer)
  }
}

/** The fields of a new customer. */
case class NewCustomer(bankId: String, number: String, legalName: String, mobileNumber: String, email: String, faceImage: CustomerFaceImageTrait,
                       dateOfBirth: Date, relationshipStatus: String, dependents: Int, dobOfDependents: List[Date],
                       highestEducationAttained: String, employmentStatus: String, kycStatus: Boolean, lastOkDate: Date,
                       creditRating: Option[CreditRatingTrait], creditLimit: Option[AmountOfMoneyTrait], title: String, branchId: String,
                       nameSuffix: String, customerType: Option[String], parentCustomerId: Option[String])

/** The customers of the banks and everything that hangs off a customer. */
class CustomerStore(db: Database, now: () => Date = () => new Date()) {
  import CustomerStore._
  private implicit val formats: Formats = JsonSerializers.nullTolerateFormats
  private val documents = new Documents(db)

  // ---- customers

  private def save(c: CustomerCommons): CustomerCommons = {
    documents.put(Customers, c.customerId, Map("bank_id" -> c.bankId, "customer_number" -> c.number,
      "parent_customer_id" -> c.parentCustomerId.orNull, "customer_type" -> c.customerType.orNull), CustomerRecord(c, now()))
    c
  }

  private def records(filter: (String, String)*): List[CustomerRecord] = documents.find[CustomerRecord](Customers, filter: _*)

  def customer(id: String): Option[CustomerCommons] = documents.get[CustomerRecord](Customers, id).map(_.customer)

  def numberAvailable(bankId: String, number: String): Boolean = records("bank_id" -> bankId, "customer_number" -> number).isEmpty

  /** Creates a customer. A number already used at the bank is refused, as the unique index does in OBP-API. */
  def create(n: NewCustomer): CustomerCommons = {
    if (!numberAvailable(n.bankId, n.number)) throw new Refused(400, CustomerNumberAlreadyExists)
    save(CustomerCommons(UUID.randomUUID().toString, n.bankId, n.number, n.legalName, n.mobileNumber, n.email,
      CustomerFaceImage(n.faceImage.date, n.faceImage.url), n.dateOfBirth, n.relationshipStatus, Integer.valueOf(n.dependents),
      Option(n.dobOfDependents).getOrElse(Nil), n.highestEducationAttained, n.employmentStatus,
      CreditRating(n.creditRating.map(_.rating).getOrElse(""), n.creditRating.map(_.source).getOrElse("")),
      CreditLimit(n.creditLimit.map(_.currency).getOrElse(""), n.creditLimit.map(_.amount).getOrElse("")),
      java.lang.Boolean.valueOf(n.kycStatus), n.lastOkDate, n.title, n.branchId, n.nameSuffix,
      Some(n.customerType.getOrElse("")), Some(n.parentCustomerId.getOrElse(""))))
  }

  /** A number for a customer created without one, as OBP-API makes it. */
  def randomNumber(): String = Random.nextInt(Integer.MAX_VALUE).toString

  def update(id: String)(change: CustomerCommons => CustomerCommons): Option[CustomerCommons] = customer(id).map(c => save(change(c)))

  def atBank(bankId: String, p: ListParams): List[CustomerCommons] = page(records("bank_id" -> bankId), p)
  def atAllBanks(p: ListParams): List[CustomerCommons] = page(records(), p)
  def byTypes(bankId: String, types: List[String], p: ListParams): List[CustomerCommons] =
    page(records("bank_id" -> bankId).filter(r => r.customer.customerType.exists(types.contains)), p)
  def byParent(bankId: String, parentId: String): List[CustomerCommons] =
    records("bank_id" -> bankId, "parent_customer_id" -> parentId).map(_.customer)
  def byNumber(bankId: String, number: String): Option[CustomerCommons] =
    records("bank_id" -> bankId, "customer_number" -> number).headOption.map(_.customer)
  def byIds(ids: List[String]): List[CustomerCommons] = ids.distinct.flatMap(customer)
  def byPhone(bankId: String, pattern: String): List[CustomerCommons] =
    records("bank_id" -> bankId).map(_.customer).filter(c => like(pattern, c.mobileNumber))
  def byLegalName(bankId: String, pattern: String): List[CustomerCommons] =
    records("bank_id" -> bankId).map(_.customer).filter(c => like(pattern, c.legalName))

  // ---- attributes

  def attribute(id: String): Option[CustomerAttributeCommons] = documents.get[CustomerAttributeCommons](Attributes, id)
  def attributes(bankId: String, customerId: String): List[CustomerAttributeCommons] =
    documents.find[CustomerAttributeCommons](Attributes, "bank_id" -> bankId, "customer_id" -> customerId)

  def saveAttribute(bankId: BankId, customerId: CustomerId, id: Option[String], name: String, attributeType: CustomerAttributeType.Value,
                    value: String): CustomerAttributeCommons = {
    if (id.exists(attribute(_).isEmpty)) throw new Refused(404, CustomerAttributeNotFound)
    val saved = CustomerAttributeCommons(bankId, customerId, id.getOrElse(UUID.randomUUID().toString), attributeType, name, value)
    documents.put(Attributes, saved.customerAttributeId, Map("bank_id" -> bankId.value, "customer_id" -> customerId.value), saved)
    saved
  }

  def deleteAttribute(id: String): Boolean = documents.delete(Attributes, id)

  /**
    * The ids of the customers of the bank with an attribute that matches one of the pairs: the
    * name and one of the values. One id for each matching attribute, as OBP-API answers.
    */
  def customerIdsByAttributes(bankId: String, nameValues: Map[String, List[String]]): List[String] = {
    val all = documents.find[CustomerAttributeCommons](Attributes, "bank_id" -> bankId)
    val matching = if (nameValues.isEmpty) all
      else all.filter(a => nameValues.exists { case (name, values) => a.name == name && values.contains(a.value) })
    matching.map(_.customerId.value)
  }

  // ---- addresses

  def address(id: String): Option[CustomerAddressCommons] = documents.get[CustomerAddressCommons](Addresses, id)
  def addresses(customerId: String): List[CustomerAddressCommons] = documents.find[CustomerAddressCommons](Addresses, "customer_id" -> customerId)

  def saveAddress(id: Option[String], customerId: Option[String], line1: String, line2: String, line3: String, city: String, county: String,
                  state: String, postcode: String, countryCode: String, tags: String, status: String): CustomerAddressCommons = {
    val (addressId, owner, inserted) = id match {
      case Some(existing) =>
        val a = address(existing).getOrElse(throw new Refused(404, CustomerAddressNotFound))
        (existing, a.customerId, a.insertDate)
      case None =>
        val c = customerId.flatMap(customer).getOrElse(throw new Refused(404, CustomerNotFoundByCustomerId))
        (UUID.randomUUID().toString, c.customerId, now())
    }
    val saved = CustomerAddressCommons(owner, addressId, line1, line2, line3, city, county, state, postcode, countryCode, status, tags, inserted)
    documents.put(Addresses, addressId, Map("customer_id" -> owner), saved)
    saved
  }

  def deleteAddress(id: String): Boolean =
    if (address(id).isEmpty) throw new Refused(404, CustomerAddressNotFound) else documents.delete(Addresses, id)

  // ---- links between customers and accounts

  def accountLink(id: String): Option[CustomerAccountLinkTraitCommons] = documents.get[CustomerAccountLinkTraitCommons](AccountLinks, id)
  def accountLinks(filter: (String, String)*): List[CustomerAccountLinkTraitCommons] =
    documents.find[CustomerAccountLinkTraitCommons](AccountLinks, filter: _*)

  def saveAccountLink(link: CustomerAccountLinkTraitCommons): CustomerAccountLinkTraitCommons = {
    documents.put(AccountLinks, link.customerAccountLinkId,
      Map("customer_id" -> link.customerId, "bank_id" -> link.bankId, "account_id" -> link.accountId), link)
    link
  }

  def deleteAccountLink(id: String): Boolean =
    if (accountLink(id).isEmpty) throw new Refused(404, CustomerAccountLinkNotFound) else documents.delete(AccountLinks, id)

  // ---- links between customers

  def link(id: String): Option[CustomerLinkCommons] = documents.get[CustomerLinkCommons](Links, id)
  def links(filter: (String, String)*): List[CustomerLinkCommons] = documents.find[CustomerLinkCommons](Links, filter: _*)

  def saveLink(l: CustomerLinkCommons): CustomerLinkCommons = {
    documents.put(Links, l.customerLinkId, Map("bank_id" -> l.bankId, "customer_id" -> l.customerId, "other_customer_id" -> l.otherCustomerId), l)
    l
  }

  def deleteLink(id: String): Boolean =
    if (link(id).isEmpty) throw new Refused(404, CustomerLinkNotFound) else documents.delete(Links, id)

  // ---- messages

  def addMessage(customerId: String, bankId: String, transport: String, message: String, fromDepartment: String, fromPerson: String): CustomerMessageCommons = {
    val saved = CustomerMessageCommons(UUID.randomUUID().toString, now(), message, fromDepartment, fromPerson, Option(transport).filter(_.nonEmpty))
    documents.put(Messages, saved.messageId, Map("customer_id" -> customerId, "bank_id" -> bankId), MessageRecord(saved, customerId, bankId))
    saved
  }

  /** The messages to a customer at a bank, newest first, as in OBP-API. */
  def messages(customerId: String, bankId: String): List[CustomerMessageCommons] =
    documents.find[MessageRecord](Messages, "customer_id" -> customerId, "bank_id" -> bankId).map(_.message).reverse

  // ---- agents
  // An agent is a customer with two flags, as in OBP-API: an agent's id is its customer id, its number is the
  // customer number, and its links to accounts are customer account links with the relationship Owner.

  private def flags(customerId: String): AgentFlagsRecord =
    documents.get[AgentFlagsRecord](AgentFlags, customerId).getOrElse(AgentFlagsRecord(isPendingAgent = true, isConfirmedAgent = false))

  def agentOf(c: CustomerCommons): AgentCommons = {
    val f = flags(c.customerId)
    AgentCommons(c.customerId, c.bankId, c.number, c.legalName, c.mobileNumber, f.isConfirmedAgent, f.isPendingAgent)
  }

  def agent(id: String): Option[AgentCommons] = customer(id).map(agentOf)
  def agentByNumber(bankId: String, number: String): Option[AgentCommons] = byNumber(bankId, number).map(agentOf)
  def agents(bankId: String, p: ListParams): List[AgentCommons] = atBank(bankId, p).map(agentOf)

  /** A new agent is a customer with only these fields set, pending and not confirmed. */
  def createAgent(bankId: String, legalName: String, mobileNumber: String, number: String): AgentCommons =
    agentOf(create(NewCustomer(bankId, number, legalName, mobileNumber, "", CustomerFaceImage(null, ""), null, "", 0, Nil, "", "",
      kycStatus = false, null, None, None, "", "", "", None, None)))

  def updateAgentStatus(id: String, isPendingAgent: Boolean, isConfirmedAgent: Boolean): Option[AgentCommons] =
    customer(id).map { c =>
      documents.put(AgentFlags, id, Map.empty, AgentFlagsRecord(isPendingAgent, isConfirmedAgent))
      agentOf(c)
    }
}

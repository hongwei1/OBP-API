package com.tesobe.obpcards

import com.openbankproject.commons.model._
import com.openbankproject.commons.model.enums.CardAttributeType
import com.openbankproject.commons.util.JsonSerializers
import com.tesobe.obpservicekit.{Database, DocumentTable, Documents, Refused}
import org.json4s.Formats

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.{Date, UUID}

/** A pin reset as it is stored: the reason is kept by its name. */
case class PinResetRecord(date: Date, reason: String)

/**
  * A card as this service stores it. The card's account is kept by its id only; OBP-API owns the
  * accounts and fills in the account when it reads a card. The CVV is kept only as its SHA-256 hash.
  */
case class CardRecord(cardId: String, bankId: String, bankCardNumber: String, cardType: String, nameOnCard: String, issueNumber: String,
                      serialNumber: String, validFrom: Date, expires: Date, enabled: Boolean, cancelled: Boolean, onHotList: Boolean,
                      technology: String, networks: List[String], allows: List[String], accountId: String,
                      replacementDate: Option[Date], replacementReason: Option[String], pinResets: List[PinResetRecord],
                      collected: Option[Date], posted: Option[Date], customerId: String, cvvHash: String, brand: String)

/** The fields of a card that a create or an update sets. */
case class CardFields(bankCardNumber: String, nameOnCard: String, cardType: String, issueNumber: String, serialNumber: String,
                      validFrom: Date, expires: Date, enabled: Boolean, cancelled: Boolean, onHotList: Boolean, technology: String,
                      networks: List[String], allows: List[String], accountId: String, bankId: String,
                      replacement: Option[CardReplacementInfo], pinResets: List[PinResetInfo], collected: Option[CardCollectionInfo],
                      posted: Option[CardPostedInfo], customerId: String)

object CardStore {
  val Cards = DocumentTable("cards", List("bank_id", "card_number", "serial_number", "account_id", "customer_id"))
  val Attributes = DocumentTable("card_attributes", List("card_id"))
  val schema: Seq[String] = Cards.ddl ++ Attributes.ddl

  val CardNotFound = "OBP-30059: This Card can not be found for the user "
  val CardAlreadyExists = "OBP-30060: Card already exists. Please specify different values for bankId, card_number and issueNumber."
  val CardAttributeNotFound = "OBP-30061: Card Attribute not found. Please specify a valid value for CARD_ATTRIBUTE_ID."

  def sha256(value: String): String =
    MessageDigest.getInstance("SHA-256").digest(Option(value).getOrElse("").getBytes(StandardCharsets.UTF_8)).map("%02x".format(_)).mkString

  /** The account of a card, with its ids only. OBP-API replaces it with the account it owns. */
  def accountStub(bankId: String, accountId: String): BankAccountCommons =
    BankAccountCommons(AccountId(accountId), "", BigDecimal(0), "", "", "", "", BankId(bankId), new Date(0), "", Nil, Nil, "")

  def toCard(r: CardRecord): PhysicalCard = PhysicalCard(
    cardId = r.cardId, bankId = r.bankId, bankCardNumber = r.bankCardNumber, cardType = r.cardType, nameOnCard = r.nameOnCard,
    issueNumber = r.issueNumber, serialNumber = r.serialNumber, validFrom = r.validFrom, expires = r.expires, enabled = r.enabled,
    cancelled = r.cancelled, onHotList = r.onHotList, technology = r.technology, networks = r.networks,
    allows = r.allows.filter(_.nonEmpty).map(CardAction.valueOf), account = accountStub(r.bankId, r.accountId),
    replacement = for { date <- r.replacementDate; reason <- r.replacementReason } yield CardReplacementInfo(date, CardReplacementReason.valueOf(reason)),
    pinResets = r.pinResets.map(p => PinResetInfo(p.date, PinResetReason.valueOf(p.reason))),
    collected = r.collected.map(CardCollectionInfo(_)), posted = r.posted.map(CardPostedInfo(_)), customerId = r.customerId,
    cvv = Some(r.cvvHash), brand = Some(r.brand))

  /** The same card in the shape getPhysicalCardByCardNumber answers with. */
  def toCardCommons(r: CardRecord): PhysicalCardTraitCommons = {
    val c = toCard(r)
    PhysicalCardTraitCommons(c.cardId, c.bankId, c.bankCardNumber, c.cardType, c.nameOnCard, c.issueNumber, c.serialNumber, c.validFrom,
      c.expires, c.enabled, c.cancelled, c.onHotList, c.technology, c.networks, c.allows, c.account, c.replacement, c.pinResets,
      c.collected, c.posted, c.customerId, c.cvv, c.brand)
  }
}

/** The physical cards of the banks and the attributes of the cards. */
class CardStore(db: Database) {
  import CardStore._
  private implicit val formats: Formats = JsonSerializers.nullTolerateFormats
  private val documents = new Documents(db)

  private def keys(r: CardRecord) = Map("bank_id" -> r.bankId, "card_number" -> r.bankCardNumber, "serial_number" -> r.serialNumber,
    "account_id" -> r.accountId, "customer_id" -> r.customerId)

  private def record(cardId: String, f: CardFields, cvvHash: String, brand: String) = CardRecord(cardId, f.bankId, f.bankCardNumber,
    f.cardType, f.nameOnCard, f.issueNumber, f.serialNumber, f.validFrom, f.expires, f.enabled, f.cancelled, f.onHotList, f.technology,
    f.networks, f.allows, f.accountId, f.replacement.map(_.requestedDate).filter(_ != null),
    f.replacement.flatMap(r => Option(r.reasonRequested)).map(_.toString), f.pinResets.map(p => PinResetRecord(p.requestedDate, p.reasonRequested.toString)),
    f.collected.flatMap(c => Option(c.date)), f.posted.flatMap(p => Option(p.date)), f.customerId, cvvHash, brand)

  def card(bankId: String, cardId: String): Option[CardRecord] = documents.get[CardRecord](Cards, cardId).filter(_.bankId == bankId)

  def cardByNumber(bankCardNumber: String): Option[CardRecord] = documents.find[CardRecord](Cards, "card_number" -> bankCardNumber).headOption

  /** Creates a card. A card with the same number and serial number at the bank is refused, as in OBP-API. */
  def create(f: CardFields, cvv: String, brand: String): CardRecord = {
    if (documents.find[CardRecord](Cards, "bank_id" -> f.bankId, "card_number" -> f.bankCardNumber, "serial_number" -> f.serialNumber).nonEmpty)
      throw new Refused(400, s"$CardAlreadyExists Current BankId(${f.bankId}), bankCardNumber(${f.bankCardNumber}) and serialNumber(${f.serialNumber})")
    val saved = record(UUID.randomUUID().toString, f, sha256(cvv), Option(brand).getOrElse(""))
    documents.put(Cards, saved.cardId, keys(saved), saved)
    saved
  }

  /** Updates a card. It keeps its CVV and brand, which an update does not set. */
  def update(cardId: String, f: CardFields): CardRecord = {
    val existing = card(f.bankId, cardId).getOrElse(throw new Refused(400, s"$CardNotFound Current BankId(${f.bankId}) and CardId($cardId) "))
    val saved = record(cardId, f, existing.cvvHash, existing.brand)
    documents.put(Cards, cardId, keys(saved), saved)
    saved
  }

  def delete(bankId: String, cardId: String): Boolean = card(bankId, cardId).exists(_ => documents.delete(Cards, cardId))

  def cardsAtBank(bankId: String, customerId: Option[String], accountId: Option[String]): List[CardRecord] = {
    val filter = List(Some("bank_id" -> bankId), customerId.map("customer_id" -> _), accountId.map("account_id" -> _)).flatten
    documents.find[CardRecord](Cards, filter: _*)
  }

  def cardsOfAccounts(accounts: List[BankIdAccountId]): List[CardRecord] =
    accounts.distinct.flatMap(a => documents.find[CardRecord](Cards, "bank_id" -> a.bankId.value, "account_id" -> a.accountId.value))

  // ---- attributes

  def attribute(id: String): Option[CardAttributeCommons] = documents.get[CardAttributeCommons](Attributes, id)

  def attributes(cardId: String): List[CardAttributeCommons] = documents.find[CardAttributeCommons](Attributes, "card_id" -> cardId)

  def saveAttribute(bankId: Option[BankId], cardId: Option[String], id: Option[String], name: String, attributeType: CardAttributeType.Value,
                    value: String): CardAttributeCommons = {
    if (id.exists(attribute(_).isEmpty)) throw new Refused(404, CardAttributeNotFound)
    val saved = CardAttributeCommons(bankId, cardId, Some(id.getOrElse(UUID.randomUUID().toString)), name, attributeType, value)
    documents.put(Attributes, saved.cardAttributeId.get, Map("card_id" -> cardId.orNull), saved)
    saved
  }

  def deleteAttribute(id: String): Boolean = documents.delete(Attributes, id)
}

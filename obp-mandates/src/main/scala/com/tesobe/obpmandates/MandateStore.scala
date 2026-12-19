package com.tesobe.obpmandates

import com.openbankproject.commons.dto.{MandateCommons, MandateProvisionCommons, SignatoryPanelCommons}
import com.openbankproject.commons.model.{DirectDebitTraitCommons, StandingOrderTraitCommons}
import com.openbankproject.commons.util.JsonSerializers
import com.tesobe.obpservicekit.{Database, DocumentTable, Documents}
import org.json4s.Formats

import java.util.{Date, UUID}

object MandateStore {
  val Mandates = DocumentTable("mandates", List("bank_id", "account_id"))
  val Provisions = DocumentTable("mandate_provisions", List("mandate_id"))
  val Panels = DocumentTable("signatory_panels", List("mandate_id"))
  val StandingOrders = DocumentTable("standing_orders", List("bank_id", "account_id", "customer_id", "user_id"))
  val DirectDebits = DocumentTable("direct_debits", List("bank_id", "account_id", "customer_id", "user_id"))
  val schema: Seq[String] = List(Mandates, Provisions, Panels, StandingOrders, DirectDebits).flatMap(_.ddl)
}

/**
  * Mandates with their provisions and signatory panels, and the standing orders and direct debits
  * of the accounts. The order of every list is the order OBP-API gave: mandates by last change,
  * newest first; provisions by their sort order; panels by name.
  */
class MandateStore(db: Database) {
  import MandateStore._
  private implicit val formats: Formats = JsonSerializers.nullTolerateFormats
  private val documents = new Documents(db)
  private def newId() = UUID.randomUUID().toString

  // ---- mandates

  def mandate(mandateId: String): Option[MandateCommons] = documents.get[MandateCommons](Mandates, mandateId)

  /** Saves a new mandate or a changed one. The time of the save orders the list of mandates. */
  def saveMandate(m: MandateCommons): MandateCommons = {
    documents.put(Mandates, m.mandateId, Map("bank_id" -> m.bankId, "account_id" -> m.accountId), m)
    m
  }

  def createMandate(m: MandateCommons): MandateCommons = saveMandate(m.copy(mandateId = newId()))

  def mandates(bankId: String, accountId: String): List[MandateCommons] =
    documents.find[MandateCommons](Mandates, "bank_id" -> bankId, "account_id" -> accountId).reverse

  def activeMandates(bankId: String, accountId: String): List[MandateCommons] = mandates(bankId, accountId).filter(_.status == "ACTIVE")

  def deleteMandate(mandateId: String): Boolean = documents.delete(Mandates, mandateId)

  // ---- provisions

  def provision(provisionId: String): Option[MandateProvisionCommons] = documents.get[MandateProvisionCommons](Provisions, provisionId)

  def saveProvision(p: MandateProvisionCommons): MandateProvisionCommons = {
    documents.put(Provisions, p.provisionId, Map("mandate_id" -> p.mandateId), p)
    p
  }

  def createProvision(p: MandateProvisionCommons): MandateProvisionCommons = saveProvision(p.copy(provisionId = newId()))

  def provisions(mandateId: String): List[MandateProvisionCommons] =
    documents.find[MandateProvisionCommons](Provisions, "mandate_id" -> mandateId).sortBy(_.sortOrder)

  def deleteProvision(provisionId: String): Boolean = documents.delete(Provisions, provisionId)

  // ---- signatory panels

  def panel(panelId: String): Option[SignatoryPanelCommons] = documents.get[SignatoryPanelCommons](Panels, panelId)

  def savePanel(p: SignatoryPanelCommons): SignatoryPanelCommons = {
    documents.put(Panels, p.panelId, Map("mandate_id" -> p.mandateId), p)
    p
  }

  def createPanel(p: SignatoryPanelCommons): SignatoryPanelCommons = savePanel(p.copy(panelId = newId()))

  def panels(mandateId: String): List[SignatoryPanelCommons] =
    documents.find[SignatoryPanelCommons](Panels, "mandate_id" -> mandateId).sortBy(_.panelName)

  def deletePanel(panelId: String): Boolean = documents.delete(Panels, panelId)

  // ---- standing orders and direct debits

  /** A new standing order is active. OBP-API rounds the amount to the currency before it is sent. */
  def createStandingOrder(bankId: String, accountId: String, customerId: String, userId: String, counterpartyId: String,
                          amountValue: BigDecimal, amountCurrency: String, whenFrequency: String, whenDetail: String,
                          dateSigned: Date, dateStarts: Date, dateExpires: Option[Date]): StandingOrderTraitCommons = {
    val order = StandingOrderTraitCommons(newId(), bankId, accountId, customerId, userId, counterpartyId, amountValue, amountCurrency,
      whenFrequency, whenDetail, dateSigned, null, dateStarts, dateExpires.orNull, active = true)
    documents.put(StandingOrders, order.standingOrderId,
      Map("bank_id" -> bankId, "account_id" -> accountId, "customer_id" -> customerId, "user_id" -> userId), order)
    order
  }

  def standingOrders(bankId: String, accountId: String): List[StandingOrderTraitCommons] =
    documents.find[StandingOrderTraitCommons](StandingOrders, "bank_id" -> bankId, "account_id" -> accountId)

  /** A new direct debit is active. */
  def createDirectDebit(bankId: String, accountId: String, customerId: String, userId: String, counterpartyId: String,
                        dateSigned: Date, dateStarts: Date, dateExpires: Option[Date]): DirectDebitTraitCommons = {
    val debit = DirectDebitTraitCommons(newId(), bankId, accountId, customerId, userId, counterpartyId, dateSigned, null,
      dateStarts, dateExpires.orNull, active = true)
    documents.put(DirectDebits, debit.directDebitId,
      Map("bank_id" -> bankId, "account_id" -> accountId, "customer_id" -> customerId, "user_id" -> userId), debit)
    debit
  }

  def directDebits(bankId: String, accountId: String): List[DirectDebitTraitCommons] =
    documents.find[DirectDebitTraitCommons](DirectDebits, "bank_id" -> bankId, "account_id" -> accountId)
}

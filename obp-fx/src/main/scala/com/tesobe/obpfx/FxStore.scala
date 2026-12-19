package com.tesobe.obpfx

import com.openbankproject.commons.model.{BankId, FXRateCommons}
import com.openbankproject.commons.util.JsonSerializers
import com.tesobe.obpservicekit.{Database, DocumentTable, Documents}
import org.json4s.Formats

import java.util.Date

object FxStore {
  val Rates = DocumentTable("fx_rates", List("bank_id", "from_currency", "to_currency"))
  val schema: Seq[String] = Rates.ddl
}

/** The exchange rates of the banks: one rate per bank and ordered pair of currencies. */
class FxStore(db: Database) {
  import FxStore._
  private implicit val formats: Formats = JsonSerializers.nullTolerateFormats
  private val documents = new Documents(db)

  private def id(bankId: String, from: String, to: String) = s"$bankId/$from/$to"

  /**
    * The rate from one currency to another. When only the opposite pair is stored, that rate is
    * given as it is stored, as in OBP-API.
    */
  def rate(bankId: String, from: String, to: String): Option[FXRateCommons] =
    documents.get[FXRateCommons](Rates, id(bankId, from, to)).orElse(documents.get[FXRateCommons](Rates, id(bankId, to, from)))

  def save(bankId: String, from: String, to: String, conversionValue: Double, inverseConversionValue: Double, effectiveDate: Date): FXRateCommons = {
    val saved = FXRateCommons(BankId(bankId), from, to, conversionValue, inverseConversionValue, effectiveDate)
    documents.put(Rates, id(bankId, from, to), Map("bank_id" -> bankId, "from_currency" -> from, "to_currency" -> to), saved)
    saved
  }

  def rates(bankId: String): List[FXRateCommons] = documents.find[FXRateCommons](Rates, "bank_id" -> bankId)

  /** Every currency that a rate of the bank converts from or to. */
  def currencies(bankId: String): List[String] = {
    val all = rates(bankId)
    (all.map(_.fromCurrencyCode) ::: all.map(_.toCurrencyCode)).distinct
  }
}

package com.tesobe.obpkyc

import com.openbankproject.commons.model._
import com.tesobe.obpservicekit.{Database, Refused}

import java.sql.{PreparedStatement, ResultSet, Timestamp}
import java.util.{Date, UUID}

/** Thrown when an id is already used by another customer. The message is the one OBP-API uses. */
class IdAlreadyUsed(message: String) extends Refused(400, message)

/**
  * Reads and writes the KYC tables. It behaves as the local store in OBP-API does
  * (MappedKycChecksProvider and the others), so an endpoint answers the same with either.
  */
class KycStore(db: Database) {
  import Database.{query, update}

  private def timestamp(date: Date): Timestamp = if (date == null) null else new Timestamp(date.getTime)
  private def date(rs: ResultSet, column: String): Date = Option(rs.getTimestamp(column)).map(t => new Date(t.getTime)).orNull
  private def now: Timestamp = new Timestamp(System.currentTimeMillis())
  private def text(value: String): String = if (value == null) "" else value

  private def bindAll(ps: PreparedStatement, values: Any*): Unit =
    values.zipWithIndex.foreach {
      case (v: String, i) => ps.setString(i + 1, v)
      case (v: Boolean, i) => ps.setBoolean(i + 1, v)
      case (v: Timestamp, i) => ps.setTimestamp(i + 1, v)
      case (null, i) => ps.setTimestamp(i + 1, null)
      case (other, _) => throw new IllegalArgumentException(s"No binding for $other")
    }

  /** The bank and the customer that own the row with this id, if there is one. */
  private def ownerOf(conn: java.sql.Connection, table: String, id: String): Option[(String, String)] =
    query(conn, s"SELECT bank_id, customer_id FROM $table WHERE id = ?")(_.setString(1, id))(rs => (rs.getString(1), rs.getString(2))).headOption

  // ---- KYC checks

  private def checkOf(rs: ResultSet) = KycCheckCommons(
    bankId = rs.getString("bank_id"), customerId = rs.getString("customer_id"), idKycCheck = rs.getString("id"),
    customerNumber = rs.getString("customer_number"), date = date(rs, "check_date"), how = rs.getString("how"),
    staffUserId = rs.getString("staff_user_id"), staffName = rs.getString("staff_name"),
    satisfied = rs.getBoolean("satisfied"), comments = rs.getString("comments"))

  def checks(customerId: String): List[KycCheckCommons] = db.withConnection { conn =>
    query(conn, "SELECT * FROM kyc_checks WHERE customer_id = ? ORDER BY updated_at DESC, id")(_.setString(1, customerId))(checkOf)
  }

  def saveCheck(check: KycCheckCommons): KycCheckCommons = db.inTransaction { conn =>
    update(conn, "DELETE FROM kyc_checks WHERE id = ?")(_.setString(1, check.idKycCheck))
    update(conn,
      """INSERT INTO kyc_checks (id, bank_id, customer_id, customer_number, check_date, how, staff_user_id, staff_name, satisfied, comments, updated_at)
        |VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""".stripMargin)(bindAll(_, check.idKycCheck, check.bankId, check.customerId,
      text(check.customerNumber), timestamp(check.date), text(check.how), text(check.staffUserId), text(check.staffName),
      check.satisfied, text(check.comments), now))
    check
  }

  // ---- KYC documents

  private def documentOf(rs: ResultSet) = KycDocumentCommons(
    bankId = rs.getString("bank_id"), customerId = rs.getString("customer_id"), idKycDocument = rs.getString("id"),
    customerNumber = rs.getString("customer_number"), `type` = rs.getString("document_type"), number = rs.getString("document_number"),
    issueDate = date(rs, "issue_date"), issuePlace = rs.getString("issue_place"), expiryDate = date(rs, "expiry_date"))

  def documents(customerId: String): List[KycDocumentCommons] = db.withConnection { conn =>
    query(conn, "SELECT * FROM kyc_documents WHERE customer_id = ? ORDER BY updated_at DESC, id")(_.setString(1, customerId))(documentOf)
  }

  def saveDocument(document: KycDocumentCommons): KycDocumentCommons = db.inTransaction { conn =>
    if (ownerOf(conn, "kyc_documents", document.idKycDocument).exists(_ != (document.bankId, document.customerId)))
      throw new IdAlreadyUsed(KycStore.KycDocumentIdAlreadyUsed)
    update(conn, "DELETE FROM kyc_documents WHERE id = ?")(_.setString(1, document.idKycDocument))
    update(conn,
      """INSERT INTO kyc_documents (id, bank_id, customer_id, customer_number, document_type, document_number, issue_date, issue_place, expiry_date, updated_at)
        |VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""".stripMargin)(bindAll(_, document.idKycDocument, document.bankId, document.customerId,
      text(document.customerNumber), text(document.`type`), text(document.number), timestamp(document.issueDate),
      text(document.issuePlace), timestamp(document.expiryDate), now))
    document
  }

  // ---- KYC media

  private def mediaOf(rs: ResultSet) = KycMediaCommons(
    bankId = rs.getString("bank_id"), customerId = rs.getString("customer_id"), idKycMedia = rs.getString("id"),
    customerNumber = rs.getString("customer_number"), `type` = rs.getString("media_type"), url = rs.getString("url"),
    date = date(rs, "media_date"), relatesToKycDocumentId = rs.getString("relates_to_kyc_document_id"),
    relatesToKycCheckId = rs.getString("relates_to_kyc_check_id"))

  def medias(customerId: String): List[KycMediaCommons] = db.withConnection { conn =>
    query(conn, "SELECT * FROM kyc_medias WHERE customer_id = ? ORDER BY updated_at DESC, id")(_.setString(1, customerId))(mediaOf)
  }

  def saveMedia(media: KycMediaCommons): KycMediaCommons = db.inTransaction { conn =>
    if (ownerOf(conn, "kyc_medias", media.idKycMedia).exists(_ != (media.bankId, media.customerId)))
      throw new IdAlreadyUsed(KycStore.KycMediaIdAlreadyUsed)
    update(conn, "DELETE FROM kyc_medias WHERE id = ?")(_.setString(1, media.idKycMedia))
    update(conn,
      """INSERT INTO kyc_medias (id, bank_id, customer_id, customer_number, media_type, url, media_date, relates_to_kyc_document_id, relates_to_kyc_check_id, updated_at)
        |VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""".stripMargin)(bindAll(_, media.idKycMedia, media.bankId, media.customerId,
      text(media.customerNumber), text(media.`type`), text(media.url), timestamp(media.date),
      text(media.relatesToKycDocumentId), text(media.relatesToKycCheckId), now))
    media
  }

  // ---- KYC statuses: one for each customer of a bank

  private def statusOf(rs: ResultSet) = KycStatusCommons(
    bankId = rs.getString("bank_id"), customerId = rs.getString("customer_id"), customerNumber = rs.getString("customer_number"),
    ok = rs.getBoolean("ok"), date = date(rs, "status_date"))

  def statuses(customerId: String): List[KycStatusCommons] = db.withConnection { conn =>
    query(conn, "SELECT * FROM kyc_statuses WHERE customer_id = ? ORDER BY updated_at DESC, bank_id")(_.setString(1, customerId))(statusOf)
  }

  def saveStatus(status: KycStatusCommons): KycStatusCommons = db.inTransaction { conn =>
    update(conn, "DELETE FROM kyc_statuses WHERE bank_id = ? AND customer_id = ?")(bindAll(_, status.bankId, status.customerId))
    update(conn,
      "INSERT INTO kyc_statuses (bank_id, customer_id, customer_number, ok, status_date, updated_at) VALUES (?, ?, ?, ?, ?, ?)")(
      bindAll(_, status.bankId, status.customerId, text(status.customerNumber), status.ok, timestamp(status.date), now))
    status
  }

  // ---- Tax residences

  private def taxResidenceOf(rs: ResultSet) = TaxResidenceCommons(
    customerId = rs.getString("customer_id"), taxResidenceId = rs.getString("tax_residence_id"),
    domain = rs.getString("domain"), taxNumber = rs.getString("tax_number"))

  def taxResidences(customerId: String): List[TaxResidenceCommons] = db.withConnection { conn =>
    query(conn, "SELECT * FROM tax_residences WHERE customer_id = ? ORDER BY domain, tax_number")(_.setString(1, customerId))(taxResidenceOf)
  }

  def createTaxResidence(customerId: String, domain: String, taxNumber: String): TaxResidenceCommons = db.withConnection { conn =>
    val created = TaxResidenceCommons(customerId, UUID.randomUUID().toString, domain, taxNumber)
    update(conn, "INSERT INTO tax_residences (tax_residence_id, customer_id, domain, tax_number) VALUES (?, ?, ?, ?)")(
      bindAll(_, created.taxResidenceId, customerId, domain, taxNumber))
    created
  }

  /** False when there is no tax residence with this id. */
  def deleteTaxResidence(taxResidenceId: String): Boolean = db.withConnection { conn =>
    update(conn, "DELETE FROM tax_residences WHERE tax_residence_id = ?")(_.setString(1, taxResidenceId)) > 0
  }
}

object KycStore {
  // The same texts as in ErrorMessages of OBP-API.
  val KycDocumentIdAlreadyUsed = "OBP-30663: Another customer already has a KYC document with this KYC_DOCUMENT_ID. Please specify a different value for KYC_DOCUMENT_ID."
  val KycMediaIdAlreadyUsed = "OBP-30664: Another customer already has KYC media with this KYC_MEDIA_ID. Please specify a different value for KYC_MEDIA_ID."
  val TaxResidenceNotFound = "OBP-30300: Tax Residence not found by TAX_RESIDENCE_ID. "
}

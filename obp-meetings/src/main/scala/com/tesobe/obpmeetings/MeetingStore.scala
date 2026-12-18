package com.tesobe.obpmeetings

import com.openbankproject.commons.model._
import com.tesobe.obpservicekit.Database

import java.sql.{Connection, ResultSet, Timestamp}
import java.util.{Date, UUID}

/**
  * Reads and writes meetings. As in OBP-API, a user sees a meeting only when they take part
  * in it, as the customer or as staff.
  */
class MeetingStore(db: Database) {
  import Database.{query, update}

  private def text(value: String): String = if (value == null) "" else value

  private def invitees(conn: Connection, meetingId: String): List[Invitee] =
    query(conn, "SELECT * FROM meeting_invitees WHERE meeting_id = ? ORDER BY position")(_.setString(1, meetingId)) { rs =>
      Invitee(ContactDetails(rs.getString("name"), rs.getString("phone"), rs.getString("email")), rs.getString("status"))
    }

  private def meetingOf(conn: Connection)(rs: ResultSet): MeetingCommons = {
    val meetingId = rs.getString("meeting_id")
    MeetingCommons(
      meetingId = meetingId,
      providerId = rs.getString("provider_id"),
      purposeId = rs.getString("purpose_id"),
      bankId = rs.getString("bank_id"),
      present = MeetingPresent(staffUserId = rs.getString("staff_user_id"), customerUserId = rs.getString("customer_user_id")),
      keys = MeetingKeys(rs.getString("session_id"), rs.getString("customer_token"), rs.getString("staff_token")),
      when = Option(rs.getTimestamp("meeting_when")).map(t => new Date(t.getTime)).orNull,
      creator = ContactDetails(rs.getString("creator_name"), rs.getString("creator_phone"), rs.getString("creator_email")),
      invitees = invitees(conn, meetingId)
    )
  }

  def create(bankId: String, staffUserId: String, customerUserId: String, providerId: String, purposeId: String, when: Date,
             keys: MeetingKeys, creator: ContactDetails, invited: List[Invitee]): MeetingCommons = db.inTransaction { conn =>
    val meetingId = UUID.randomUUID().toString
    update(conn,
      """INSERT INTO meetings (meeting_id, bank_id, provider_id, purpose_id, staff_user_id, customer_user_id, meeting_when,
        |  session_id, customer_token, staff_token, creator_name, creator_phone, creator_email)
        |VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""".stripMargin) { ps =>
      List(meetingId, bankId, text(providerId), text(purposeId), text(staffUserId), text(customerUserId)).zipWithIndex
        .foreach { case (v, i) => ps.setString(i + 1, v) }
      ps.setTimestamp(7, if (when == null) null else new Timestamp(when.getTime))
      List(text(keys.sessionId), text(keys.customerToken), text(keys.staffToken), text(creator.name), text(creator.phone), text(creator.email))
        .zipWithIndex.foreach { case (v, i) => ps.setString(i + 8, v) }
    }
    invited.zipWithIndex.foreach { case (invitee, position) =>
      update(conn, "INSERT INTO meeting_invitees (meeting_id, position, name, phone, email, status) VALUES (?, ?, ?, ?, ?, ?)") { ps =>
        ps.setString(1, meetingId)
        ps.setInt(2, position)
        ps.setString(3, text(invitee.contactDetails.name))
        ps.setString(4, text(invitee.contactDetails.phone))
        ps.setString(5, text(invitee.contactDetails.email))
        ps.setString(6, text(invitee.status))
      }
    }
    MeetingCommons(meetingId, text(providerId), text(purposeId), bankId, MeetingPresent(text(staffUserId), text(customerUserId)),
      keys, when, creator, invited)
  }

  /** The meetings at this bank that the user takes part in, the latest first. */
  def forUser(bankId: String, userId: String): List[MeetingCommons] = db.withConnection { conn =>
    query(conn,
      """SELECT * FROM meetings WHERE bank_id = ? AND (staff_user_id = ? OR customer_user_id = ?)
        |ORDER BY meeting_when DESC, meeting_id""".stripMargin) { ps =>
      ps.setString(1, bankId); ps.setString(2, userId); ps.setString(3, userId)
    }(meetingOf(conn))
  }

  def one(bankId: String, userId: String, meetingId: String): Option[MeetingCommons] =
    forUser(bankId, userId).find(_.meetingId == meetingId)
}

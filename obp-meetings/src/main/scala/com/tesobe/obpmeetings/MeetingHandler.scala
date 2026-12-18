package com.tesobe.obpmeetings

import com.openbankproject.commons.dto._
import com.openbankproject.commons.model._
import com.tesobe.obpservicekit.ConnectorHandler
import org.json4s._

/**
  * The connector calls about meetings. Each key is the name that RabbitMQConnector_vOct2024 in
  * OBP-API sends for the Connector method.
  *
  * The requests carry whole user objects. This service needs only the USER_ID of each, so it
  * reads that field and does not depend on how the rest of a user is written.
  */
class MeetingHandler(store: MeetingStore) extends ConnectorHandler("obp-meetings") {

  private def userIdOf(user: JValue): String = user \ "userId" match {
    case JString(userId) if userId.nonEmpty => userId
    case _ => throw new IllegalArgumentException("The request has a user without a userId.")
  }

  private def callContextOf(json: JValue): InboundAdapterCallContext =
    inbound((json \ "outboundAdapterCallContext").extractOpt[OutboundAdapterCallContext].orNull)

  private def bankIdOf(json: JValue): String = (json \ "bankId").extract[BankId].value

  override protected val calls: Map[String, JValue => InBoundTrait[_]] = Map(
    "obp_create_meeting" -> { json =>
      val created = store.create(
        bankId = bankIdOf(json),
        staffUserId = userIdOf(json \ "staffUser"),
        customerUserId = userIdOf(json \ "customerUser"),
        providerId = (json \ "providerId").extract[String],
        purposeId = (json \ "purposeId").extract[String],
        when = (json \ "when").extract[java.util.Date],
        keys = MeetingKeys((json \ "sessionId").extract[String], (json \ "customerToken").extract[String], (json \ "staffToken").extract[String]),
        creator = (json \ "creator").extract[ContactDetails],
        invited = (json \ "invitees").extract[List[Invitee]]
      )
      InBoundCreateMeeting(callContextOf(json), okStatus, created)
    },
    "obp_get_meetings" -> { json =>
      InBoundGetMeetings(callContextOf(json), okStatus, store.forUser(bankIdOf(json), userIdOf(json \ "user")))
    },
    "obp_get_meeting" -> { json =>
      val found = store.one(bankIdOf(json), userIdOf(json \ "user"), (json \ "meetingId").extract[String])
      InBoundGetMeeting(callContextOf(json), okStatus, found.orNull)
    }
  )
}

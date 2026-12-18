package com.tesobe.obpmeetings

import com.tesobe.obpservicekit.{HttpApi, ObpIdentity, Response, Route}

import java.time.Instant

case class UpcomingMeetingJson(meeting_id: String, provider_id: String, purpose_id: String, when: String, creator_name: String, invitees: Int)
case class UpcomingMeetingsJson(bank_id: String, meetings: List[UpcomingMeetingJson])

/**
  * The endpoints this service adds on top of the meeting endpoints of OBP-API. They are
  * released with this service, so adding one does not need a new OBP-API.
  */
class MeetingApi(store: MeetingStore, identity: ObpIdentity) {
  private val base = "/obp-meetings/v1"

  private val upcoming = Route("GET", s"$base/banks/BANK_ID/meetings/upcoming",
    "The meetings of the logged in user at a bank that have not started yet, the next one first", "A logged in user", { request =>
      val bankId = request.param("BANK_ID")
      val caller = identity.caller(request)
      val now = System.currentTimeMillis()
      val meetings = store.forUser(bankId, caller.userId)
        .filter(m => m.when != null && m.when.getTime >= now)
        .sortBy(_.when.getTime)
        .map(m => UpcomingMeetingJson(m.meetingId, m.providerId, m.purposeId, Instant.ofEpochMilli(m.when.getTime).toString,
          m.creator.name, m.invitees.size))
      Response(200, HttpApi.json(UpcomingMeetingsJson(bankId, meetings)))
    })

  val routes: List[Route] = List(upcoming)
}

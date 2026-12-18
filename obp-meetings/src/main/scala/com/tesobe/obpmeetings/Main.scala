package com.tesobe.obpmeetings

import com.tesobe.obpservicekit.DomainService

/** The service that owns meetings. See docs/architecture/DOMAIN_SERVICES.md. */
object Main {
  def main(args: Array[String]): Unit =
    DomainService.run("obp-meetings", defaultQueue = "obp_meetings_rpc_queue", schema = Schema.all) { (db, identity) =>
      val store = new MeetingStore(db)
      (new MeetingHandler(store), new MeetingApi(store, identity).routes)
    }
}

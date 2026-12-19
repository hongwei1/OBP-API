package com.tesobe.obpcards

import com.tesobe.obpservicekit.DomainService

/** The service that owns physical cards and card attributes. See docs/architecture/DOMAIN_SERVICES.md. */
object Main {
  def main(args: Array[String]): Unit =
    DomainService.run("obp-cards", defaultQueue = "obp_cards_rpc_queue", schema = CardStore.schema) { (db, identity) =>
      val store = new CardStore(db)
      (new CardHandler(store), new CardApi(store, identity).routes)
    }
}

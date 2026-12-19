package com.tesobe.obpmandates

import com.tesobe.obpservicekit.DomainService

/** The service that owns mandates, standing orders and direct debits. See docs/architecture/DOMAIN_SERVICES.md. */
object Main {
  def main(args: Array[String]): Unit =
    DomainService.run("obp-mandates", defaultQueue = "obp_mandates_rpc_queue", schema = MandateStore.schema) { (db, identity) =>
      val store = new MandateStore(db)
      (new MandateHandler(store), new MandateApi(store, identity).routes)
    }
}

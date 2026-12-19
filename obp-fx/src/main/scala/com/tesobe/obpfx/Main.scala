package com.tesobe.obpfx

import com.tesobe.obpservicekit.DomainService

/** The service that owns the exchange rates. See docs/architecture/DOMAIN_SERVICES.md. */
object Main {
  def main(args: Array[String]): Unit =
    DomainService.run("obp-fx", defaultQueue = "obp_fx_rpc_queue", schema = FxStore.schema) { (db, identity) =>
      val store = new FxStore(db)
      (new FxHandler(store), new FxApi(store, identity).routes)
    }
}

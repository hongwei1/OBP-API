package com.tesobe.obpcustomers

import com.tesobe.obpservicekit.DomainService

/** The service that owns customers. See docs/architecture/DOMAIN_SERVICES.md. */
object Main {
  def main(args: Array[String]): Unit =
    DomainService.run("obp-customers", defaultQueue = "obp_customers_rpc_queue", schema = CustomerStore.schema) { (db, identity) =>
      val store = new CustomerStore(db)
      (new CustomerHandler(store), new CustomerApi(store, identity).routes)
    }
}

package com.tesobe.obpproducts

import com.tesobe.obpservicekit.DomainService

/** The service that owns products, product attributes, fees and collections. See docs/architecture/DOMAIN_SERVICES.md. */
object Main {
  def main(args: Array[String]): Unit =
    DomainService.run("obp-products", defaultQueue = "obp_products_rpc_queue", schema = ProductStore.schema) { (db, identity) =>
      val store = new ProductStore(db)
      (new ProductHandler(store), new ProductApi(store, identity).routes)
    }
}

package com.tesobe.obpkyc

import com.tesobe.obpservicekit.DomainService

/** The service that owns KYC data and tax residences. See docs/architecture/DOMAIN_SERVICES.md. */
object Main {
  def main(args: Array[String]): Unit =
    DomainService.run("obp-kyc", defaultQueue = "obp_kyc_rpc_queue", schema = Schema.all) { (db, identity) =>
      val store = new KycStore(db)
      (new KycHandler(store), new KycApi(store, identity).routes)
    }
}

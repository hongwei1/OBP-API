package com.tesobe.obpatms

import com.tesobe.obpservicekit.DomainService

/** The service that owns ATMs and branches. See docs/architecture/DOMAIN_SERVICES.md. */
object Main {
  def main(args: Array[String]): Unit =
    DomainService.run("obp-atms", defaultQueue = "obp_atms_rpc_queue", schema = Schema.all) { (db, identity) =>
      val atms = new AtmRepo(db)
      (new MessageHandler(atms, new BranchRepo(db)), new AtmApi(atms, identity).routes)
    }
}

package com.tesobe.obpservicekit

/**
  * Starts a domain service and keeps it running: the database, the connector calls from
  * OBP-API and the service's own endpoints.
  *
  * Settings, besides those of DbConfig and RabbitMqConfig:
  *  - HTTP_PORT        the port of the endpoints and the health checks, 8080 when not set
  *  - OBP_API_URL      where to ask who the caller is, for example http://obp-api:8080
  *  - SERVICE_VERSION  shown in the list of endpoints
  */
object DomainService {
  def run(serviceName: String, defaultQueue: String, schema: Seq[String])
         (wire: (Database, ObpIdentity) => (ConnectorHandler, List[Route])): Unit = {
    def log(message: String): Unit = println(s"[$serviceName] $message")

    val db = new Database(DbConfig.fromEnv(), serviceName, schema)
    db.migrate()
    log("the tables are ready")

    val identity = new ObpIdentity(Env.required("OBP_API_URL"), Env.int("IDENTITY_CACHE_SECONDS", 30))
    val (handler, routes) = wire(db, identity)

    val mqConfig = RabbitMqConfig.fromEnv(defaultQueue)
    val mq = new RabbitMqServer(mqConfig, serviceName, handler)
    mq.start()
    log(s"answering ${handler.callNames.size} connector calls from the queue ${mqConfig.requestQueue}")

    val http = new HttpApi(serviceName, Env.get("SERVICE_VERSION", "dev"), Env.int("HTTP_PORT", 8080), routes,
      () => db.isHealthy && mq.isHealthy)
    http.start()
    log(s"serving ${routes.size} endpoints on port ${http.boundPort}")

    sys.addShutdownHook {
      log("shutting down")
      http.stop()
      mq.stop()
      db.close()
    }
    // The RabbitMQ client and the HTTP server run on their own threads. Keep the main thread
    // waiting, or the JVM would exit when main returns.
    val park = new Object
    park.synchronized { park.wait() }
  }
}

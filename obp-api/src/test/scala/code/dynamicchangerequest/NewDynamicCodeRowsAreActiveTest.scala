package code.dynamicchangerequest

import code.api.util.DoobieUtil
import code.connectormethod.{DoobieConnectorMethodProvider, JsonConnectorMethod}
import code.dynamicMessageDoc.DynamicMessageDoc
import code.dynamicResourceDoc.DynamicResourceDoc
import code.setup.ServerSetup
import doobie._
import doobie.implicits._

/**
 * A newly created piece of dynamic code must store `isactive = true`, not NULL.
 *
 * This build reads NULL as active, but builds that used Lift Mapper read it as false and then do not
 * run the code. During a rolling upgrade, or after going back to the older build, code created here
 * would silently stop running there.
 */
class NewDynamicCodeRowsAreActiveTest extends ServerSetup {

  private def storedIsActive(query: Fragment): Option[Boolean] =
    DoobieUtil.runQuery(query.query[Option[Boolean]].unique)

  private def newId(): String = java.util.UUID.randomUUID().toString

  Feature("the isactive column of new dynamic code") {

    Scenario("a new connector method is stored as active") {
      val body = java.net.URLEncoder.encode("() => 1", "UTF-8")
      val id = DoobieConnectorMethodProvider
        .create(JsonConnectorMethod(None, "getBankStoredActive", body, "Scala"), Some("creator-1"))
        .openOrThrowException("the connector method under test must be created")
        .connectorMethodId.getOrElse("")
      try storedIsActive(fr"SELECT isactive FROM connectormethod WHERE connectormethodid = $id") shouldBe Some(true)
      finally DoobieConnectorMethodProvider.deleteById(id)
    }

    Scenario("a new dynamic message doc is stored as active") {
      val id = newId()
      DynamicMessageDoc.insert(id, None, "obpStoredActive", "json", "description", "outbound", "inbound",
        "{}", "{}", "{}", "{}", "adapter", "body", "Scala", Some("creator-1"), Some("hash"))
      try storedIsActive(fr"SELECT isactive FROM dynamicmessagedoc WHERE dynamicmessagedocid = $id") shouldBe Some(true)
      finally {
        DoobieUtil.runUpdate(sql"DELETE FROM dynamicmessagedoc WHERE dynamicmessagedocid = $id".update.run)
        ()
      }
    }

    Scenario("a new dynamic resource doc is stored as active") {
      val id = newId()
      DynamicResourceDoc.insert(id, None, "storedActive", "GET", "/stored-active", "summary", "description",
        None, None, "", "", "", "body", "Scala", Some("creator-1"), Some("hash"))
      try storedIsActive(fr"SELECT isactive FROM dynamicresourcedoc WHERE dynamicresourcedocid = $id") shouldBe Some(true)
      finally {
        DynamicResourceDoc.delete(None, id)
        ()
      }
    }
  }
}

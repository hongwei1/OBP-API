package code.customer

import code.bankconnectors.Connector
import com.openbankproject.commons.model.Customer
import net.liftweb.common.{Box, Empty}

import scala.concurrent.Await
import scala.concurrent.duration._

/**
  * Reads customers through the connector, for the code that needs a customer outside a connector
  * call. With the mapped connector this reads the same table as before; when the customer
  * methods are routed to a customer service, it asks that service.
  */
object CustomerLookup {
  private val timeout = 20.seconds

  def byId(customerId: String): Box[Customer] =
    Connector.connector.vend.getCustomerByCustomerIdLegacy(customerId, None).map(_._1)

  def byUserId(userId: String): List[Customer] =
    Await.result(Connector.connector.vend.getCustomersByUserId(userId, None), timeout).map(_._1).openOr(Nil)

  def bankIdOf(customerId: String): Box[String] = byId(customerId).map(_.bankId) or Empty
}

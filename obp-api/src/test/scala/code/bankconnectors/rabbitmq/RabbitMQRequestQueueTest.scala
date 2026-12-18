package code.bankconnectors.rabbitmq

import code.methodrouting.{MethodRoutingCommons, MethodRoutingParam}
import net.liftweb.common.{Empty, Full}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * A Method Routing can name the queue a request goes to, so each domain service has a queue of
 * its own. Without that, every service would read the one queue of the connector and take
 * requests that are meant for another service.
 */
class RabbitMQRequestQueueTest extends AnyFlatSpec with Matchers {

  private def routing(parameters: MethodRoutingParam*) =
    MethodRoutingCommons("getAtm", "rabbitmq_vOct2024", isBankIdExactMatch = false, Some(".*"), parameters.toList)

  "The request queue" should "be the default queue when the call has no Method Routing" in {
    RabbitMQRequestQueue.of(Empty, "obp_rpc_queue") shouldBe "obp_rpc_queue"
  }

  it should "be the default queue when the Method Routing names no queue" in {
    RabbitMQRequestQueue.of(Full(routing()), "obp_rpc_queue") shouldBe "obp_rpc_queue"
    RabbitMQRequestQueue.of(Full(routing(MethodRoutingParam("url", "http://localhost:8080"))), "obp_rpc_queue") shouldBe "obp_rpc_queue"
  }

  it should "be the queue the Method Routing names" in {
    RabbitMQRequestQueue.of(Full(routing(MethodRoutingParam("queue", "obp_atms_rpc_queue"))), "obp_rpc_queue") shouldBe "obp_atms_rpc_queue"
  }

  it should "ignore spaces around the name and an empty name" in {
    RabbitMQRequestQueue.of(Full(routing(MethodRoutingParam("queue", " obp_kyc_rpc_queue "))), "obp_rpc_queue") shouldBe "obp_kyc_rpc_queue"
    RabbitMQRequestQueue.of(Full(routing(MethodRoutingParam("queue", "  "))), "obp_rpc_queue") shouldBe "obp_rpc_queue"
  }
}

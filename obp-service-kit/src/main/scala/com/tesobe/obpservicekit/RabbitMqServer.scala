package com.tesobe.obpservicekit

import com.rabbitmq.client.AMQP.BasicProperties
import com.rabbitmq.client._

import java.util
import java.util.concurrent.atomic.AtomicBoolean

case class RabbitMqConfig(
  host: String,
  port: Int,
  username: String,
  password: String,
  virtualHost: String,
  requestQueue: String
)

object RabbitMqConfig {
  /**
    * Reads RABBITMQ_HOST, RABBITMQ_PORT, RABBITMQ_USERNAME, RABBITMQ_PASSWORD,
    * RABBITMQ_VIRTUAL_HOST and RABBITMQ_REQUEST_QUEUE.
    *
    * @param defaultQueue the queue of this service. OBP-API must send the methods of this
    *                     service to the same queue, see the `queue` parameter of a Method Routing.
    */
  def fromEnv(defaultQueue: String): RabbitMqConfig = RabbitMqConfig(
    host = Env.required("RABBITMQ_HOST"),
    port = Env.int("RABBITMQ_PORT", 5672),
    username = Env.required("RABBITMQ_USERNAME"),
    password = Env.required("RABBITMQ_PASSWORD"),
    virtualHost = Env.get("RABBITMQ_VIRTUAL_HOST", "/"),
    requestQueue = Env.get("RABBITMQ_REQUEST_QUEUE", defaultQueue)
  )
}

/**
  * The server side of the protocol that RabbitMQConnector_vOct2024 in OBP-API speaks.
  *
  * OBP-API publishes one message for each connector call. The AMQP messageId holds the name of
  * the call (obp_get_atm, obp_get_kyc_checks, ...). The answer goes to the AMQP replyTo queue
  * with the same AMQP correlationId.
  *
  * The request queue is declared with the same arguments that OBP-API uses (RabbitMQUtils,
  * rpcQueueArgs), so either side can start first.
  */
class RabbitMqServer(config: RabbitMqConfig, serviceName: String, handler: ConnectorHandler) {
  private val connectionFactory = new ConnectionFactory()
  connectionFactory.setHost(config.host)
  connectionFactory.setPort(config.port)
  connectionFactory.setUsername(config.username)
  connectionFactory.setPassword(config.password)
  connectionFactory.setVirtualHost(config.virtualHost)
  connectionFactory.setAutomaticRecoveryEnabled(true)
  connectionFactory.setNetworkRecoveryInterval(5000)

  @volatile private var connection: Connection = _
  @volatile private var channel: Channel = _
  private val running = new AtomicBoolean(false)

  def start(): Unit = {
    connection = connectionFactory.newConnection(serviceName)
    channel = connection.createChannel()
    val requestQueueArgs = new util.HashMap[String, AnyRef]()
    requestQueueArgs.put("x-message-ttl", Integer.valueOf(60000))
    channel.queueDeclare(config.requestQueue, true, false, false, requestQueueArgs)
    // At most four unanswered requests for each replica, so a slow query does not pile up work here
    // while another replica is idle.
    channel.basicQos(4)
    running.set(true)

    val deliverCallback: DeliverCallback = (_: String, delivery: Delivery) => {
      val props: BasicProperties = delivery.getProperties
      try {
        val answer = handler.handle(props.getMessageId, new String(delivery.getBody, "UTF-8"))
        if (props.getReplyTo != null) {
          val replyProps = new BasicProperties.Builder()
            .correlationId(props.getCorrelationId)
            .contentType("application/json")
            .build()
          channel.basicPublish("", props.getReplyTo, replyProps, answer.getBytes("UTF-8"))
        }
      } catch {
        case t: Throwable =>
          System.err.println(s"[$serviceName] could not answer ${props.getMessageId}: ${t.getMessage}")
      } finally {
        channel.basicAck(delivery.getEnvelope.getDeliveryTag, false)
      }
    }
    val cancelCallback: CancelCallback = (consumerTag: String) =>
      System.err.println(s"[$serviceName] the consumer $consumerTag was cancelled")
    // The message is acknowledged after the answer is published. If this replica dies in between,
    // RabbitMQ gives the message to another replica.
    channel.basicConsume(config.requestQueue, false, deliverCallback, cancelCallback)
  }

  def isHealthy: Boolean =
    running.get() && connection != null && connection.isOpen && channel != null && channel.isOpen

  def stop(): Unit = {
    running.set(false)
    try if (channel != null && channel.isOpen) channel.close() catch { case _: Throwable => () }
    try if (connection != null && connection.isOpen) connection.close() catch { case _: Throwable => () }
  }
}

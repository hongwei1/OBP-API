package com.tesobe.obpservicekit

import com.openbankproject.commons.dto.InBoundTrait
import com.openbankproject.commons.model._
import com.openbankproject.commons.util.JsonSerializers
import org.json4s.{Formats, JValue}
import org.json4s.native.JsonMethods.parse
import org.json4s.native.Serialization.write

/**
  * Thrown by a call to refuse a request for a reason the client should see, such as an id that
  * another customer already uses. Start the message with the OBP error code (OBP-30663: ...):
  * OBP-API shows a client only the errors that start with one.
  */
class Refused(val code: Int, message: String) extends RuntimeException(message)

/**
  * Answers the connector calls of one domain service.
  *
  * A service lists its calls in `calls`: the key is the name OBP-API sends (obp_get_atm), the
  * value turns the request into the answer. The JSON is read and written with the Formats that
  * OBP-API uses for connector messages, so both sides always agree on the wire format.
  */
abstract class ConnectorHandler(serviceName: String) {
  protected implicit val formats: Formats = JsonSerializers.nullTolerateFormats

  /** The connector calls this service answers. */
  protected def calls: Map[String, JValue => InBoundTrait[_]]

  /** The names of the connector calls, for the list of endpoints and for the tests. */
  def callNames: List[String] = calls.keys.toList.sorted

  protected val okStatus: Status = Status("", Nil)

  protected def notFoundStatus(what: String): Status =
    Status("404", List(InboundStatusMessage(serviceName, "error", "404", s"$what not found")))

  protected def errorStatus(code: String, message: String): Status =
    Status(code, List(InboundStatusMessage(serviceName, "error", code, message)))

  protected def inbound(outbound: OutboundAdapterCallContext): InboundAdapterCallContext =
    if (outbound == null) InboundAdapterCallContext()
    else InboundAdapterCallContext(outbound.correlationId, outbound.sessionId, outbound.generalContext)

  /**
    * Returns the JSON to send back. A call this service does not know, and a call that throws,
    * get an ErrorMessage(code, message). OBP-API recognises that shape for every call, so the
    * caller gets an error at once and does not wait for the timeout. A call that throws Refused
    * gets its message unchanged, so the client sees it.
    */
  def handle(messageId: String, body: String): String =
    calls.get(messageId) match {
      case None =>
        write(ErrorMessage(501, s"$serviceName does not answer the connector call $messageId."))
      case Some(call) =>
        try write(call(parse(body)))
        catch {
          case refused: Refused => write(ErrorMessage(refused.code, refused.getMessage))
          case t: Throwable =>
            write(ErrorMessage(500, s"$serviceName: ${Option(t.getMessage).getOrElse(t.toString)}"))
        }
    }
}

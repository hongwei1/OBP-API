package com.tesobe.obpservicekit

import com.sun.net.httpserver.{HttpExchange, HttpServer}
import org.json4s._
import org.json4s.native.JsonMethods.{compact, render}

import java.net.{InetSocketAddress, URLDecoder}
import java.util.concurrent.Executors
import scala.jdk.CollectionConverters._

/** One request to an endpoint of the service. Header names are in lower case. */
case class Request(
  method: String,
  path: String,
  pathParams: Map[String, String],
  query: Map[String, String],
  headers: Map[String, String],
  body: String
) {
  def param(name: String): String = pathParams(name)
}

case class Response(status: Int, json: JValue)

/** Ends the request with this status. The body is `{"code": status, "message": message}`, as in OBP-API. */
class ApiError(val status: Int, val message: String) extends RuntimeException(message)

/**
  * One endpoint of the service.
  *
  * @param template the path, for example /obp-atms/v1/banks/BANK_ID/atms/nearest. A segment in
  *                 capital letters is a path parameter, as in an OBP-API ResourceDoc.
  * @param access   who may call it, in plain words. Shown in the list of endpoints.
  */
case class Route(method: String, template: String, summary: String, access: String, handler: Request => Response) {
  private val segments: List[String] = Route.split(template)

  private def isParam(segment: String): Boolean =
    segment.nonEmpty && segment.exists(_.isLetter) && segment.forall(c => c.isUpper || c.isDigit || c == '_')

  /** The number of fixed segments, so that /atms/nearest wins over /atms/ATM_ID. */
  val fixedSegments: Int = segments.count(!isParam(_))

  def matches(requestMethod: String, path: List[String]): Option[Map[String, String]] =
    if (requestMethod != method || path.length != segments.length) None
    else {
      val pairs = segments.zip(path)
      if (pairs.forall { case (s, p) => isParam(s) || s == p })
        Some(pairs.collect { case (s, p) if isParam(s) => s -> p }.toMap)
      else None
    }
}

object Route {
  def split(path: String): List[String] = path.split("/").toList.filter(_.nonEmpty)
}

/**
  * The HTTP server of a domain service: its own endpoints, the health checks, and a list of
  * the endpoints at `GET /<service>/v1/endpoints`.
  *
  * It uses the HTTP server of the JDK, so a domain service needs no web framework.
  */
class HttpApi(serviceName: String, version: String, port: Int, routes: List[Route], isReady: () => Boolean) {
  private implicit val formats: Formats = DefaultFormats

  private val endpointList = Route("GET", s"/$serviceName/v1/endpoints", "List the endpoints of this service", "Anyone",
    _ => Response(200, Extraction.decompose(Map(
      "service" -> serviceName,
      "version" -> version,
      "endpoints" -> allRoutes.map(r => Map("method" -> r.method, "path" -> r.template, "summary" -> r.summary, "access" -> r.access))
    ))))

  private lazy val allRoutes: List[Route] = (endpointList :: routes).sortBy(-_.fixedSegments)

  private val server = HttpServer.create(new InetSocketAddress(port), 0)
  server.setExecutor(Executors.newFixedThreadPool(8))
  server.createContext("/health/live", exchange => send(exchange, 200, """{"status":"live"}"""))
  server.createContext("/health/ready", exchange =>
    if (isReady()) send(exchange, 200, """{"status":"ready"}""") else send(exchange, 503, """{"status":"not ready"}"""))
  server.createContext("/", exchange => {
    val response =
      try dispatch(exchange)
      catch {
        case e: ApiError => error(e.status, e.message)
        case t: Throwable =>
          System.err.println(s"[$serviceName] ${exchange.getRequestMethod} ${exchange.getRequestURI.getPath} failed: $t")
          error(500, s"$serviceName: Unknown Error.")
      }
    send(exchange, response.status, compact(render(response.json)))
  })

  private def error(status: Int, message: String): Response =
    Response(status, Extraction.decompose(Map("code" -> status, "message" -> message)))

  private def dispatch(exchange: HttpExchange): Response = {
    val uri = exchange.getRequestURI
    val path = Route.split(uri.getPath)
    val method = exchange.getRequestMethod.toUpperCase
    val found = allRoutes.iterator.flatMap(r => r.matches(method, path).map(r -> _)).nextOption()
    found match {
      case None => error(404, s"$serviceName has no endpoint $method ${uri.getPath}.")
      case Some((route, pathParams)) =>
        val headers = exchange.getRequestHeaders.asScala.map { case (k, v) => k.toLowerCase -> v.asScala.headOption.getOrElse("") }.toMap
        val body = new String(exchange.getRequestBody.readAllBytes(), "UTF-8")
        route.handler(Request(method, uri.getPath, pathParams, HttpApi.parseQuery(uri.getRawQuery), headers, body))
    }
  }

  private def send(exchange: HttpExchange, status: Int, body: String): Unit = {
    val bytes = body.getBytes("UTF-8")
    exchange.getResponseHeaders.set("Content-Type", "application/json; charset=utf-8")
    exchange.sendResponseHeaders(status, bytes.length)
    val os = exchange.getResponseBody
    try os.write(bytes) finally os.close()
  }

  /** The port the server listens on. Differs from `port` when that is 0, as in the tests. */
  def boundPort: Int = server.getAddress.getPort

  def start(): Unit = server.start()
  def stop(): Unit = server.stop(1)
}

object HttpApi {
  def parseQuery(raw: String): Map[String, String] =
    if (raw == null || raw.isEmpty) Map.empty
    else raw.split("&").toList.flatMap { pair =>
      pair.split("=", 2) match {
        case Array(k, v) => Some(URLDecoder.decode(k, "UTF-8") -> URLDecoder.decode(v, "UTF-8"))
        case Array(k) if k.nonEmpty => Some(URLDecoder.decode(k, "UTF-8") -> "")
        case _ => None
      }
    }.toMap

  /** Writes a case class or a Map as JSON. Field names are written as they are declared. */
  def json(value: Any): JValue = Extraction.decompose(value)(DefaultFormats)
}

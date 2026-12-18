package com.tesobe.obpservicekit

import org.json4s._
import org.json4s.native.JsonMethods.parse

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.security.MessageDigest
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

case class Entitlement(roleName: String, bankId: String)

/** The user who sent a request, as OBP-API describes them. */
case class Caller(userId: String, username: String, entitlements: List[Entitlement]) {
  /** True when the user holds one of the roles, at this bank or as a system role. */
  def hasOneOf(bankId: String, roles: List[String]): Boolean =
    entitlements.exists(e => roles.contains(e.roleName) && (e.bankId == bankId || e.bankId.isEmpty))
}

/**
  * Asks OBP-API who the caller is.
  *
  * A domain service keeps no users, tokens or roles of its own. It passes the caller's
  * credentials to `GET /obp/v6.0.0/users/current` of OBP-API and reads the user and their
  * entitlements from the answer. So every way to log in that OBP-API accepts works here too.
  * The answer is kept for a short time, so a burst of requests asks OBP-API once.
  *
  * @param fetch sends the credentials and returns the status and the body. Replaced in the tests.
  */
class ObpIdentity(
  obpApiUrl: String,
  cacheSeconds: Int = 30,
  currentUserPath: String = "/obp/v6.0.0/users/current",
  fetch: Option[Map[String, String] => (Int, String)] = None
) {
  private implicit val formats: Formats = DefaultFormats
  private val credentialHeaders = List("authorization", "directlogin", "consent-jwt", "consent-id")
  private val cache = new ConcurrentHashMap[String, (Long, Caller)]()

  private lazy val client: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

  private def askObpApi(credentials: Map[String, String]): (Int, String) = {
    val builder = HttpRequest.newBuilder(URI.create(obpApiUrl.stripSuffix("/") + currentUserPath))
      .timeout(Duration.ofSeconds(10)).GET()
    credentials.foreach { case (name, value) => builder.header(name, value) }
    val response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    (response.statusCode(), response.body())
  }

  private def keyOf(credentials: Map[String, String]): String = {
    val text = credentials.toList.sorted.map { case (k, v) => s"$k=$v" }.mkString("\n")
    MessageDigest.getInstance("SHA-256").digest(text.getBytes("UTF-8")).map("%02x".format(_)).mkString
  }

  /** The caller of this request. Ends the request with 401 when OBP-API does not know them. */
  def caller(request: Request): Caller = {
    val credentials = request.headers.filter { case (name, value) => credentialHeaders.contains(name) && value.nonEmpty }
    if (credentials.isEmpty) throw new ApiError(401, ObpIdentity.AuthenticatedUserIsRequired)
    val key = keyOf(credentials)
    val now = System.currentTimeMillis()
    Option(cache.get(key)).filter(_._1 > now).map(_._2).getOrElse {
      val (status, body) =
        try fetch.getOrElse(askObpApi _)(credentials)
        catch { case t: Throwable => throw new ApiError(503, s"OBP-API could not be reached to check the caller: ${t.getMessage}") }
      if (status == 401 || status == 403) throw new ApiError(401, ObpIdentity.messageOf(body).getOrElse(ObpIdentity.AuthenticatedUserIsRequired))
      if (status != 200) throw new ApiError(503, s"OBP-API answered $status when asked who the caller is.")
      val found = ObpIdentity.parseCaller(parse(body))
      if (cacheSeconds > 0) cache.put(key, (now + cacheSeconds * 1000L, found))
      found
    }
  }

  /** Ends the request with 403 unless the caller holds one of the roles. */
  def requireOneOf(caller: Caller, bankId: String, roles: List[String]): Unit =
    if (!caller.hasOneOf(bankId, roles))
      throw new ApiError(403, ObpIdentity.UserHasMissingRoles + roles.mkString(" or "))
}

object ObpIdentity {
  // The same texts OBP-API uses, so a client sees one set of error messages.
  val AuthenticatedUserIsRequired = "OBP-20001: User not logged in. Authentication is required!"
  val UserHasMissingRoles = "OBP-20006: User is missing one or more roles: "

  private implicit val formats: Formats = DefaultFormats

  def messageOf(body: String): Option[String] =
    try (parse(body) \ "message") match {
      case JString(message) => Some(message)
      case _ => None
    } catch { case _: Throwable => None }

  def parseCaller(json: JValue): Caller = {
    def text(value: JValue): String = value match {
      case JString(s) => s
      case _ => ""
    }
    val entitlements = (json \ "entitlements" \ "list") match {
      case JArray(items) => items.map(e => Entitlement(text(e \ "role_name"), text(e \ "bank_id")))
      case _ => Nil
    }
    Caller(text(json \ "user_id"), text(json \ "username"), entitlements)
  }
}

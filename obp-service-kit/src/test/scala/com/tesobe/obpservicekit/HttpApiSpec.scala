package com.tesobe.obpservicekit

import org.json4s._
import org.json4s.native.JsonMethods.parse
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.util.concurrent.atomic.AtomicInteger

class HttpApiSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll {
  private implicit val formats: DefaultFormats.type = DefaultFormats

  private val asked = new AtomicInteger(0)
  private val users = Map(
    "DirectLogin token=staff" -> """{"user_id":"u-1","username":"staff","entitlements":{"list":[{"entitlement_id":"e1","role_name":"CanCreateAtm","bank_id":"bank-1"}]}}""",
    "DirectLogin token=plain" -> """{"user_id":"u-2","username":"plain","entitlements":{"list":[]}}"""
  )
  private val identity = new ObpIdentity("http://unused", cacheSeconds = 60, fetch = Some { credentials =>
    asked.incrementAndGet()
    users.get(credentials.getOrElse("authorization", "")) match {
      case Some(body) => (200, body)
      case None => (401, """{"code":401,"message":"OBP-20001: User not logged in. Authentication is required!"}""")
    }
  })

  private val routes = List(
    Route("GET", "/svc/v1/banks/BANK_ID/things/THING_ID", "One thing", "Anyone",
      r => Response(200, HttpApi.json(Map("bank" -> r.param("BANK_ID"), "thing" -> r.param("THING_ID"))))),
    Route("GET", "/svc/v1/banks/BANK_ID/things/nearest", "The nearest thing", "Anyone",
      r => Response(200, HttpApi.json(Map("nearest_to" -> r.query.getOrElse("latitude", ""))))),
    Route("POST", "/svc/v1/banks/BANK_ID/things", "Create a thing", "CanCreateAtm", r => {
      val caller = identity.caller(r)
      identity.requireOneOf(caller, r.param("BANK_ID"), List("CanCreateAtm", "CanCreateAtmAtAnyBank"))
      Response(201, HttpApi.json(Map("created_by" -> caller.username, "body" -> r.body)))
    }),
    Route("GET", "/svc/v1/broken", "Always fails", "Anyone", _ => throw new IllegalStateException("boom"))
  )

  private val api = new HttpApi("svc", "1.2.3", 0, routes, () => true)
  private val client = HttpClient.newHttpClient()

  override def beforeAll(): Unit = api.start()
  override def afterAll(): Unit = api.stop()

  private def call(method: String, path: String, authorization: String = "", body: String = ""): (Int, org.json4s.JValue) = {
    val builder = HttpRequest.newBuilder(URI.create(s"http://localhost:${api.boundPort}$path"))
      .method(method, HttpRequest.BodyPublishers.ofString(body))
    if (authorization.nonEmpty) builder.header("Authorization", authorization)
    val response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    (response.statusCode(), parse(response.body()))
  }

  "A route" should "read the path parameters, which are the segments in capital letters" in {
    val (status, json) = call("GET", "/svc/v1/banks/bank-1/things/t-9")
    status shouldBe 200
    (json \ "bank").extract[String] shouldBe "bank-1"
    (json \ "thing").extract[String] shouldBe "t-9"
  }

  it should "lose to a route with a fixed segment in the same place" in {
    val (status, json) = call("GET", "/svc/v1/banks/bank-1/things/nearest?latitude=48.1")
    status shouldBe 200
    (json \ "nearest_to").extract[String] shouldBe "48.1"
  }

  "An unknown path" should "get a JSON 404" in {
    val (status, json) = call("GET", "/svc/v1/nothing")
    status shouldBe 404
    (json \ "code").extract[Int] shouldBe 404
  }

  "A handler that throws" should "get a JSON 500 that does not show the cause" in {
    val (status, json) = call("GET", "/svc/v1/broken")
    status shouldBe 500
    (json \ "message").extract[String] should not include "boom"
  }

  "The list of endpoints" should "show every route with its version" in {
    val (status, json) = call("GET", "/svc/v1/endpoints")
    status shouldBe 200
    (json \ "version").extract[String] shouldBe "1.2.3"
    (json \ "endpoints" \ "path").extract[List[String]] should contain("/svc/v1/banks/BANK_ID/things/nearest")
  }

  "An endpoint that needs a role" should "answer 401 without credentials" in {
    val (status, json) = call("POST", "/svc/v1/banks/bank-1/things")
    status shouldBe 401
    (json \ "message").extract[String] should startWith("OBP-20001")
  }

  it should "answer 401 when OBP-API does not know the caller" in {
    call("POST", "/svc/v1/banks/bank-1/things", "DirectLogin token=nobody")._1 shouldBe 401
  }

  it should "answer 403 and name the roles when the caller holds none of them" in {
    val (status, json) = call("POST", "/svc/v1/banks/bank-1/things", "DirectLogin token=plain")
    status shouldBe 403
    (json \ "message").extract[String] shouldBe "OBP-20006: User is missing one or more roles: CanCreateAtm or CanCreateAtmAtAnyBank"
  }

  it should "answer 403 when the caller holds the role at another bank" in {
    call("POST", "/svc/v1/banks/bank-2/things", "DirectLogin token=staff")._1 shouldBe 403
  }

  it should "run for a caller who holds the role at this bank" in {
    val (status, json) = call("POST", "/svc/v1/banks/bank-1/things", "DirectLogin token=staff", """{"a":1}""")
    status shouldBe 201
    (json \ "created_by").extract[String] shouldBe "staff"
    (json \ "body").extract[String] shouldBe """{"a":1}"""
  }

  "The identity check" should "ask OBP-API once for the same credentials while the answer is kept" in {
    call("POST", "/svc/v1/banks/bank-1/things", "DirectLogin token=staff")
    val before = asked.get()
    call("POST", "/svc/v1/banks/bank-1/things", "DirectLogin token=staff")
    call("POST", "/svc/v1/banks/bank-1/things", "DirectLogin token=staff")
    asked.get() shouldBe before
  }

  "The health checks" should "answer on their own paths" in {
    call("GET", "/health/live")._1 shouldBe 200
    call("GET", "/health/ready")._1 shouldBe 200
  }
}

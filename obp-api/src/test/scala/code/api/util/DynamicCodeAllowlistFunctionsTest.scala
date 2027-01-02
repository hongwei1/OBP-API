package code.api.util

import code.api.JsonResponseException
import code.bankconnectors.{DynamicConnector, InternalConnector}
import code.setup.ServerSetup

class DynamicCodeAllowlistFunctionsTest extends ServerSetup {

  // A connector method compiles to a function literal, and the function of a message doc is wrapped in
  // one. The class of a function literal is hidden, so it cannot be looked up by its name.
  Feature("the allowlist reads the body of a connector method and of a message doc") {

    def refusal(function: => AnyRef): Option[String] = {
      setPropsValues("dynamic_code_obp_calls_are_restricted" -> "true")
      try { DynamicUtil.Validation.validateDependency(function); None }
      catch { case e: JsonResponseException => Some(e.jsonResponse.toString) }
    }

    def connectorMethod(body: String): AnyRef =
      InternalConnector.createFunction("getChallenge", body, "Scala").openOrThrowException("did not compile")

    def messageDoc(body: String): AnyRef =
      DynamicConnector.createFunction("Scala", body).openOrThrowException("did not compile")

    def javaScriptMessageDoc(body: String): AnyRef =
      DynamicConnector.createFunction("js", body).openOrThrowException("did not compile")

    val nothing = "Future.successful((net.liftweb.common.Empty, callContext))"
    val messageNothing = "Future.successful(net.liftweb.common.Empty)"
    val call = "code.api.util.APIUtil.generateUUID()\n"

    Scenario("a connector method that calls no OBP method is accepted") {
      refusal(connectorMethod(nothing)) shouldBe None
    }

    Scenario("a connector method that calls an OBP method is refused") {
      refusal(connectorMethod(call + nothing)).getOrElse("") should include("generateUUID")
    }

    Scenario("a message doc that calls no OBP method is accepted") {
      refusal(messageDoc(messageNothing)) shouldBe None
    }

    Scenario("a message doc that calls an OBP method is refused") {
      refusal(messageDoc(call + messageNothing)).getOrElse("") should include("generateUUID")
    }

    // The body reads the JSON formats through `extract`, as PractiseEndpoint does. The formats are the
    // template's own, so an allowlist written for them must still be enough.
    Scenario("an endpoint body that uses the implicit formats names no call of AkkaHttpClient") {
      val body =
        """val entity = callContext.httpBody.map(com.openbankproject.commons.util.JsonAliases.parse(_).extract[RequestRootJsonClass]).get
          |Future.successful((ResponseRootJsonClass(entity.name, entity.age, entity.hobby), HttpCode.`200`(callContext.callContext)))
          |""".stripMargin
      val example = com.openbankproject.commons.util.JsonAliases.parse("""{"name":"a","age":1,"hobby":["x"]}""")
      val compiled = code.api.dynamic.endpoint.helper.CompiledObjects(
        Some(example), Some(example), java.net.URLEncoder.encode(body, "UTF-8"))

      setPropsValues("dynamic_code_obp_calls_are_restricted" -> "true")
      val refused =
        try { compiled.validateDependency(); "" }
        catch { case e: JsonResponseException => e.jsonResponse.toString }
      refused should not include "AkkaHttpClient"
    }

    // Calls the Scala 3 compiler makes where the Scala 2 compiler made none, or another one.
    def refusedWith(allowed: String, body: String): String = {
      setPropsValues("dynamic_code_allowed_obp_methods" -> allowed)
      refusal(connectorMethod(body + "\n" + nothing)).getOrElse("")
    }
    val model = "com.openbankproject.commons.model."

    Scenario("building a case class names no call, however it is written") {
      refusedWith("[]",
        """val a = BankId("x")
          |val b = BankRoutingJson(address = "a", scheme = "s")
          |val c = List("x").map(BankId(_))
          |val d = List("x").map(BankId.apply)""".stripMargin) shouldBe ""
    }

    val withoutTheLastArgument =
      """val bank = BankCommons(BankId("b"), "s", "f", "l", "w", "rs", "ra", "bic", "nid")"""

    Scenario("a default argument is accepted under either name it can have") {
      refusedWith("[]", withoutTheLastArgument) should include("BankCommons$.$lessinit$greater$default$10")
      List("apply$default$10", "$lessinit$greater$default$10").foreach { name =>
        refusedWith(s"""["${model}BankCommons$$" -> "$name"]""", withoutTheLastArgument) shouldBe ""
      }
    }

    val pattern =
      """val BankRoutingJson(scheme, address) = BankRoutingJson("s", "a")
        |val schemes = List(BankRoutingJson("s", "a")).collect { case BankRoutingJson(found, _) => found }""".stripMargin

    Scenario("a pattern names the fields it reads, not the methods the compiler reads them with") {
      val refused = refusedWith("[]", pattern)
      refused should include("BankRoutingJson.scheme")
      refused should include("BankRoutingJson.address")
      refused should not include "unapply"
      refused should not include "._"
      refusedWith(s"""["${model}BankRoutingJson" -> "scheme,address"]""", pattern) shouldBe ""
    }

    Scenario("an apply or unapply written by hand is still named") {
      refusedWith("[]", """val found = BankId.unapply("x")""") should include("BankId$.unapply")
    }

    Scenario("a JavaScript message doc is refused, as its code cannot be read") {
      refusal(javaScriptMessageDoc("return args;")).getOrElse("") should include("cannot be checked")
    }
  }
}

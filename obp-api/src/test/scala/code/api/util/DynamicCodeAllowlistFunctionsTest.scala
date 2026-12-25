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

    Scenario("a JavaScript message doc is refused, as its code cannot be read") {
      refusal(javaScriptMessageDoc("return args;")).getOrElse("") should include("cannot be checked")
    }
  }
}

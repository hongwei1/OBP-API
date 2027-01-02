package code.connector

import code.bankconnectors.InternalConnector
import net.liftweb.common.{Box, Failure, Full}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * Some connector methods have parameters called `code` or `type`. The first hides the package
 * `code`, the second is a reserved word, and both have to work in the generated method.
 */
class ConnectorMethodParameterNamesTest extends AnyFlatSpec with Matchers {

  private def compiled(methodName: String, language: String, body: String): Unit =
    InternalConnector.createFunction(methodName, body, language) match {
      case Full(_) => succeed
      case Failure(message, _, _) => fail(s"$methodName: $message")
      case other => fail(s"$methodName: $other")
    }

  private val methods = List("createOrUpdateProduct", "createOrUpdateProductFee",
    "createOrUpdateAttributeDefinition", "createOrUpdateKycDocument", "createOrUpdateKycMedia")

  methods.foreach { methodName =>
    s"a Scala body for $methodName" should "compile" in {
      compiled(methodName, "Scala", """Future.successful(Full((null, None))).asInstanceOf[Nothing]""")
    }
    s"a JavaScript body for $methodName" should "compile" in {
      compiled(methodName, "js", """return {};""")
    }
  }

  "a method body" should "be able to read a parameter named like a package or a reserved word" in {
    compiled("createOrUpdateProduct", "Scala",
      """val c: String = code
        |Future.successful(Full((null, None))).asInstanceOf[Nothing]""".stripMargin)
    compiled("createOrUpdateKycDocument", "Scala",
      """val t: String = `type`
        |Future.successful(Full((null, None))).asInstanceOf[Nothing]""".stripMargin)
  }

  "every connector method signature" should "compile" in {
    val failed = InternalConnector.methodNameToSignature.keys.toList.sorted.flatMap { methodName =>
      InternalConnector.createFunction(methodName, "???", "Scala") match {
        case Full(_) => None
        case other => Some(s"$methodName: ${other.toString.take(300)}")
      }
    }
    failed shouldBe empty
  }
}

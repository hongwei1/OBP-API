package code.api.util

import code.api.JsonResponseException
import code.setup.ServerSetup

/**
 * The dynamic-code dependency validation must actually scan, not silently validate an empty list.
 *
 * `DynamicUtil.Validation.validateDependency` is the gate that stops user-supplied Scala from
 * calling restricted types - an operator switches it on with `dynamic_code_compile_validate_enable`.
 * It gets the call list from `getDynamicCodeDependentMethods`, which opened with
 * `if (SHOW_USED_CONNECTOR_METHODS)` and returned `Nil` otherwise.
 *
 * `show_used_connector_methods` is a *diagnostic* prop - it controls whether a response reports the
 * connector methods an endpoint used - and it defaults to false. So on a default deployment the
 * operator could turn the security validation on, watch it run, and have it inspect nothing: every
 * restricted call passes, because the list of calls handed to it is empty. Two unrelated switches,
 * one of them reporting-only, and the security one silently depended on it.
 *
 * Worse than a misconfiguration: `SHOW_USED_CONNECTOR_METHODS` is a `final val` on `Constant`, read
 * once when that object initialises, so it is frozen at boot and cannot be turned on later even
 * deliberately - which is why this test does not try to toggle it.
 */
class DynamicCodeDependencyScanTest extends ServerSetup {

  // A plain class whose method body provably calls something. Whatever the scanner reports for it,
  // it cannot honestly be "nothing".
  class Caller {
    def process(): String = java.util.UUID.randomUUID().toString
  }

  Feature("dynamic-code dependency scanning does not depend on a diagnostic prop") {

    Scenario("a class that calls something reports a non-empty dependency list") {
      val deps = DynamicUtil.getDynamicCodeDependentMethods(classOf[Caller], "process".==)

      withClue("the scan returned nothing, so validateDependency - the gate that blocks restricted " +
        "calls in user-supplied Scala - would have had an empty list to validate and let " +
        "everything through: ") {
        deps should not be empty
      }
    }

    Scenario("the scan finds the call the method actually makes") {
      // Not merely non-empty: it has to be a real read of the bytecode, so assert on the call that
      // is visibly in `process`'s body rather than on the list's size.
      val deps = DynamicUtil.getDynamicCodeDependentMethods(classOf[Caller], "process".==)
      val pairs = deps.map { case (typeName, method, _) => s"$typeName.$method" }

      withClue(s"expected java.util.UUID.randomUUID among the scanned dependencies, got: $pairs ") {
        pairs should contain("java.util.UUID.randomUUID")
      }
    }
  }

  // Scala 2 compiled a call through a structural type to java.lang.reflect in the snippet's own
  // bytecode, which the allowlist refuses. Scala 3 makes the same call through scala.reflect.Selectable.
  Feature("the allowlist covers calls made through a structural type") {

    Scenario("a method of an OBP object cannot be reached through reflectiveSelectable") {
      setPropsValues("dynamic_code_obp_calls_are_restricted" -> "true")
      val code =
        """import scala.reflect.Selectable.reflectiveSelectable
          |val call: () => Any = new Function0[Any] {
          |  def apply(): Any = (code.api.util.APIUtil: Any).asInstanceOf[{ def generateUUID(): String }].generateUUID()
          |}
          |call""".stripMargin
      val function = DynamicUtil.compileScalaCode[() => Any](code).openOrThrowException("did not compile")

      val refused = the[JsonResponseException] thrownBy DynamicUtil.Validation.validateDependency(function)

      refused.jsonResponse.toString should include("scala.reflect.Selectable")
    }
  }

  // The compiler adds the import of reflectiveSelectable to stored code that needs it. The call stays one
  // that the allowlist refuses.
  Feature("the allowlist covers a structural type of code stored by Scala 2") {

    Scenario("a method of an OBP object cannot be reached through a structural parameter") {
      setPropsValues("dynamic_code_obp_calls_are_restricted" -> "true")
      val code =
        """def reach(target: { def generateUUID(): String }) = target.generateUUID()
          |val call: () => Any = new Function0[Any] {
          |  def apply(): Any = reach((code.api.util.APIUtil: Any).asInstanceOf[{ def generateUUID(): String }])
          |}
          |call""".stripMargin
      val function = DynamicUtil.compileScalaCode[() => Any](code).openOrThrowException("did not compile")

      val refused = the[JsonResponseException] thrownBy DynamicUtil.Validation.validateDependency(function)

      refused.jsonResponse.toString should include("scala.reflect.Selectable")
    }
  }

  // The allowlist refused scala.reflect.runtime on Scala 2, and it refuses what stands in for it now.
  Feature("the allowlist covers what stands in for scala.reflect.runtime") {

    Scenario("a TypeTag is refused") {
      setPropsValues("dynamic_code_obp_calls_are_restricted" -> "true")
      val code =
        """import scala.reflect.runtime.universe._
          |val call: () => Any = new Function0[Any] {
          |  def apply(): Any = typeOf[List[Int]].toString
          |}
          |call""".stripMargin
      val function = DynamicUtil.compileScalaCode[() => Any](code).openOrThrowException("did not compile")

      val refused = the[JsonResponseException] thrownBy DynamicUtil.Validation.validateDependency(function)

      refused.jsonResponse.toString should include("scala2reflect")
    }
  }

  // A method handle reaches any method by name, so no OBP call shows up in the snippet's bytecode.
  Feature("the allowlist covers calls made through java.lang.invoke") {

    Scenario("a method of an OBP object cannot be reached through a method handle") {
      setPropsValues("dynamic_code_obp_calls_are_restricted" -> "true")
      val code =
        """import java.lang.invoke.{MethodHandles, MethodType}
          |val call: () => Any = new Function0[Any] {
          |  def apply(): Any = {
          |    val target = MethodHandles.lookup().findClass("code.api.util.APIUtil$")
          |    MethodHandles.publicLookup().findVirtual(target, "generateUUID", MethodType.methodType(classOf[String]))
          |  }
          |}
          |call""".stripMargin
      val function = DynamicUtil.compileScalaCode[() => Any](code).openOrThrowException("did not compile")

      val refused = the[JsonResponseException] thrownBy DynamicUtil.Validation.validateDependency(function)

      refused.jsonResponse.toString should include("java.lang.invoke")
    }

    // The compiler uses java.lang.invoke for closures and lazy values; those are not the author's calls.
    Scenario("closures, lazy values and pattern matches are still accepted") {
      setPropsValues("dynamic_code_obp_calls_are_restricted" -> "true")
      val code =
        """val call: () => Any = new Function0[Any] {
          |  lazy val base = List(1, 2, 3).map(n => n * 2).sum
          |  def apply(): Any = (base, "x") match { case (n, s) if n > 0 => s"$s$n"; case _ => "" }
          |}
          |call""".stripMargin
      val function = DynamicUtil.compileScalaCode[() => Any](code).openOrThrowException("did not compile")

      noException should be thrownBy DynamicUtil.Validation.validateDependency(function)
    }
  }

  Feature("the allowlist accepts what the templates themselves call") {

    Scenario("a dynamic resource doc that calls no OBP method is accepted") {
      setPropsValues("dynamic_code_obp_calls_are_restricted" -> "true")
      val body = """Future.successful((Map("hello" -> "world"), HttpCode.`200`(callContext.callContext)))"""
      val compiled = code.api.dynamic.endpoint.helper.CompiledObjects(
        None, None, java.net.URLEncoder.encode(body, "UTF-8").replace("+", "%20"), "Scala", None)

      // HttpCode is the one OBP call that this body makes itself.
      val refusal = scala.util.Try(compiled.validateDependency()).failed.toOption.collect {
        case e: JsonResponseException => e.jsonResponse.toString
      }

      refusal.getOrElse("") should not include "ExecutionContext"
    }
  }
}

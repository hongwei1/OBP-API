package code.api.v6_0_0

import code.abacrule.AbacRuleExamples
import code.api.util.APIUtil.OAuth._
import code.api.util.ApiRole.{canCreateAbacRule, canGetAbacRule}
import code.entitlement.Entitlement
import code.setup.DefaultUsers
import org.json4s._
import org.json4s.native.Serialization.write
import org.scalatest.Tag

/** The ABAC rule examples that OBP publishes have to be rules that OBP accepts. */
class AbacRuleExamplesTest extends V600ServerSetup with DefaultUsers {

  object RuleExamples extends Tag("abacRuleExamples")

  private def refusal(name: String, ruleCode: String): Option[String] = {
    val request = (v6_0_0_Request / "management" / "abac-rules" / "validate").POST <@ (user1)
    val response = makePostRequest(request, write(Map("rule_code" -> ruleCode)))
    response.code should equal(200)
    // A rule that grants most users access (OBP-38011) has compiled and run: that refusal is about
    // what the rule allows, and "allow all" is an example of exactly such a rule.
    val tooPermissive = (response.body \ "message").values.toString.startsWith("OBP-38011") ||
      (response.body \ "error").values.toString.startsWith("OBP-38011")
    if ((response.body \ "valid") == JBool(true) || tooPermissive) None
    else Some(s"$name: ${(response.body \ "error").values.toString.take(200)}")
  }

  private def grantRoles(): Unit = List(canCreateAbacRule, canGetAbacRule).foreach { role =>
    Entitlement.entitlement.vend.addEntitlement("", resourceUser1.userId, role.toString)
  }

  feature("ABAC rule examples") {
    scenario("every example of the rules schema is accepted", RuleExamples) {
      grantRoles()
      val response = makeGetRequest((v6_0_0_Request / "management" / "abac-rules-schema").GET <@ (user1))
      response.code should equal(200)
      val examples = (response.body \ "examples").children.map(example =>
        (example \ "rule_name").values.toString -> (example \ "rule_code").values.toString)
      examples should not be empty
      examples.flatMap { case (name, code) => refusal(name, code) } shouldBe Nil
    }

    scenario("every rule of AbacRuleExamples is accepted", RuleExamples) {
      grantRoles()
      val rules = AbacRuleExamples.getClass.getDeclaredMethods.toList
        .filter(method => method.getName.endsWith("Rule") && method.getParameterCount == 0 && method.getReturnType == classOf[String])
        .sortBy(_.getName)
        // The examples are written to be pasted into a JSON request.
        .map(method => method.getName -> method.invoke(AbacRuleExamples).toString.replace("\\\"", "\""))
      rules should not be empty
      rules.flatMap { case (name, code) => refusal(name, code) } shouldBe Nil
    }
  }
}

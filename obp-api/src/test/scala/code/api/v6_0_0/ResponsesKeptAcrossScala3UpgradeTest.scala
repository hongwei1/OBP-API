package code.api.v6_0_0

import code.api.util.APIUtil.OAuth._
import code.api.util.ApiRole
import code.entitlement.Entitlement
import code.setup.DefaultUsers
import org.json4s._

/**
 * Responses that the Scala 2 build gave and that the upgrade rehearsal
 * (development/upgrade-rehearsal) found to differ on the Scala 3 build.
 */
class ResponsesKeptAcrossScala3UpgradeTest extends V600ServerSetup with DefaultUsers {

  Feature("GET /development/call_context") {
    Scenario("does not return the credentials of the calling Consumer") {
      Entitlement.entitlement.vend.addEntitlement("", resourceUser1.userId, ApiRole.canGetCallContext.toString)

      val response = makeGetRequest((v6_0_0_Request / "development" / "call_context").GET <@ (user1))

      response.code should equal(200)
      (response.body \ "consumer" \ "secret") match {
        case JString(secret) => secret should equal("")
        case JNothing => // the field is left out
        case other => fail(s"unexpected consumer secret field of type ${other.getClass.getSimpleName}")
      }
      (response.body \ "consumer" \ "key") match {
        case JString(key) => key should equal("")
        case JNothing =>
        case other => fail(s"unexpected consumer key field of type ${other.getClass.getSimpleName}")
      }
      com.openbankproject.commons.util.JsonAliases.compactRender(response.body) should not include testConsumer.secret
    }
  }

  Feature("GET /banks/BANK_ID/accounts/ACCOUNT_ID/views/VIEW_ID/has-account-access") {
    Scenario("returns the numeric id of the AccountAccess row") {
      val bankId = testBankId1.value
      val accountId = testAccountId0.value
      val response = makeGetRequest((v6_0_0_Request / "banks" / bankId / "accounts" / accountId /
        "views" / "owner" / "has-account-access").GET <@ (user1))

      response.code should equal(200)
      (response.body \ "has_account_access") should equal(JBool(true))
      val JString(id) = (response.body \ "account_access_id"): @unchecked
      id should fullyMatch regex "[0-9]+"
    }
  }
}

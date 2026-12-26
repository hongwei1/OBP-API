package code.api.v6_0_0

import code.api.util.APIUtil.OAuth._
import code.api.util.ApiRole
import code.branches.MappedBranch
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
      // Nothing else of the application either, such as its owner's email address.
      (response.body \ "consumer") should equal(org.json4s.JObject(List("primaryKeyField" -> org.json4s.JObject(Nil))))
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

  Feature("last_marketing_agreement_signed_date of a User who has not signed") {
    Scenario("is returned as null") {
      Entitlement.entitlement.vend.addEntitlement("", resourceUser1.userId, ApiRole.canGetAnyUser.toString)
      val base = baseRequest / "obp"
      val userId = resourceUser2.userId

      List(
        base / "v4.0.0" / "users" / "user_id" / userId,
        base / "v5.1.0" / "users" / "user_id" / userId,
        base / "v6.0.0" / "users" / "user-id" / userId
      ).foreach { request =>
        val response = makeGetRequest(request.GET <@ (user1))

        response.code should equal(200)
        (response.body \ "last_marketing_agreement_signed_date") should equal(JNull)
      }
    }
  }

  Feature("Branch routing") {
    def branch(id: String, scheme: String, address: String) = MappedBranch.createOrUpdate(
      branchIdRaw = id, bankIdRaw = testBankId1.value, nameRaw = "n",
      line1 = "l", line2 = "", line3 = "", city = "c", county = "", state = "", postCode = "p", countryCode = "GB",
      latitude = 0, longitude = 0, licenseId = "l", licenseName = "l", lobbyHours = "", driveUpHours = "",
      branchRoutingSchemeRaw = scheme, branchRoutingAddressRaw = address,
      lobbyOpenMonday = "00:00", lobbyCloseMonday = "00:00", lobbyOpenTuesday = "00:00", lobbyCloseTuesday = "00:00",
      lobbyOpenWednesday = "00:00", lobbyCloseWednesday = "00:00", lobbyOpenThursday = "00:00", lobbyCloseThursday = "00:00",
      lobbyOpenFriday = "00:00", lobbyCloseFriday = "00:00", lobbyOpenSaturday = "00:00", lobbyCloseSaturday = "00:00",
      lobbyOpenSunday = "00:00", lobbyCloseSunday = "00:00",
      driveUpOpenMonday = null, driveUpCloseMonday = null, driveUpOpenTuesday = null, driveUpCloseTuesday = null,
      driveUpOpenWednesday = null, driveUpCloseWednesday = null, driveUpOpenThursday = null, driveUpCloseThursday = null,
      driveUpOpenFriday = null, driveUpCloseFriday = null, driveUpOpenSaturday = null, driveUpCloseSaturday = null,
      driveUpOpenSunday = null, driveUpCloseSunday = null,
      isAccessibleRaw = null, accessibleFeaturesRaw = null, branchTypeRaw = null, moreInfoRaw = null,
      phoneNumberRaw = null, isDeletedRaw = false)

    Scenario("an empty routing is reported as BRANCH_ID and the branch id") {
      branch("rehearsal-empty-routing", "", "")

      val response = makeGetRequest((v6_0_0_Request / "banks" / testBankId1.value / "branches" / "rehearsal-empty-routing").GET <@ (user1))

      response.code should equal(200)
      (response.body \ "branch_routing" \ "scheme") should equal(JString("BRANCH_ID"))
      (response.body \ "branch_routing" \ "address") should equal(JString("rehearsal-empty-routing"))
    }

    Scenario("a stored routing is reported as it is") {
      branch("rehearsal-own-routing", "OBP", "addr-1")

      val response = makeGetRequest((v6_0_0_Request / "banks" / testBankId1.value / "branches" / "rehearsal-own-routing").GET <@ (user1))

      response.code should equal(200)
      (response.body \ "branch_routing" \ "scheme") should equal(JString("OBP"))
      (response.body \ "branch_routing" \ "address") should equal(JString("addr-1"))
    }
  }

  Feature("The schema of a response that is only true or false") {
    Scenario("is the boolean type, not an object without fields") {
      import code.api.v1_4_0.JSONFactory1_4_0.createTypedBody

      createTypedBody(net.liftweb.common.Full(true)) should
        equal(org.json4s.JObject(List("type" -> JString("boolean"))))
    }
  }
}

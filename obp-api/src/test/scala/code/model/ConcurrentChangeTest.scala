/**
Open Bank Project - API
Copyright (C) 2011-2026, TESOBE GmbH.

This program is free software: you can redistribute it and/or modify
it under the terms of the GNU Affero General Public License as published by
the Free Software Foundation, either version 3 of the License, or
(at your option) any later version.

This program is distributed in the hope that it will be useful,
but WITHOUT ANY WARRANTY; without even the implied warranty of
MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
GNU Affero General Public License for more details.

You should have received a copy of the GNU Affero General Public License
along with this program.  If not, see <http://www.gnu.org/licenses/>.

Email: contact@tesobe.com
TESOBE GmbH.
Osloer Strasse 16/17
Berlin 13359, Germany

This product includes software developed at
TESOBE (http://www.tesobe.com/)

  */

package code.model

import code.api.util.APIUtil
import code.consumer.Consumers
import code.model.dataAccess.{AuthUser, ResourceUser}
import code.organisation.{Organisation, Organisations}
import code.setup.{DefaultUsers, ServerSetup}
import com.openbankproject.commons.model.UserPrimaryKey

import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}

/**
 * A request reads a row, changes what it has to and writes it back. What another request or an administrator changed
 * in that row meanwhile has to stay, as it did when Lift Mapper wrote only the changed fields.
 *
 * Each scenario changes the row in an open transaction, starts the request, and commits while the request is running.
 */
class ConcurrentChangeTest extends ServerSetup with DefaultUsers {

  private def whileAnAdministratorChanges(sql: String, values: Any*)(request: => Any): Unit = {
    val other = APIUtil.vendor.HikariDatasource.ds.getConnection
    try {
      other.setAutoCommit(false)
      val statement = other.prepareStatement(sql)
      values.zipWithIndex.foreach { case (value, i) => statement.setObject(i + 1, value.asInstanceOf[AnyRef]) }
      statement.executeUpdate() shouldBe 1
      statement.close()
      val result = Future(request)(ExecutionContext.global)
      // Long enough for the request to have read the row and to be waiting to write it.
      Thread.sleep(600)
      other.commit()
      Await.result(result, 30.seconds)
      ()
    } finally other.close()
  }

  private def newUser(): AuthUser = {
    val name = s"concurrent-${APIUtil.generateUUID().take(12)}"
    AuthUser(
      firstName = "Ann", lastName = "Annington", email = s"$name@example.com", username = name,
      provider = "http://127.0.0.1:8080", validated = false).withPassword("Password-of-1-user!").saveMe()
  }

  Feature("A change made while a request is writing the same row stays") {

    Scenario("an application is disabled and given a new secret while it signs in") {
      val key = APIUtil.generateUUID()
      Consumers.consumers.vend.getOrCreateConsumer(None, Some(key), Some("first"), None, Some(APIUtil.generateUUID()),
        None, Some(APIUtil.generateUUID()), Some(true), Some("app" + key.take(8)), None, None, None, None, None, None,
        None).isDefined shouldBe true

      whileAnAdministratorChanges("UPDATE consumer SET isactive = ?, secret = ? WHERE key_c = ?", false, "rotated", key) {
        Consumers.consumers.vend.getOrCreateConsumer(None, None, None, Some("aud"), Some(key),
          Some("https://idp.example.com"), Some("sub-" + key), Some(true), Some("app"), None, None, None, None, None,
          None, None)
      }

      val stored = Consumer.findByKey(key).openOrThrowException("no consumer")
      (stored.isActive, stored.secret) shouldBe ((false, "rotated"))
      stored.sub shouldBe "sub-" + key
    }

    Scenario("a password is changed while the user is validated") {
      val user = newUser()
      val newPassword = AuthUser.findByPrimaryKey(user.id).openOrThrowException("no user").withPassword("Another-1-password!")

      whileAnAdministratorChanges("UPDATE authuser SET password_pw = ?, password_slt = ? WHERE id = ?",
        newPassword.passwordPw, newPassword.passwordSlt, user.id) {
        AuthUser.validateAuthUser(UserPrimaryKey(user.user))
      }

      val stored = AuthUser.findByPrimaryKey(user.id).openOrThrowException("no user")
      (stored.passwordPw, stored.validated) shouldBe ((newPassword.passwordPw, true))
    }

    Scenario("a user is deleted while the account is validated") {
      val user = newUser()

      whileAnAdministratorChanges("UPDATE resourceuser SET isdeleted = ? WHERE id = ?", true, user.user) {
        AuthUser.validateAuthUser(UserPrimaryKey(user.user))
      }

      ResourceUser.findByPrimaryKey(user.user).openOrThrowException("no user").isDeleted shouldBe Some(true)
    }

    Scenario("an organisation's status is changed while it is renamed") {
      val organisation = Organisations.createOrganisation(testBankId1.value,
        "before-" + APIUtil.generateUUID().take(8), "description", None, resourceUser1.userId, resourceUser1.userId)
        .openOrThrowException("no organisation")

      whileAnAdministratorChanges("UPDATE obporganisation SET status = ? WHERE organisationid = ?",
        "ARCHIVED", organisation.organisationId) {
        Organisations.updateOrganisation(organisation.organisationId, Some("renamed"), None, None)
      }

      val stored = Organisation.findByOrganisationId(organisation.organisationId).openOrThrowException("no organisation")
      (stored.name, stored.status) shouldBe (("renamed", "ARCHIVED"))
    }
  }
}

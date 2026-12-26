package code.views

import code.api.Constant
import code.api.util.{APIUtil, DoobieUtil}
import code.bankconnectors.DoobieBankAccountRoutingQueries
import code.setup.{DefaultUsers, ServerSetupWithTestData}
import code.views.system.AccountAccess
import com.openbankproject.commons.model.{BankIdAccountId, BankIdAccountIdViewId, ViewId}
import doobie.implicits._
import org.scalatest.Tag

/**
 * A row is changed or removed even when one of the columns that identify it holds NULL, as rows
 * written by an earlier release can.
 */
class NullableColumnRowsTest extends ServerSetupWithTestData with DefaultUsers {

  object NullableColumnRows extends Tag("NullableColumnRows")

  private lazy val bankId = testBankId1
  private lazy val accountId = testAccountId1
  private lazy val viewId = ViewId(Constant.SYSTEM_OWNER_VIEW_ID)
  private lazy val target = BankIdAccountIdViewId(bankId, accountId, viewId)

  // a grant as an earlier release left it: the consumer_id column was added with no value
  private def insertGrantWithNoConsumer(): Unit = {
    DoobieUtil.runUpdate(
      sql"""INSERT INTO accountaccess (user_fk, bank_id, account_id, view_id, consumer_id, createdat, updatedat)
            VALUES (${resourceUser2.userPrimaryKey.value}, ${bankId.value}, ${accountId.value}, ${viewId.value},
             NULL, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)""".update.run)
    ()
  }

  private def grants(): List[AccountAccess] =
    AccountAccess.findByBankIdAccountIdUserPrimaryKey(bankId, accountId, resourceUser2.userPrimaryKey)

  private def clearGrants(): Unit = {
    Views.views.vend.revokeAllAccountAccess(bankId, accountId, resourceUser2)
    ()
  }

  Feature("Revoking access that has no consumer") {

    Scenario("a grant with no consumer is removed by a revoke", NullableColumnRows) {
      clearGrants()
      insertGrantWithNoConsumer()

      Views.views.vend.revokeAccess(target, resourceUser2).openOrThrowException("revoke") should equal(true)
      grants() should equal(Nil)
    }

    Scenario("an older grant with no consumer does not stop the newer one from being revoked", NullableColumnRows) {
      clearGrants()
      insertGrantWithNoConsumer()
      AccountAccess.insert(resourceUser2.userPrimaryKey.value, bankId.value, accountId.value, viewId.value)

      Views.views.vend.revokeAccess(target, resourceUser2)
      Views.views.vend.revokeAccess(target, resourceUser2)

      grants() should equal(Nil)
      val view = Views.views.vend.systemView(viewId).openOrThrowException("owner view")
      APIUtil.hasAccountAccess(view, BankIdAccountId(bankId, accountId), Some(resourceUser2), None) should equal(false)
    }
  }

  Feature("A bank account routing with no scheme") {

    Scenario("its address can be changed and it can be deleted", NullableColumnRows) {
      DoobieBankAccountRoutingQueries.create(bankId, accountId, null, null)
      def unnamed() = DoobieBankAccountRoutingQueries.findAllByBankAccount(bankId, accountId)
        .filter(_.accountRouting.scheme == null)
      unnamed().size should equal(1)

      DoobieBankAccountRoutingQueries.updateAddress(bankId, accountId, null, "12345") should equal(1)
      unnamed().map(_.accountRouting.address) should equal(List("12345"))

      DoobieBankAccountRoutingQueries.deleteByBankAccountScheme(bankId, accountId, null) should equal(1)
      unnamed() should equal(Nil)
    }
  }
}

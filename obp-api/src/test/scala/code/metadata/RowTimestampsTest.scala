package code.metadata

import code.TransactionTypes.DoobieTransactionTypeProvider
import code.api.util.DoobieUtil
import code.api.v2_0_0.TransactionTypeJsonV200
import code.metadata.comments.DoobieComments
import code.metadata.narrative.DoobieNarratives
import code.metadata.tags.DoobieTags
import code.metadata.transactionimages.DoobieTransactionImages
import code.metadata.wheretags.DoobieWhereTags
import code.setup.ServerSetup
import com.openbankproject.commons.model._
import doobie._
import doobie.implicits._

/**
 * A stored row must say when it was written.
 *
 * Builds that used Lift Mapper filled `createdat` on insert and moved `updatedat` on every save, so
 * a store that leaves them out stops keeping that history from the upgrade on.
 */
class RowTimestampsTest extends ServerSetup {

  private val bank = BankId("timestamps-bank")
  private val account = AccountId("timestamps-account")
  private val user = UserPrimaryKey(1L)
  private val view = ViewId("owner")

  private def stamped(table: String, where: Fragment): Unit = {
    val rows = DoobieUtil.runQuery(
      (Fragment.const(s"SELECT COUNT(*) FROM $table WHERE createdat IS NOT NULL AND updatedat IS NOT NULL AND") ++ where)
        .query[Int].unique)
    withClue(s"rows of $table with both timestamps: ") {
      rows shouldBe 1
    }
  }

  Feature("createdat and updatedat on transaction metadata") {

    Scenario("comment, tags, image, where tag and narrative are stamped on insert") {
      val transaction = TransactionId(java.util.UUID.randomUUID().toString)
      val now = new java.util.Date()

      DoobieComments.addComment(bank, account, transaction)(user, view, "comment", now)
      DoobieTags.addTag(bank, account, transaction)(user, view, "tag", now)
      DoobieTags.addTagOnAccount(bank, account)(user, view, "account-tag", now)
      DoobieTransactionImages.addTransactionImage(bank, account, transaction)(
        user, view, "image", now, "https://example.com/image.png")
      DoobieWhereTags.addWhereTag(bank, account, transaction)(user, view, now, 13.4, 52.5)
      DoobieNarratives.setNarrative(bank, account, transaction)("first")

      val ofTransaction = fr"transaction_c = ${transaction.value}"
      stamped("mappedcomment", ofTransaction)
      stamped("mappedtag", ofTransaction)
      stamped("mappedtag", fr"tag = ${"account-tag"}")
      stamped("mappedtransactionimage", ofTransaction)
      stamped("mappedwheretag", ofTransaction)
      stamped("mappednarrative", ofTransaction)
    }

    Scenario("a transaction type is stamped on insert") {
      val id = java.util.UUID.randomUUID().toString
      DoobieTransactionTypeProvider.createOrUpdateTransactionType(TransactionTypeJsonV200(
        TransactionTypeId(id), bank.value, "short-" + id.take(8), "summary", "description",
        AmountOfMoneyJsonV121("EUR", "1")))

      stamped("mappedtransactiontype", fr"mtransactiontypeid = $id")
    }
  }
}

package code.views

import code.api.Constant
import code.model.ViewExtended
import code.setup.ServerSetup
import com.openbankproject.commons.model._

import java.util.Date
import java.util.concurrent.atomic.AtomicInteger

/**
 * An account's routings are read from the database, so moderating a list of transactions of one account
 * must read them once, not once for every transaction.
 */
class ModerateTransactionsRoutingTest extends ServerSetup {

  private class CountingAccount(reads: AtomicInteger) extends BankAccount {
    val bankId = BankId("routing-bank")
    val accountId = AccountId("routing-account")
    val accountType = "CURRENT"
    val balance = BigDecimal(10)
    val currency = "EUR"
    val name = "name"
    val label = "label"
    val number = "1"
    val lastUpdate = new Date()
    val branchId = ""
    val accountRules = Nil
    val accountHolder = ""
    def accountRoutings: List[AccountRouting] = {
      reads.incrementAndGet()
      List(AccountRouting("IBAN", "DE89370400440532013000"))
    }
  }

  private val bank = BankCommons(BankId("routing-bank"), "short", "full", "", "", "OBP", "routing-bank", "", "")

  private def transaction(account: BankAccount, number: Int) = {
    val counterparty = Counterparty(
      nationalIdentifier = "", kind = "", counterpartyId = "c" + number, counterpartyName = "Other",
      thisBankId = account.bankId, thisAccountId = account.accountId,
      otherBankRoutingScheme = "", otherBankRoutingAddress = None,
      otherAccountRoutingScheme = "", otherAccountRoutingAddress = None,
      otherAccountProvider = "", isBeneficiary = false)
    Transaction("uuid" + number, TransactionId("tx" + number), account, counterparty, "SANDBOX_TAN",
      BigDecimal(1), "EUR", None, new Date(), Some(new Date()), BigDecimal(10), Some("COMPLETED"))
  }

  Feature("Moderating the transactions of one account") {

    Scenario("the account's routings are read once, however many transactions there are") {
      val view = MapperViews.getOrCreateSystemView(Constant.SYSTEM_OWNER_VIEW_ID).openOrThrowException("owner view")
      val reads = new AtomicInteger(0)
      val account = new CountingAccount(reads)

      val moderated = ViewExtended(view)
        .moderateTransactionsWithSameAccount(bank, (1 to 20).toList.map(transaction(account, _)))
        .openOrThrowException("moderated transactions")

      moderated.size should equal(20)
      moderated.head.bankAccount.flatMap(_.iban) should equal(Some("DE89370400440532013000"))
      reads.get should equal(1)
    }
  }
}

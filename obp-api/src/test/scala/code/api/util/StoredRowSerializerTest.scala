package code.api.util

import code.model.dataAccess.{MappedBankAccount, ResourceUser}
import code.setup.ServerSetup
import com.openbankproject.commons.model.{BankAccount, User}
import com.openbankproject.commons.util.JsonAliases.compactRender
import org.json4s.{Extraction, Formats, JObject, JString, JValue, jvalue2monadic}

/** A database row sent to a bank by a connector carries the model's field names. */
class StoredRowSerializerTest extends ServerSetup {

  private implicit val jsonFormats: Formats = CustomJsonFormats.formats

  private def fields(json: JValue): Set[String] = json match {
    case JObject(all) => all.map(_._1).toSet
    case other => fail(s"not an object: ${compactRender(other)}")
  }

  feature("JSON of a stored row") {

    scenario("an account carries accountId, balance and accountType, not its column names") {
      val account: BankAccount = MappedBankAccount(1L, "bank-1", "account-1", "EUR", "123", "", 1250L, "name", "CURRENT",
        "label", new java.util.Date(0), "branch-1", "", 0L, "", 0L)
      val json = Extraction.decompose(account)

      fields(json) should equal(Set("accountHolder", "accountId", "accountRoutings", "accountRules", "accountType",
        "balance", "bankId", "branchId", "currency", "label", "lastUpdate", "name", "number"))
      json \ "accountType" should equal(JString("CURRENT"))
      json \ "balance" should equal(JString("12.50"))
    }

    scenario("a user carries userPrimaryKey, not the id column") {
      val user: User = ResourceUser(id = 7L, userId = "user-1", name = "susan")
      val json = Extraction.decompose(user)

      fields(json) should contain("userPrimaryKey")
      fields(json) should contain noneOf("id", "company")
    }
  }
}

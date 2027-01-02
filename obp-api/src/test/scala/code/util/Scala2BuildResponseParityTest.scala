package code.util

import java.util.{Date, UUID}

import scala.concurrent.Await
import scala.concurrent.duration._

import code.api.util.CustomJsonFormats
import code.api.util.{DBUtil, DoobieUtil}
import code.customer.MappedCustomer
import code.dynamicMessageDoc.DynamicMessageDoc
import code.meetings.{MappedMeeting, MappedMeetingInvitee}
import code.metadata.tags.Tags
import code.setup.ServerSetup
import code.util.NullSafeSql._
import doobie.implicits._
import com.openbankproject.commons.model.{AccountId, BankId, ContactDetails, Invitee}
import net.liftweb.common.{Empty, Failure}
import org.json4s.{Extraction, Formats, JNull, jvalue2monadic}

/** What the API stores and answers is the same as on the build that used Lift Mapper. */
class Scala2BuildResponseParityTest extends ServerSetup {

  private val mixedCase = "  John.Doe@Example.COM "
  private val normalised = "john.doe@example.com"

  Feature("email addresses are stored lower case and without surrounding spaces") {

    Scenario("the email of a customer, when it is created and when it is changed") {
      val created = MappedCustomer.insert(bankIdValue = "bank-" + UUID.randomUUID, email = mixedCase,
        faceImageTime = new Date(), faceImageUrl = "u", legalName = "n", mobileNumber = "1", number = "2",
        dateOfBirth = new Date(), relationshipStatus = "s", dependents = 0, highestEducationAttained = "e",
        employmentStatus = "e", kycStatus = true, lastOkDate = new Date(), creditRating = "r",
        creditSource = "s", creditLimitCurrency = "EUR", creditLimitAmount = "1", title = "t",
        branchId = "b", nameSuffix = "s", customerType = "INDIVIDUAL", parentCustomerId = "",
        isPendingAgent = false, isConfirmedAgent = false)
      created.email should equal(normalised)
      MappedCustomer.findByCustomerId(created.customerId).map(_.email).openOr("") should equal(normalised)

      Await.result(code.customer.MappedCustomerProvider.updateCustomerScaData(
        created.customerId, None, Some(" Jane@Example.COM"), None), 10.seconds)
      MappedCustomer.findByCustomerId(created.customerId).map(_.email).openOr("") should equal("jane@example.com")
    }

    Scenario("the emails of the creator and of an invitee of a meeting") {
      val key = MappedMeeting.insert("bank", 1L, "provider", "purpose", new Date(), "session", "c", "s",
        ContactDetails("n", "p", mixedCase))
      MappedMeetingInvitee.insert(key, Invitee(ContactDetails("n", "p", mixedCase), "invited"))

      MappedMeeting.findByKey(key).map(_.creator.email).openOr("") should equal(normalised)
      MappedMeetingInvitee.findAllByMeetingKey(key).map(_.contactDetails.email) should equal(List(normalised))
    }
  }

  Feature("responses keep their shape") {

    Scenario("a system level message doc answers with a null bank_id rather than leaving it out") {
      implicit val formats: Formats = CustomJsonFormats.formats
      val id = UUID.randomUUID.toString
      val doc = DynamicMessageDoc.insert(id, None, "obp.parity." + id, "json", "d", "out", "in", "{}", "{}",
        "", "", "", "body", "Scala", None, None)

      (Extraction.decompose(DynamicMessageDoc.getJsonDynamicMessageDoc(doc)) \ "bank_id") should equal(JNull)
    }

    Scenario("deleting a tag of an account that is not there answers with nothing, not with false") {
      Tags.tags.vend.deleteTagOnAccount(BankId("bank"), AccountId("account"))(UUID.randomUUID.toString) should
        equal(Empty)
    }
  }

  Feature("a request body may carry an explicit null, which is stored and read back as null") {

    val noText: String = null
    val noDate: Date = null

    Scenario("social media handle, KYC document and KYC media without a date") {
      val bank = "bank-" + UUID.randomUUID
      code.socialmedia.MappedSocialMedia.insert(bank, "1", "type", noText, noDate, noDate) should equal(true)
      code.socialmedia.MappedSocialMedia.findAllByBankAndCustomerNumber(bank, "1").map(_.handle) should equal(List(null))

      val document = code.kycdocuments.MappedKycDocumentsProvider.addKycDocuments(
        bank, bank, "d" + bank, "1", "type", noText, noDate, noText, noDate)
      document.map(_.number).openOr("missing") should equal(null)
      code.kycdocuments.MappedKycDocument.findAllByCustomerId(bank).map(_.issueDate) should equal(List(null))

      code.kycmedias.MappedKycMediasProvider.addKycMedias(
        bank, bank, "m" + bank, "1", "type", noText, noDate, noText, noText).isDefined should equal(true)
      code.kycmedias.MappedKycMedia.findAllByCustomerId(bank).map(_.date) should equal(List(null))
    }

    Scenario("a customer message, an endpoint tag and a chat room without their texts") {
      val bank = "bank-" + UUID.randomUUID
      code.customer.MappedCustomerMessage.insertForCustomer(1L, bank, noText, noText, noText, noText)
      code.customer.MappedCustomerMessage.findAllByCustomerKeyAndBank(1L, bank).map(_.message) should equal(List(null))

      val tag = code.endpointTag.EndpointTag.insert(Some(bank), "operation", noText)
      code.endpointTag.EndpointTag.updateById(tag.endpointTagId.get, Some(bank), "operation", noText)
        .map(_.tagName).openOr("missing") should equal(null)

      code.chat.ChatRoom.insert(bank, noText, noText, "user", isOpenRoom = false).description should equal(null)
    }

    Scenario("renaming a chat room to a name that another room has is refused, not thrown") {
      val bank = "bank-" + UUID.randomUUID
      code.chat.ChatRoom.insert(bank, "first", "d", "user", isOpenRoom = false)
      val second = code.chat.ChatRoom.insert(bank, "second", "d", "user", isOpenRoom = false)

      code.chat.ChatRoom.updateNameAndDescription(second.chatRoomId, Some("first"), None) shouldBe a[Failure]
    }
  }

  Feature("an ATM whose columns a Scala 2 build left NULL") {

    Scenario("is read with null, not an empty string, and stays NULL when it is written back") {
      val bank = "bank-" + UUID.randomUUID
      val id = "atm-" + UUID.randomUUID.toString.take(8)
      DoobieUtil.runUpdate(
        sql"INSERT INTO mappedatm (matmid, mbankid, createdat, updatedat) VALUES ($id, $bank, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)".update.run)
      def read() = code.atms.DoobieAtmsProvider.getAtm(BankId(bank), com.openbankproject.commons.model.AtmId(id)).get
      def nullColumns() = DoobieUtil.runQuery(
        sql"""SELECT COUNT(*) FROM mappedatm WHERE matmid = $id AND mname IS NULL AND mline1 IS NULL
              AND mcounty IS NULL AND mlicensename IS NULL AND mopeningtimeonmonday IS NULL
              AND mlocatedat IS NULL AND mmoreinfo IS NULL""".query[Int].unique)

      val atm = read()
      (atm.name, atm.address.line1, atm.meta.license.name) should equal((null, null, null))
      (atm.OpeningTimeOnMonday, atm.locatedAt, atm.moreInfo) should equal((Some(null), Some(null), Some(null)))
      atm.address.county should equal(Some(null))

      code.atms.DoobieAtmsProvider.createOrUpdateAtm(atm).isDefined should equal(true)
      nullColumns() should equal(1)
    }
  }

  Feature("a product, branch or ATM written with a null the request carried") {

    Scenario("is written and read back, and written again, as the Scala 2 build did") {
      val bank = "bank-" + UUID.randomUUID
      def product(name: String) = code.products.MappedProduct.createOrUpdate(
        bank, null, None, name, "c", "f", "s", null, null, null, "d", null, null)
      product("first").code.value should equal(null)
      // Mapper's By(column, null) matched no row, so a second write tried to make a second row. Oracle and
      // SQL Server count two NULL codes of one bank as the same key, so there the unique index refuses it,
      // as it refused the insert Mapper made. The other databases keep both rows.
      def productRows() = DoobieUtil.runQuery(sql"SELECT COUNT(*) FROM mappedproduct WHERE mbankid = $bank".query[Int].unique)
      if (DBUtil.isOracle || DBUtil.isSqlServer) {
        a[java.sql.SQLException] should be thrownBy product("second")
        productRows() should equal(1)
      } else {
        product("second").name should equal("second")
        productRows() should equal(2)
      }
      code.products.MappedProduct.find(bank, null).isDefined should equal(false)

      val id = "atm-" + UUID.randomUUID.toString.take(8)
      DoobieUtil.runUpdate(
        sql"INSERT INTO mappedatm (matmid, mbankid, createdat, updatedat) VALUES ($id, $bank, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)".update.run)
      val atm = code.atms.DoobieAtmsProvider.getAtm(BankId(bank), com.openbankproject.commons.model.AtmId(id)).get
        .asInstanceOf[code.atms.Atms.Atm]
      code.atms.DoobieAtmsProvider.createOrUpdateAtm(atm.copy(atmType = Some(null), phone = Some(null)))
        .isDefined should equal(true)
    }
  }

  Feature("rows whose columns a Scala 2 build left NULL") {

    Scenario("do not fail on an attribute nobody asks the type of") {
      val bank = "bank-" + UUID.randomUUID
      DoobieUtil.runUpdate(sql"INSERT INTO bankattribute (bankid_) VALUES ($bank)".update.run)
      val rows = scala.concurrent.Await.result(
        code.bankattribute.DoobieBankAttributeProvider.getBankAttributesFromProvider(BankId(bank)),
        scala.concurrent.duration.Duration(10, "seconds"))
      rows.map(_.map(row => (row.attributeType, row.name, row.isActive))) should equal(
        net.liftweb.common.Full(List((null, null, None))))
    }

    Scenario("give null for a comment, a tag and a narrative") {
      val bank = "bank-" + UUID.randomUUID
      val (account, transaction) = ("account", "transaction")
      val view = com.openbankproject.commons.model.ViewId("owner")
      DoobieUtil.runUpdate(sql"""INSERT INTO mappedcomment (bank, account, transaction_c, view_c)
                                 VALUES ($bank, $account, $transaction, ${view.value})""".update.run)
      DoobieUtil.runUpdate(sql"""INSERT INTO mappedtag (bank, account, transaction_c, view_c)
                                 VALUES ($bank, $account, $transaction, ${view.value})""".update.run)
      DoobieUtil.runUpdate(sql"""INSERT INTO mappednarrative (bank, account, transaction_c)
                                 VALUES ($bank, $account, $transaction)""".update.run)
      val ids = (BankId(bank), com.openbankproject.commons.model.AccountId(account),
        com.openbankproject.commons.model.TransactionId(transaction))

      val comment = code.metadata.comments.DoobieComments.getComments(ids._1, ids._2, ids._3)(view).head
      (comment.id_, comment.text, comment.replyToID, comment.datePosted) should equal((null, null, null, null))
      val tag = code.metadata.tags.DoobieTags.getTags(ids._1, ids._2, ids._3)(view).head
      (tag.id_, tag.value, tag.datePosted) should equal((null, null, null))
      code.metadata.narrative.DoobieNarratives.getNarrative(ids._1, ids._2, ids._3)() should equal(null)
    }
  }

  Feature("integer columns a Scala 2 build left NULL") {

    Scenario("are read as 0, not as the default a new row gets") {
      val bank = "bank-" + UUID.randomUUID
      DoobieUtil.runUpdate(sql"INSERT INTO amqp_bank_broker (bank_id) VALUES ($bank)".update.run)
      code.amqpbroker.AmqpBankBroker.findByBankId(bank).map(_.port) should equal(net.liftweb.common.Full(0))

      DoobieUtil.runUpdate(sql"""INSERT INTO counterpartylimit (bankid, accountid, viewid, counterpartyid)
                                 VALUES ($bank, 'a', 'v', 'c')""".update.run)
      val limit = scala.concurrent.Await.result(
        code.counterpartylimit.DoobieCounterpartyLimitProvider.getCounterpartyLimit(bank, "a", "v", "c"),
        scala.concurrent.duration.Duration(10, "seconds")).openOrThrowException("the limit just inserted")
      (limit.maxNumberOfMonthlyTransactions, limit.maxNumberOfYearlyTransactions, limit.maxNumberOfTransactions) should
        equal((0, 0, 0))
    }
  }
}

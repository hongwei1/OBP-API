package code.util

import java.util.{Date, UUID}

import scala.concurrent.Await
import scala.concurrent.duration._

import code.api.util.CustomJsonFormats
import code.customer.MappedCustomer
import code.dynamicMessageDoc.DynamicMessageDoc
import code.meetings.{MappedMeeting, MappedMeetingInvitee}
import code.metadata.tags.Tags
import code.setup.ServerSetup
import com.openbankproject.commons.model.{AccountId, BankId, ContactDetails, Invitee}
import net.liftweb.common.Empty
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
}

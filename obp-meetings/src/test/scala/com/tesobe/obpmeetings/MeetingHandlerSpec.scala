package com.tesobe.obpmeetings

import com.openbankproject.commons.dto._
import com.openbankproject.commons.model._
import com.openbankproject.commons.util.JsonSerializers
import com.tesobe.obpservicekit.{ApiError, Database, DbConfig, ObpIdentity, Request}
import org.json4s._
import org.json4s.native.JsonMethods.parse
import org.json4s.native.Serialization.write
import org.scalatest.BeforeAndAfterEach
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.Date

class MeetingHandlerSpec extends AnyFlatSpec with Matchers with BeforeAndAfterEach {
  private implicit val formats: Formats = JsonSerializers.nullTolerateFormats

  private var db: Database = _
  private var store: MeetingStore = _
  private var handler: MeetingHandler = _

  override def beforeEach(): Unit = {
    db = new Database(DbConfig(s"jdbc:h2:mem:meetings_test_${System.nanoTime()};MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "", 2), "test", Schema.all)
    db.migrate()
    store = new MeetingStore(db)
    handler = new MeetingHandler(store)
  }

  override def afterEach(): Unit = db.close()

  private val cc = OutboundAdapterCallContext(correlationId = "corr-1")
  private def user(userId: String): User = UserCommons(UserPrimaryKey(1L), userId, userId, "http://127.0.0.1:8080", s"$userId@example.com", userId)
  private val staff = user("staff-1")
  private val customer = user("customer-1")
  private val stranger = user("stranger-1")
  private val when = new Date(1765000000000L)
  private def call(name: String, request: AnyRef): JValue = parse(handler.handle(name, write(request)))

  private def create(at: Date = when, bankId: String = "bank-1"): MeetingCommons =
    call("obp_create_meeting", OutBoundCreateMeeting(cc, BankId(bankId), staff, customer, "tokbox", "onboarding", at,
      "session-1", "customer-token", "staff-token", ContactDetails("Carla Creator", "+49 30 1234", "carla@example.com"),
      List(Invitee(ContactDetails("Ian Invitee", "+49 30 5678", "ian@example.com"), "invited"))))
      .extract[InBoundCreateMeeting].data

  "A meeting" should "be created with an id of its own and keep both users" in {
    val created = create()
    created.meetingId should not be empty
    created.present shouldBe MeetingPresent(staffUserId = "staff-1", customerUserId = "customer-1")
    created.keys shouldBe MeetingKeys("session-1", "customer-token", "staff-token")
    created.invitees.map(_.contactDetails.name) shouldBe List("Ian Invitee")
  }

  it should "be listed for the customer and for the staff user, with its invitees" in {
    val created = create()
    for (who <- List(staff, customer)) {
      val listed = call("obp_get_meetings", OutBoundGetMeetings(cc, BankId("bank-1"), who)).extract[InBoundGetMeetings]
      listed.inboundAdapterCallContext.correlationId shouldBe "corr-1"
      listed.data.map(_.meetingId) shouldBe List(created.meetingId)
      listed.data.head.when shouldBe when
      listed.data.head.creator.email shouldBe "carla@example.com"
      listed.data.head.invitees shouldBe List(Invitee(ContactDetails("Ian Invitee", "+49 30 5678", "ian@example.com"), "invited"))
    }
  }

  it should "not be shown to a user who takes no part in it, or at another bank" in {
    val created = create()
    call("obp_get_meetings", OutBoundGetMeetings(cc, BankId("bank-1"), stranger)).extract[InBoundGetMeetings].data shouldBe Nil
    call("obp_get_meetings", OutBoundGetMeetings(cc, BankId("bank-2"), customer)).extract[InBoundGetMeetings].data shouldBe Nil
    val asStranger = call("obp_get_meeting", OutBoundGetMeeting(cc, BankId("bank-1"), stranger, created.meetingId)).extract[InBoundGetMeeting]
    asStranger.status.hasNoError shouldBe true
    asStranger.data shouldBe null
  }

  it should "be returned by its id to a user who takes part" in {
    val created = create()
    call("obp_get_meeting", OutBoundGetMeeting(cc, BankId("bank-1"), customer, created.meetingId)).extract[InBoundGetMeeting].data.meetingId shouldBe created.meetingId
  }

  "A request with a user that has no userId" should "get an error message and store nothing" in {
    val json = parse(handler.handle("obp_get_meetings", """{"bankId":{"value":"bank-1"},"user":{}}"""))
    ErrorMessage.isErrorMessage(json) shouldBe true
  }

  // ---- the service's own endpoint

  private val identity = new ObpIdentity("http://unused", cacheSeconds = 0, fetch = Some { credentials =>
    credentials.getOrElse("authorization", "") match {
      case "DirectLogin token=customer" => (200, """{"user_id":"customer-1","username":"customer","entitlements":{"list":[]}}""")
      case _ => (401, """{"code":401,"message":"OBP-20001: User not logged in. Authentication is required!"}""")
    }
  })

  private def upcoming(authorization: String) = {
    val route = new MeetingApi(store, identity).routes.head
    val path = "/obp-meetings/v1/banks/bank-1/meetings/upcoming"
    val params = route.matches("GET", path.split("/").toList.filter(_.nonEmpty)).get
    route.handler(Request("GET", path, params, Map.empty, if (authorization.isEmpty) Map.empty else Map("authorization" -> authorization), ""))
  }

  "GET meetings/upcoming" should "need a logged in user" in {
    intercept[ApiError](upcoming("")).status shouldBe 401
  }

  it should "list only the meetings of the caller that have not started, the next one first" in {
    val now = System.currentTimeMillis()
    create(at = new Date(now - 3600000L))
    val later = create(at = new Date(now + 7200000L))
    val sooner = create(at = new Date(now + 3600000L))
    create(at = new Date(now + 3600000L), bankId = "bank-2")

    val response = upcoming("DirectLogin token=customer")
    response.status shouldBe 200
    response.json.extract[UpcomingMeetingsJson].meetings.map(_.meeting_id) shouldBe List(sooner.meetingId, later.meetingId)
  }
}

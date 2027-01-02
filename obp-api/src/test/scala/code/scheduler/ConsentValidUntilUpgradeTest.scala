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

package code.scheduler

import code.api.berlin.group.ConstantsBG
import code.api.util.liquibase.LiquibaseSchemaSetup
import code.api.util.{APIUtil, DBUtil}
import code.consent.{ConsentStatus, MappedConsent}
import code.setup.ServerSetup
import com.openbankproject.commons.util.ApiStandards
import liquibase.Scope
import liquibase.changelog.FastCheckService

import java.sql.{Connection, PreparedStatement}
import java.time.{LocalDate, LocalDateTime, LocalTime}

/**
 * A Scala 2 build kept the last day of a consent in a DATE column, and its expiry jobs compared dates, so the consent
 * could be used until that day was over. The column is a timestamp now, and the jobs compare it with the current time.
 */
class ConsentValidUntilUpgradeTest extends ServerSetup {

  private val changesets = List(
    "mappedconsent-mvaliduntil-date-to-timestamp",
    "mappedconsent-mvaliduntil-end-of-day",
    "mappedconsent-mvaliduntil-to-timestamp")

  private def withConnection[A](work: Connection => A): A = {
    val connection = APIUtil.vendor.HikariDatasource.ds.getConnection
    try {
      val result = work(connection)
      if (!connection.getAutoCommit) connection.commit()
      result
    } finally connection.close()
  }

  private def change(sql: String, bind: PreparedStatement => Unit = _ => ()): Unit = withConnection { connection =>
    val statement = connection.prepareStatement(sql)
    try {
      bind(statement)
      statement.executeUpdate()
      ()
    } finally statement.close()
  }

  private def driver: String = APIUtil.getPropsValue("db.driver", "org.h2.Driver")

  /** Give the column the type it had in a Scala 2 build. */
  private def makeValidUntilADate(): Unit = {
    // Oracle changes the type of an empty column only, and the other rows of this test database do not matter.
    change("UPDATE mappedconsent SET mvaliduntil = NULL")
    change(
      if (DBUtil.isSqlServer) "ALTER TABLE mappedconsent ALTER COLUMN mvaliduntil DATE"
      else if (driver.contains("postgresql")) "ALTER TABLE mappedconsent ALTER COLUMN mvaliduntil TYPE DATE"
      else if (driver.contains("mysql") || driver.contains("mariadb")) "ALTER TABLE mappedconsent MODIFY mvaliduntil DATE"
      else if (driver.contains("oracle")) "ALTER TABLE mappedconsent MODIFY (mvaliduntil DATE)"
      else "ALTER TABLE mappedconsent ALTER COLUMN mvaliduntil SET DATA TYPE DATE")
  }

  /** What a start of the application does on a database that has not seen these changesets. */
  private def upgrade(): Unit = {
    changesets.foreach(id => change("DELETE FROM DATABASECHANGELOG WHERE ID = ?", _.setString(1, id)))
    // Liquibase remembers, for the life of the process, that this database was up to date.
    Scope.getCurrentScope.getSingleton(classOf[FastCheckService]).clearCache()
    LiquibaseSchemaSetup.bringUpToDate(APIUtil.vendor.HikariDatasource.ds)
  }

  private def insert(consentId: String, status: String, standard: String, validUntil: Option[LocalDate]): Unit =
    change("INSERT INTO mappedconsent (mconsentid, consent_reference_id, muserid, mstatus, mapistandard, mvaliduntil) VALUES (?, ?, ?, ?, ?, ?)", { statement =>
        statement.setString(1, consentId)
        // Unique, and SQL Server lets only one row have none.
        statement.setString(2, APIUtil.generateUUID())
        statement.setString(3, "consent-valid-until-upgrade")
        statement.setString(4, status)
        statement.setString(5, standard)
        statement.setDate(6, validUntil.map(java.sql.Date.valueOf).orNull)
    })

  private def stored(consentId: String): MappedConsent =
    MappedConsent.findByConsentId(consentId).openOrThrowException(s"no consent $consentId")

  Feature("A database in which the last day of a consent was a date can be upgraded") {

    Scenario("a consent can still be used on its last day, and not after it") {
      val today = LocalDate.now()
      val yesterday = today.minusDays(1)
      val berlinGroup = ConstantsBG.berlinGroupVersion1.apiStandard
      val kinds = List(
        "bg" -> (ConsentStatus.valid.toString, berlinGroup),
        "obp" -> (ConsentStatus.ACCEPTED.toString, ApiStandards.obp.toString))
      val run = APIUtil.generateUUID().take(8)
      def id(kind: String, day: String): String = s"$kind-$day-$run"
      try {
        Given("the column is a date, as a Scala 2 build left it")
        makeValidUntilADate()

        And("consents whose last day is today, was yesterday, or is not set")
        kinds.foreach { case (kind, (status, standard)) =>
          insert(id(kind, "today"), status, standard, Some(today))
          insert(id(kind, "yesterday"), status, standard, Some(yesterday))
          insert(id(kind, "none"), status, standard, None)
        }

        When("the database is upgraded and the expiry jobs run")
        upgrade()
        ConsentScheduler.expiredBerlinGroupConsents()
        ConsentScheduler.expiredObpConsents()

        Then("the consents of today and those without a last day are as they were")
        kinds.foreach { case (kind, (status, _)) =>
          stored(id(kind, "today")).status shouldBe status
          stored(id(kind, "none")).status shouldBe status
          stored(id(kind, "none")).validUntil shouldBe null
        }

        And("the consents of yesterday have expired")
        stored(id("bg", "yesterday")).status shouldBe ConsentStatus.expired.toString
        stored(id("obp", "yesterday")).status shouldBe ConsentStatus.EXPIRED.toString

        And("the last day now runs to its end")
        new java.sql.Timestamp(stored(id("bg", "today")).validUntil.getTime).toLocalDateTime shouldBe
          LocalDateTime.of(today, LocalTime.of(23, 59, 59))
      } finally {
        change("DELETE FROM mappedconsent WHERE muserid = ?", _.setString(1, "consent-valid-until-upgrade"))
        // Leaves the column a timestamp, whatever the scenario got to.
        upgrade()
      }
    }
  }
}

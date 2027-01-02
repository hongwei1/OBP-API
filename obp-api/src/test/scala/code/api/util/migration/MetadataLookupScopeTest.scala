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
package code.api.util.migration

import code.api.util.APIUtil
import code.api.util.migration.Migration.DbFunction
import code.setup.ServerSetup
import net.liftweb.db.DB
import net.liftweb.util.DefaultConnectionIdentifier
import org.scalatest.Tag

/**
 * The legacy migrations ask JDBC metadata whether a table, a column or an index is there, and act on
 * the answer. The answer must be about the database and schema the application uses. MySQL calls a
 * schema a database, and its driver searches every database the login can see unless it is given one,
 * so a second OBP database on the same server made a missing table look present.
 */
class MetadataLookupScopeTest extends ServerSetup {

  object MetadataLookupScope extends Tag("MetadataLookupScope")

  private val driver = APIUtil.getPropsValue("db.driver").openOr("org.h2.Driver")
  private val otherSchema = "obp_suite_elsewhere"
  private val table = "metadatascopeprobe"
  private val index = "metadatascopeprobe_name"

  private def execute(sql: String): Unit = DB.use(DefaultConnectionIdentifier) { connection =>
    val statement = connection.createStatement()
    try statement.execute(sql) finally statement.close()
    if (!connection.getAutoCommit) connection.commit()
  }

  feature("Looking up tables, columns and indexes") {
    scenario("a table of another schema is not taken for one of this schema", MetadataLookupScope) {
      // Oracle has no CREATE SCHEMA of this kind, and its login only sees its own tables.
      assume(!driver.contains("oracle"))
      execute(s"CREATE SCHEMA $otherSchema")
      try {
        execute(s"CREATE TABLE $otherSchema.$table (name VARCHAR(20))")
        execute(s"CREATE INDEX $index ON $otherSchema.$table (name)")
        try {
          DbFunction.tableExistsByName(table) shouldBe false
          DbFunction.columnExistsByName(table, "name") shouldBe false
          DbFunction.indexExistsByName(table, index) shouldBe false
          DbFunction.columnMaxLength(table, "name") shouldBe None
        } finally execute(s"DROP TABLE $otherSchema.$table")
      } finally execute(s"DROP SCHEMA $otherSchema")
    }
  }
}

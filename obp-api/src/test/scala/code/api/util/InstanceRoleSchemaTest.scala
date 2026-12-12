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
package code.api.util

import bootstrap.liftweb.ToSchemify
import code.setup.ServerSetup
import net.liftweb.mapper.{DB, DefaultConnectionIdentifier, Schemifier}

/**
 * A process whose role does not prepare the schema asks Schemifier what it would still change, and
 * refuses to start when that is anything at all. That only works if the answer is empty on a schema
 * that is ready, and not empty on one that is not.
 */
class InstanceRoleSchemaTest extends ServerSetup {

  private def missingStatements: List[String] = Schemifier.schemify(false, Schemifier.neverF _, ToSchemify.models: _*)

  feature("A process that does not prepare the schema checks it") {
    scenario("the schema is ready: nothing is missing") {
      missingStatements shouldBe Nil
    }

    scenario("a column is missing: the check names its table") {
      val table = code.scheduler.JobScheduler.dbTableName
      DB.runUpdate(s"ALTER TABLE $table DROP COLUMN apiinstanceid", Nil)
      try missingStatements.mkString("\n").toLowerCase should include(table.toLowerCase)
      finally Schemifier.schemify(true, Schemifier.neverF _, code.scheduler.JobScheduler)
      missingStatements shouldBe Nil
    }
  }
}

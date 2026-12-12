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

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import code.api.util.http4s.ProbeApp
import org.http4s.{Method, Request, Status, Uri}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class InstanceRoleTest extends AnyFlatSpec with Matchers {

  "The default role" should "do everything, as a process without the prop always has" in {
    InstanceRole.current shouldBe InstanceRole.All
    InstanceRole.All.preparesSchema shouldBe true
    InstanceRole.All.servesApi shouldBe true
    InstanceRole.All.servesGrpc shouldBe true
    InstanceRole.All.runsJobs shouldBe true
    InstanceRole.All.endsAfterBoot shouldBe false
  }

  "The separate roles" should "together do everything, with one owner for the schema and one for the jobs" in {
    val separate = InstanceRole.values.filterNot(_ == InstanceRole.All)
    separate.filter(_.preparesSchema) shouldBe List(InstanceRole.Migrator)
    separate.filter(_.runsJobs) shouldBe List(InstanceRole.Worker)
    separate.filter(_.servesApi) shouldBe List(InstanceRole.Web)
    separate.filter(_.servesGrpc) shouldBe List(InstanceRole.Web, InstanceRole.Realtime)
    separate.filter(_.endsAfterBoot) shouldBe List(InstanceRole.Migrator)
  }

  "parse" should "accept each role by name, ignoring case and spaces" in {
    InstanceRole.values.foreach(role => InstanceRole.parse(role.name) shouldBe Right(role))
    InstanceRole.parse(" Worker ") shouldBe Right(InstanceRole.Worker)
  }

  it should "refuse an unknown role and name the valid ones" in {
    val problem = InstanceRole.parse("wroker").left.getOrElse("")
    problem should include("wroker")
    InstanceRole.values.foreach(role => problem should include(role.name))
  }

  "A process that cannot boot" should "end when it has its own role, or a role that does not exist" in {
    InstanceRole.endsWhenBootFails(None) shouldBe false
    InstanceRole.endsWhenBootFails(Some("all")) shouldBe false
    InstanceRole.endsWhenBootFails(Some("worker")) shouldBe true
    InstanceRole.endsWhenBootFails(Some("wroker")) shouldBe true
  }

  "ProbeApp" should "answer the liveness probe and no API request" in {
    def statusOf(path: String): Status =
      ProbeApp.httpApp.run(Request[IO](Method.GET, Uri.unsafeFromString(path))).map(_.status).unsafeRunSync()
    statusOf("/health") shouldBe Status.Ok
    statusOf("/obp/v5.1.0/root") shouldBe Status.NotFound
    statusOf("/obp/v5.1.0/banks") shouldBe Status.NotFound
  }
}

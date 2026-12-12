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

import net.liftweb.common.Full

/**
 * What this process does, chosen with the prop `instance.role`. One build of OBP-API can run as several
 * processes that share a database and a Redis: see docs/operations/SPLIT_DEPLOYMENT.md.
 *
 * @param name            the value of the prop
 * @param preparesSchema  creates and migrates the schema and adds the data OBP needs to run
 * @param servesApi       answers API requests; otherwise only the probes (/health, /status, /alive)
 * @param servesGrpc      starts the gRPC server, when grpc.server.enabled is true
 * @param runsJobs        starts the background jobs and the message listeners
 */
sealed abstract class InstanceRole(
  val name: String,
  val preparesSchema: Boolean = false,
  val servesApi: Boolean = false,
  val servesGrpc: Boolean = false,
  val runsJobs: Boolean = false
) {
  /** A process with nothing to serve and no jobs ends once the schema is ready. */
  final def endsAfterBoot: Boolean = !servesApi && !servesGrpc && !runsJobs
}

object InstanceRole {
  /** Everything in one process. The default. */
  case object All extends InstanceRole("all", preparesSchema = true, servesApi = true, servesGrpc = true, runsJobs = true)
  case object Migrator extends InstanceRole("migrator", preparesSchema = true)
  case object Web extends InstanceRole("web", servesApi = true, servesGrpc = true)
  case object Worker extends InstanceRole("worker", runsJobs = true)
  case object Realtime extends InstanceRole("realtime", servesGrpc = true)

  val values: List[InstanceRole] = List(All, Migrator, Web, Worker, Realtime)

  val PropName = "instance.role"

  /**
   * An unknown value is an error, not the default: a misspelt role that ran everything would start a
   * second set of background jobs.
   */
  def parse(value: String): Either[String, InstanceRole] =
    values.find(_.name == value.trim.toLowerCase)
      .toRight(s"The prop $PropName is '$value'. It must be one of: ${values.map(_.name).mkString(", ")}.")

  /** The role of this process. */
  lazy val current: InstanceRole = APIUtil.getPropsValue(PropName) match {
    case Full(value) => parse(value).fold(problem => throw new IllegalArgumentException(problem), identity)
    case _ => All
  }

  /** Whether this process has to end when it cannot boot, so that the platform it runs on starts it again. */
  def endsWhenBootFails: Boolean = endsWhenBootFails(APIUtil.getPropsValue(PropName).toOption)

  /** Reads the prop, not `current`: a misspelt role is itself a reason why the boot fails. */
  private[util] def endsWhenBootFails(configured: Option[String]): Boolean =
    !configured.forall(parse(_) == Right(All))
}

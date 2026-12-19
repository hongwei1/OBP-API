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

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.file.{Files, Path, Paths}
import scala.io.Source
import scala.jdk.CollectionConverters._

/**
 * Checks the module rules of docs/architecture/SERVICE_DECOMPOSITION.md: which parts of the code base may
 * refer to which others.
 *
 * References that break a rule today are listed in module_boundary_exceptions.txt, one file per line. The
 * test fails when a file that is not listed breaks a rule, and when a listed file no longer does, so the list
 * can only become shorter.
 */
class ModuleBoundaryTest extends AnyFlatSpec with Matchers {

  import ModuleBoundaryTest._

  "moduleOf" should "place each package in its module" in {
    moduleOf("api/util/APIUtil.scala") shouldBe Base
    moduleOf("bankconnectors/Connector.scala") shouldBe Base
    moduleOf("telemetry/Telemetry.scala") shouldBe Base
    moduleOf("api/v6_0_0/Http4s600.scala") shouldBe ApiObp
    moduleOf("api/UKOpenBanking/v3_1_0/Http4sUKOBv310.scala") shouldBe StandardUkob
    moduleOf("api/berlin/group/ConstantsBG.scala") shouldBe StandardBg
    moduleOf("api/util/DynamicUtil.scala") shouldBe Dynamic
    moduleOf("dynamicEntity/DynamicEntityProvider.scala") shouldBe Dynamic
    moduleOf("obp/grpc/ObpGrpcServer.scala") shouldBe Realtime
    moduleOf("scheduler/JobScheduler.scala") shouldBe Jobs
    moduleOf("transactionstatus/TransactionRequestStatusScheduler.scala") shouldBe Jobs
  }

  "referencesIn" should "find imports and qualified names, and ignore comments and text" in {
    referencesIn("import code.api.berlin.group.ConstantsBG") shouldBe Set(StandardBg)
    referencesIn("import code.api.v6_0_0.{A, B}") shouldBe Set(ApiObp)
    referencesIn("  val x = code.chat.ChatRoom.create") shouldBe Set(Realtime)
    referencesIn("import code.scheduler._") shouldBe Set(Jobs)
    referencesIn("// see code.scheduler.JobScheduler") shouldBe empty
    referencesIn("""log("code.scheduler.JobScheduler")""") shouldBe empty
  }

  "The modules" should "only refer to the modules they may depend on" in {
    val found = violations()
    found.size should be > 0 // an empty result means the sources were not found, not that all rules hold
    val listed = exceptions()
    val added = found.keySet -- listed
    val fixed = listed -- found.keySet

    withClue(
      s"""These files refer to a module they may not depend on (see docs/architecture/SERVICE_DECOMPOSITION.md).
         |Move the shared code into the base, or turn the reference round:
         |${added.toList.sorted.map(v => s"$v:${found(v)}").mkString("\n")}
         |""".stripMargin) {
      added shouldBe empty
    }
    withClue(
      s"""These files no longer break a rule. Delete their lines from $ExceptionsFile:
         |${fixed.toList.sorted.mkString("\n")}
         |""".stripMargin) {
      fixed shouldBe empty
    }
  }
}

object ModuleBoundaryTest {

  val Base = "base"
  val ApiObp = "api-obp"
  val StandardUkob = "standard-ukob"
  val StandardBg = "standard-bg"
  val Dynamic = "dynamic"
  val Realtime = "realtime"
  val Jobs = "jobs"

  private val ExceptionsFile = "module_boundary_exceptions.txt"

  /** What each module may refer to besides itself and the base. */
  private val mayAlsoUse: Map[String, Set[String]] = Map(
    Base -> Set.empty,
    StandardUkob -> Set.empty,
    StandardBg -> Set.empty,
    Dynamic -> Set.empty,
    Realtime -> Set.empty,
    // The jobs clean up and archive data of these two.
    Jobs -> Set(Dynamic, Realtime),
    // The OBP versions hold the management endpoints of these three.
    ApiObp -> Set(Dynamic, Realtime, Jobs)
  )

  /** These put the application together, so they refer to every module. */
  private val assembly: Set[String] = Set(
    "api/util/http4s/Http4sApp.scala",
    "api/util/ResourceDocRegistry.scala",
    "telemetry/TelemetryBindings.scala"
  )

  /** The module of a path below the package `code`. */
  def moduleOf(path: String): String = path.split("/").toList match {
    case "api" :: "util" :: name :: _ if name.startsWith("DynamicUtil") => Dynamic
    case "api" :: version :: _ if version.matches("v\\d.*") || version == "ResourceDocs1_4_0" => ApiObp
    case "api" :: "UKOpenBanking" :: _ => StandardUkob
    case "api" :: "berlin" :: _ => StandardBg
    case "api" :: "dynamic" :: _ => Dynamic
    case name :: _ if name.toLowerCase.startsWith("dynamic") || name == "abacrule" => Dynamic
    case ("obp" | "chat" | "signal" | "logcache" | "metricsstream") :: _ => Realtime
    // The transaction request status job is in the folder transactionstatus and the package transactionStatusScheduler.
    case ("scheduler" | "retention" | "transactionstatus" | "transactionStatusScheduler") :: _ => Jobs
    case _ => Base
  }

  private val reference = """\bcode((?:\.\w+)+)""".r

  /** The modules a line of source refers to by a name that starts with `code.` */
  def referencesIn(line: String): Set[String] = {
    val trimmed = line.trim
    if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) Set.empty
    else {
      val withoutText = line.replaceAll("\"[^\"]*\"", "\"\"")
      reference.findAllMatchIn(withoutText).map(m => moduleOf(m.group(1).drop(1).replace('.', '/'))).toSet
    }
  }

  private def sourceRoot: Path =
    List("src/main/scala/code", "obp-api/src/main/scala/code").map(Paths.get(_)).find(Files.isDirectory(_))
      .getOrElse(throw new IllegalStateException(s"No sources found from ${Paths.get("").toAbsolutePath}"))

  /** Each file that breaks a rule as "from -> to path", with the first line that does so. */
  private def violations(): Map[String, Int] = {
    val root = sourceRoot
    val stream = Files.walk(root)
    try {
      val found = for {
        file <- stream.iterator.asScala.toList if file.toString.endsWith(".scala")
        path = root.relativize(file).toString.replace('\\', '/')
        if !assembly.contains(path)
        from = moduleOf(path)
        (line, index) <- Files.readAllLines(file).asScala.toList.zipWithIndex
        to <- referencesIn(line)
        if to != from && to != Base && !mayAlsoUse(from).contains(to)
      } yield s"$from -> $to $path" -> (index + 1)
      found.groupBy(_._1).map { case (violation, lines) => violation -> lines.map(_._2).min }
    } finally stream.close()
  }

  private def exceptions(): Set[String] = {
    val source = Source.fromInputStream(getClass.getClassLoader.getResourceAsStream(ExceptionsFile), "UTF-8")
    try source.getLines().map(_.trim).filter(line => line.nonEmpty && !line.startsWith("#")).toSet
    finally source.close()
  }
}

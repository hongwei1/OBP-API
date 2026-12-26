package code.util

import java.nio.file.{Files, Path, Paths}

import code.api.util.{DBUtil, DoobieUtil}
import code.setup.ServerSetup
import code.util.NullSafeSql._
import doobie._
import doobie.implicits._
import doobie.implicits.javasql._

import scala.jdk.CollectionConverters._

object NullSafeSqlTest {
  case class Row(id: Int, at: java.sql.Timestamp)
}

class NullSafeSqlTest extends ServerSetup {

  private val nothing: String = null
  private val never: java.sql.Timestamp = null
  private val noAmount: BigDecimal = null

  // What a CAST may name differs: MySQL and MariaDB take neither VARCHAR nor TIMESTAMP (MySQL), and
  // TIMESTAMP on SQL Server is the row version, not a time.
  private lazy val textType = Fragment.const(if (DBUtil.isMySql) "CHAR(10)" else "VARCHAR(10)")
  private lazy val timeType = Fragment.const(
    if (DBUtil.isMySql) "DATETIME" else if (DBUtil.isSqlServer) "DATETIME2" else "TIMESTAMP")

  Feature("a null value is written and read as NULL, as Lift Mapper did") {

    Scenario("binding a null String, Timestamp and BigDecimal") {
      DoobieUtil.runQuery(
        sql"SELECT CASE WHEN CAST($nothing AS $textType) IS NULL THEN 1 ELSE 0 END".query[Int].unique) should equal(1)
      DoobieUtil.runQuery(
        sql"SELECT CASE WHEN CAST($never AS $timeType) IS NULL THEN 1 ELSE 0 END".query[Int].unique) should equal(1)
      DoobieUtil.runQuery(
        sql"SELECT CASE WHEN CAST($noAmount AS DECIMAL(10,2)) IS NULL THEN 1 ELSE 0 END".query[Int].unique) should equal(1)
    }

    Scenario("binding Some(null)") {
      val text: Option[String] = Some(null)
      val time: Option[java.sql.Timestamp] = Some(null)
      val amount: Option[BigDecimal] = Some(null)
      DoobieUtil.runQuery(sql"""SELECT CASE WHEN CAST($text AS $textType) IS NULL AND CAST($time AS $timeType) IS NULL
                                AND CAST($amount AS DECIMAL(10,2)) IS NULL THEN 1 ELSE 0 END""".query[Int].unique) should equal(1)
    }

    Scenario("reading NULL into a plain type gives null, and into an Option gives None") {
      val row = sql"""SELECT CAST(NULL AS $textType), CAST(NULL AS $timeType), CAST(NULL AS $textType),
                             CAST('a' AS $textType)"""
      DoobieUtil.runQuery(row.query[(String, java.sql.Timestamp, Option[String], Option[String])].unique) should
        equal((null, null, None, Some("a")))
      DoobieUtil.runQuery(sql"SELECT CAST(NULL AS $textType)".query[Option[String]].unique) should equal(None)
    }
  }

  Feature("NULL in the last column of a row") {

    // doobie reads the last element of a tuple or case class as `A *: EmptyTuple`.
    Scenario("is read as null there too") {
      DoobieUtil.runQuery(sql"SELECT 1, CAST(NULL AS $textType)".query[(Int, String)].unique) should equal((1, null))
      DoobieUtil.runQuery(sql"SELECT 1, CAST(NULL AS $timeType)".query[(Int, java.sql.Timestamp)].unique) should
        equal((1, null))
      DoobieUtil.runQuery(sql"SELECT 1, CAST(NULL AS DATE)".query[(Int, java.sql.Date)].unique) should equal((1, null))
      DoobieUtil.runQuery(sql"SELECT 1, CAST(NULL AS DECIMAL(10,2))".query[(Int, BigDecimal)].unique) should
        equal((1, null))
      DoobieUtil.runQuery(sql"SELECT 1, CAST(NULL AS $timeType)".query[NullSafeSqlTest.Row].unique) should
        equal(NullSafeSqlTest.Row(1, null))
      DoobieUtil.runQuery(sql"SELECT 1, CAST(NULL AS $textType)".query[(Int, Option[String])].unique) should
        equal((1, None))
    }
  }

  Feature("every file that writes SQL with doobie uses these instances") {

    Scenario("no file with a doobie interpolator lacks the import") {
      val sources = Seq("src/main/scala", "obp-api/src/main/scala").map(Paths.get(_)).find(Files.isDirectory(_)).get
      val interpolator = """(?<![\w.])(sql|fr|fr0)"""".r
      def lacksImport(file: Path): Boolean = {
        val text = Files.readString(file)
        file.toString.endsWith(".scala") && text.contains("import doobie") &&
          interpolator.findFirstIn(text).isDefined && !text.contains("import code.util.NullSafeSql._")
      }
      Files.walk(sources).iterator.asScala.filter(Files.isRegularFile(_)).filter(lacksImport).map(_.toString).toList should
        equal(Nil)
    }
  }
}

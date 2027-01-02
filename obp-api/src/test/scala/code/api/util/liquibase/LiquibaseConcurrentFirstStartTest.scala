package code.api.util.liquibase

import org.h2.jdbcx.JdbcDataSource
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.lang.reflect.{InvocationHandler, InvocationTargetException, Method, Proxy}
import java.sql.{Connection, Statement}
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/**
 * Two instances starting together on a database Liquibase has never seen both find its own tables
 * missing and both create them, because it creates them before it takes the lock. The one that
 * comes second has to carry on, not end its start.
 */
class LiquibaseConcurrentFirstStartTest extends AnyFlatSpec with Matchers {

  private def h2(name: String): JdbcDataSource = {
    val dataSource = new JdbcDataSource
    dataSource.setURL(s"jdbc:h2:mem:$name;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1")
    dataSource.setUser("sa")
    dataSource
  }

  private def proxy[T](kind: Class[T])(handle: (Method, Array[AnyRef]) => AnyRef): T =
    kind.cast(Proxy.newProxyInstance(getClass.getClassLoader, Array[Class[_]](kind), new InvocationHandler {
      override def invoke(self: AnyRef, method: Method, args: Array[AnyRef]): AnyRef = handle(method, args)
    }))

  private def call(target: AnyRef, method: Method, args: Array[AnyRef]): AnyRef =
    try method.invoke(target, Option(args).getOrElse(Array.empty[AnyRef]): _*)
    catch { case e: InvocationTargetException => throw e.getCause }

  /** Hands out connections on which `before` sees each statement just ahead of the database. */
  private def watching(real: DataSource, opened: AtomicInteger)(before: String => Unit): DataSource =
    proxy(classOf[DataSource]) { (method, args) =>
      call(real, method, args) match {
        case connection: Connection =>
          opened.incrementAndGet()
          proxy(classOf[Connection]) { (m, a) =>
            call(connection, m, a) match {
              case statement: Statement if m.getName == "createStatement" =>
                proxy(classOf[Statement]) { (sm, sa) =>
                  if (sm.getName.startsWith("execute") && sa != null) before(sa(0).toString)
                  call(statement, sm, sa)
                }
              case other => other
            }
          }
        case other => other
      }
    }

  private def execute(dataSource: DataSource, sql: String): Unit = {
    val connection = dataSource.getConnection
    try { connection.createStatement().execute(sql); () } finally connection.close()
  }

  private def count(dataSource: DataSource, sql: String): Int = {
    val connection = dataSource.getConnection
    try {
      val rows = connection.createStatement().executeQuery(sql)
      rows.next()
      rows.getInt(1)
    } finally connection.close()
  }

  List("DATABASECHANGELOGLOCK", "DATABASECHANGELOG").foreach { table =>
    s"A start that loses the race to create $table" should "bring the database up to date" in {
      val real = h2(s"race_$table")
      var lost = false
      val dataSource = watching(real, new AtomicInteger) { sql =>
        if (!lost && sql.matches(s"(?is)CREATE TABLE (\\S*\\.)?$table\\b.*")) {
          lost = true
          execute(real, sql) // the other instance, first
        }
      }

      LiquibaseSchemaSetup.bringUpToDate(dataSource)

      lost shouldBe true
      count(real, "SELECT COUNT(*) FROM DATABASECHANGELOG") should be > 0
    }
  }

  "A start that fails for another reason" should "end at once" in {
    val opened = new AtomicInteger
    val dataSource = watching(h2("other_failure"), opened) { sql =>
      if (sql.matches("(?is)CREATE TABLE (?!\\S*DATABASECHANGELOG).*"))
        throw new java.sql.SQLException("no room left")
    }

    val failure = the[Exception] thrownBy LiquibaseSchemaSetup.bringUpToDate(dataSource)

    Iterator.iterate[Throwable](failure)(_.getCause).takeWhile(_ != null).map(_.getMessage).mkString should include("no room left")
    opened.get shouldBe 1
  }

  "The failed statements that are tried again" should "be those that set up Liquibase's own tables" in {
    def lost(sql: String) = LiquibaseSchemaSetup.lostRaceForLiquibaseTables(
      new RuntimeException("update failed", new RuntimeException(s"already there [Failed SQL: $sql]")))

    lost("(0) CREATE TABLE public.databasechangelog (ID VARCHAR(255) NOT NULL)") shouldBe true
    lost("(2714) CREATE TABLE [dbo].[DATABASECHANGELOGLOCK] ([ID] int NOT NULL)") shouldBe true
    lost("(955) CREATE TABLE SYSTEM.DATABASECHANGELOG (ID VARCHAR2(255))") shouldBe true
    lost("(1050) CREATE TABLE obp.DATABASECHANGELOGLOCK (ID INT NOT NULL)") shouldBe true
    lost("(0) INSERT INTO public.databasechangeloglock (ID, LOCKED) VALUES (1, FALSE)") shouldBe true

    lost("(0) INSERT INTO public.databasechangelog (ID) VALUES ('1')") shouldBe false
    lost("(0) CREATE TABLE public.databasechangelog_archive (ID INT)") shouldBe false
    lost("(0) CREATE TABLE public.bank (ID INT)") shouldBe false
    lost("(0) CREATE INDEX i ON public.databasechangelog (ID)") shouldBe false
    LiquibaseSchemaSetup.lostRaceForLiquibaseTables(new RuntimeException("something else")) shouldBe false
  }
}

package code.api.util.liquibase

import java.lang.reflect.{InvocationHandler, InvocationTargetException, Method, Proxy}
import java.sql.{Connection, DriverManager, SQLException, Statement}
import java.util.concurrent.{ConcurrentHashMap, CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** Two starts at the same time on an empty database of the vendor under test, held at each place where both can write. */
class VendorFirstStartRaceTest extends AnyFlatSpec with Matchers {

  private def proxy[T](as: Class[T])(handle: (Method, Array[AnyRef]) => AnyRef): T =
    as.cast(Proxy.newProxyInstance(getClass.getClassLoader, Array[Class[_]](as), new InvocationHandler {
      override def invoke(self: AnyRef, method: Method, args: Array[AnyRef]): AnyRef = handle(method, args)
    }))

  private def call(target: AnyRef, method: Method, args: Array[AnyRef]): AnyRef =
    try method.invoke(target, Option(args).getOrElse(Array.empty[AnyRef]): _*)
    catch { case e: InvocationTargetException => throw e.getCause }

  private def connect(db: String): Connection = {
    val url = sys.env("RACE_URL").replace("{db}", db)
    sys.env.get("RACE_USER").filter(_.nonEmpty) match {
      case Some(user) => DriverManager.getConnection(url, user.replace("{db}", db), sys.env("RACE_PASSWORD"))
      case None => DriverManager.getConnection(url)
    }
  }

  /** What a statement does to Liquibase's own tables: "CREATE LOG", "CREATE LOCK", "INSERT LOCK", or nothing of interest. */
  private def step(sql: String): Option[String] = {
    val head = sql.trim.takeWhile(_ != '(').toUpperCase.replaceAll("[\"`\\[\\]]", "").trim
    val table = head.split("[\\s.]+").last
    val verb = if (head.startsWith("CREATE TABLE")) "CREATE" else if (head.startsWith("INSERT INTO")) "INSERT" else ""
    (verb, table) match {
      case ("CREATE", "DATABASECHANGELOG") => Some("CREATE LOG")
      case ("CREATE", "DATABASECHANGELOGLOCK") => Some("CREATE LOCK")
      case ("INSERT", "DATABASECHANGELOGLOCK") => Some("INSERT LOCK")
      case _ => None
    }
  }

  private def dataSource(db: String, who: String, lost: ConcurrentHashMap[String, String])(before: String => Unit): DataSource =
    proxy(classOf[DataSource]) { (method, _) =>
      require(method.getName == "getConnection", method.getName)
      val connection = connect(db)
      proxy(classOf[Connection]) { (m, a) =>
        call(connection, m, a) match {
          case statement: Statement if m.getName == "createStatement" =>
            proxy(classOf[Statement]) { (sm, sa) =>
              val what = if (sm.getName.startsWith("execute") && sa != null) step(sa(0).toString) else None
              what.foreach(before)
              try call(statement, sm, sa)
              catch { case e: SQLException =>
                what.foreach(w => lost.put(s"$who: $w", s"${e.getErrorCode}/${e.getSQLState} ${e.getMessage.take(120).replace('\n', ' ')}"))
                throw e
              }
            }
          case other => other
        }
      }
    }

  private def scalar(db: String, sql: String): Int = {
    val c = connect(db)
    try { val rs = c.createStatement().executeQuery(sql); rs.next(); rs.getInt(1) } finally c.close()
  }

  List("CREATE LOCK" -> "race1", "CREATE LOG" -> "race2", "INSERT LOCK" -> "race3").foreach { case (place, db) =>
    s"Two starts held at $place" should "both bring the database up to date" in {
      val lost = new ConcurrentHashMap[String, String]
      val arrived = new CountDownLatch(2)
      val firstArrived = new CountDownLatch(1)
      val arrivals = new AtomicInteger
      def hold(who: String)(what: String): Unit = {
        println(s"RACE $place | $who reaches $what")
        if (what == place && arrivals.incrementAndGet() <= 2) {
          firstArrived.countDown()
          arrived.countDown()
          println(s"RACE $place | $who goes on, both there: ${arrived.await(30, TimeUnit.SECONDS)}")
        }
      }
      val failures = new ConcurrentHashMap[String, Throwable]
      def start(who: String): Thread = {
        val t = new Thread(() =>
          try LiquibaseSchemaSetup.bringUpToDate(dataSource(db, who, lost)(hold(who)))
          catch { case e: Throwable => failures.put(who, e); () })
        t.start()
        t
      }
      val a = start("A")
      // The second start has to find the lock table there and empty, so it waits until the first one is about to fill it.
      if (place == "INSERT LOCK") firstArrived.await(120, TimeUnit.SECONDS)
      val b = start("B")
      a.join(); b.join()

      lost.forEach((k, v) => println(s"RACE $place | LOST by $k | $v"))
      failures.forEach((k, v) => println(s"RACE $place | FAILED $k | ${Iterator.iterate(v)(_.getCause).takeWhile(_ != null).map(_.getMessage).mkString(" <- ").take(600)}"))
      failures.isEmpty shouldBe true
      val all = scalar(db, "SELECT COUNT(*) FROM DATABASECHANGELOG")
      val twice = scalar(db, "SELECT COUNT(*) FROM (SELECT ID, AUTHOR, FILENAME FROM DATABASECHANGELOG GROUP BY ID, AUTHOR, FILENAME HAVING COUNT(*) > 1) d")
      val lockRows = scalar(db, "SELECT COUNT(*) FROM DATABASECHANGELOGLOCK")
      println(s"RACE $place | RESULT changesets $all, recorded twice $twice, lock rows $lockRows, statements lost ${lost.size}")
      twice shouldBe 0
      lockRows shouldBe 1
      all should be > 400
    }
  }
}

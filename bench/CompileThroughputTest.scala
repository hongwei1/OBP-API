package code.api.util

import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch}

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class CompileThroughputTest extends AnyFlatSpec with Matchers {
  private def code(i: Int): String =
    s"""case class Row$i(name: String, amount: Int)
       |val rule: (Int, String) => Int = (a, b) => {
       |  val rows = (1 to a).toList.map(n => Row$i(b + n, n + $i)).filter(_.amount % 3 != 0)
       |  rows.groupBy(_.name.length).map { case (k, v) => k + v.map(_.amount).sum }.sum
       |}
       |rule""".stripMargin
  private def expected(i: Int): Int = {
    val rows = (1 to 7).toList.map(n => ("x" + n, n + i)).filter(_._2 % 3 != 0)
    rows.groupBy(_._1.length).map { case (k, v) => k + v.map(_._2).sum }.sum
  }
  private def seconds(from: Long): Double = (System.nanoTime() - from) / 1e9
  private def one(i: Int): Unit =
    DynamicUtil.compileScalaCode[(Int, String) => Int](code(i)).openOrThrowException("does not compile")(7, "x") shouldBe expected(i)

  // Written for Scala 2: Scala 3 refuses `do ... while` until its compatibility settings are used.
  private def old(i: Int): String =
    s"""val rule: (Int, String) => Int = (a, b) => { var n = 0; do { n = n + $i } while (n < a); val s: String = a + b; n + s.length }
       |rule""".stripMargin
  private def oldExpected(i: Int): Int = { var n = 0; while ({ n = n + i; n < 7 }) (); n + 2 }
  private def refused(i: Int): String = s"""val rule: (Int, String) => Int = (a, b) => { val x: Int = "no$i"; a.nothing$i(b) }\nrule"""

  "Compiling dynamic code" should "be measured" in {
    val label = s"${sys.env.getOrElse("MODE", "scala2")}/${sys.env.getOrElse("SUGGEST", "-")}/${sys.env.getOrElse("RENEW", "-")}"
    val bean = java.lang.management.ManagementFactory.getMemoryPoolMXBeans
    def peak(): Long = { var t = 0L; bean.forEach(b => if (b.getType == java.lang.management.MemoryType.HEAP) t += b.getPeakUsage.getUsed); bean.forEach(_.resetPeakUsage()); t / 1048576 }
    def heap(): Long = { System.gc(); Thread.sleep(700); val r = Runtime.getRuntime; (r.totalMemory - r.freeMemory) / 1048576 }
    def fails(i: Int): Unit = DynamicUtil.compileScalaCode[Any](refused(i)).isDefined shouldBe false
    def runsOld(i: Int): Unit = DynamicUtil.compileScalaCode[(Int, String) => Int](old(i)).openOrThrowException("does not compile")(7, "x") shouldBe oldExpected(i)
    def series(name: String, from: Int, n: Int)(f: Int => Unit): Unit = {
      peak(); val ts = (from until from + n).map { i => val t = System.nanoTime(); f(i); seconds(t) }.sorted
      println(f"BENCH $label | $name, one after another: middle ${ts(n / 2)}%.3f s, longest ${ts.last}%.3f s, heap peak ${peak()} MiB, after gc ${heap()} MiB")
    }
    def together(name: String, from: Int, n: Int)(f: Int => Unit): Unit = {
      heap(); peak()
      val times = new ConcurrentLinkedQueue[Double]; val wrong = new ConcurrentLinkedQueue[String]; val go = new CountDownLatch(1); var start = 0L
      val threads = (from until from + n).map(i => new Thread(() => { go.await(); try { f(i); times.add(seconds(start)); () } catch { case e: Throwable => println("BENCH thread failed: " + e.toString.take(200)); wrong.add(e.toString.take(200)); () } }))
      threads.foreach(_.start()); start = System.nanoTime(); go.countDown(); threads.foreach(_.join())
      val sorted = scala.jdk.CollectionConverters.IteratorHasAsScala(times.iterator()).asScala.toList.sorted
      println(f"BENCH $label | $n $name at once: ${sorted.size} right, ${wrong.size} wrong ${Option(wrong.peek()).getOrElse("")}, done in ${seconds(start)}%.0f s, within 55 s ${sorted.count(_ <= 55)}, heap peak ${peak()} MiB, after gc ${heap()} MiB")
    }
    one(100000)
    println(s"BENCH $label | heap at the start ${heap()} MiB, max ${Runtime.getRuntime.maxMemory / 1048576}")
    series("good code", 1, 30)(one)
    if (sys.env.get("MODE").contains("warm")) series("refused code", 1, 10)(fails)
    series("old code", 1, 10)(runsOld)
    series("good code again", 101, 60)(one)
    together("good", 1000, 400)(one)
    together("old", 2000, 60)(runsOld)
    together("refused", 3000, 60)(fails)
  }
}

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

  "Compiling dynamic code" should "be measured" in {
    val label = sys.env.getOrElse("MODE", "scala2")
    val cold = System.nanoTime(); one(100000)
    println(f"BENCH $label | first compile ${seconds(cold)}%.1f s, processors ${Runtime.getRuntime.availableProcessors}")
    DynamicUtil.compileScalaCode[Any]("val x: Int = \"no\"; x").isDefined shouldBe false
    val rows = new ConcurrentLinkedQueue[Double]; val wrong = new ConcurrentLinkedQueue[String]
    val n = 400; val go = new CountDownLatch(1)
    var from = 0L
    val threads = (1 to n).map(i => new Thread(() => { go.await(); try { one(i); rows.add(seconds(from)); () } catch { case e: Throwable => wrong.add(e.toString.take(200)); () } }))
    threads.foreach(_.start()); from = System.nanoTime(); go.countDown(); threads.foreach(_.join())
    val all = seconds(from)
    val sorted = scala.jdk.CollectionConverters.IteratorHasAsScala(rows.iterator()).asScala.toList.sorted
    println(f"BENCH $label | $n at once: ${sorted.size} right, ${wrong.size} wrong, all done in $all%.0f s, ${n / all}%.1f per second, within 55 s: ${sorted.count(_ <= 55)}, first ${sorted.headOption.getOrElse(-1.0)}%.1f s, middle ${sorted.lift(sorted.size / 2).getOrElse(-1.0)}%.1f s")
    if (!wrong.isEmpty) println("BENCH wrong: " + wrong.peek())
    val single = (1001 to 1040).map { i => val t = System.nanoTime(); one(i); seconds(t) }.sorted
    println(f"BENCH $label | one after another, warm: middle ${single(20)}%.3f s, longest ${single.last}%.3f s")
    System.gc(); Thread.sleep(1000)
    val r = Runtime.getRuntime
    println(s"BENCH $label | heap after gc ${(r.totalMemory - r.freeMemory) / 1048576} MiB")
    val again = System.nanoTime(); (2001 to 4000).foreach(one)
    System.gc(); Thread.sleep(1000)
    println(f"BENCH $label | 2000 more took ${seconds(again)}%.0f s, heap after gc ${(r.totalMemory - r.freeMemory) / 1048576} MiB")
    wrong.size shouldBe 0
  }
}

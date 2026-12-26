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
    def heap(): Long = { System.gc(); Thread.sleep(700); val r = Runtime.getRuntime; (r.totalMemory - r.freeMemory) / 1048576 }
    println(s"BENCH $label | heap after 1 compile ${heap()} MiB")
    var done = 0
    List(2, 10, 50, 100, 200, 400).foreach { upTo =>
      val t = System.nanoTime(); val from = done
      while (done < upTo) { done += 1; one(done) }
      println(f"BENCH $label | $done compiles, ${seconds(t) / (upTo - from)}%.3f s each, heap ${heap()} MiB")
    }
    val out = java.lang.management.ManagementFactory.getPlatformMBeanServer.invoke(
      new javax.management.ObjectName("com.sun.management:type=DiagnosticCommand"), "gcClassHistogram",
      Array[AnyRef](Array.empty[String]), Array(classOf[Array[String]].getName)).toString
    out.split("\n").take(28).foreach(l => println("BENCH histo " + l.trim))
    CompileThroughputTest.forget()
    println(s"BENCH $label | heap after the compilers were dropped ${heap()} MiB")
  }
}
object CompileThroughputTest {
  def forget(): Unit = dynamiccompiler.CompilerRuns.forget()
}

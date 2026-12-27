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
    assume(sys.env.get("ONLY").forall(_ != "isolation"))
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
    series("refused code", 1, 10)(fails)
    series("old code", 1, 10)(runsOld)
    series("good code again", 101, 60)(one)
    together("good", 1000, 400)(one)
    together("old", 2000, 60)(runsOld)
    together("refused", 3000, 60)(fails)
  }

  "Two snippets" should "not affect each other" in {
    def value[T](code: String): T = DynamicUtil.compileScalaCode[T](code).openOrThrowException("does not compile")
    def message(code: String): String = DynamicUtil.compileScalaCode[Any](code) match {
      case f: net.liftweb.common.Failure => f.msg
      case other => fail(s"compiled: $other")
    }
    // The same names with other shapes, one after the other and at once.
    value[String]("case class Same(a: Int)\nSame(1).toString") shouldBe "Same(1)"
    value[String]("case class Same(b: String, c: Int)\nSame(\"x\", 2).toString") shouldBe "Same(x,2)"
    // A name from an earlier snippet is not there for the next one.
    message("Same(3).toString") should include("Same")
    message("DynCompiled_1.result.toString") should include("DynCompiled_1")
    // An implicit of one snippet does not reach the next one.
    value[Int]("implicit val hidden: Int = 41\nimplicitly[Int] + 1") shouldBe 42
    message("implicitly[Int] + 1") should include("Int")
    // A refused snippet changes nothing for the next one, and its message says the same every time.
    val first = message("val x: Int = \"no\"; x")
    val names = """\d+""".r
    (1 to 5).foreach { n => value[Int](s"val y = $n; y * 2") shouldBe n * 2 }
    names.replaceAllIn(message("val x: Int = \"no\" ; x"), "#").take(60) shouldBe names.replaceAllIn(first, "#").take(60)
    // Old syntax after new and the other way round.
    value[Int]("var i = 0; do { i += 1 } while (i < 5); i") shouldBe 5
    if (!sys.env.get("MODE").contains("scala2")) value[Int]("enum Colour { case Red, Blue }\nColour.values.length") shouldBe 2
    value[Int]("var i = 0; do { i += 2 } while (i < 5); i") shouldBe 6
    // A snippet that compiles another one while it runs, more deeply than there are processors.
    def nested(depth: Int): String =
      if (depth == 0) "7" else s"code.api.util.DynamicUtil.compileScalaCode[Int](\"\"\"@@${depth - 1}@@\"\"\").openOrThrowException(\"no\") + 1"
    val source = (1 to 1).map(_ => nested(1).replace("@@0@@", "7 + 0")).head
    value[Int](source) shouldBe 8
    val threads = (1 to 40).map { n =>
      val t = new Thread(() => put(n, scala.util.Try(value[String](s"case class Same(v: Int)\nval k = $n\nSame(k).toString")).getOrElse("failed"))); t.start(); t }
    threads.foreach(_.join())
    (1 to 40).foreach(n => out.get(n) shouldBe s"Same($n)")
    // Many snippets that compile another one, at once: this hangs if a compiler is held while a snippet runs.
    println("BENCH isolation right, without the nested compiles")
    val rounds = 12
    val bad = new ConcurrentLinkedQueue[String]
    (1 to rounds).foreach { r =>
      val inner = (1 to 16).map { n =>
        val k = r * 100 + n
        val t = new Thread(() =>
          try {
            val got = value[Int](nested(1).replace("@@0@@", s"$k + 1000"))
            if (got != k + 1001) { bad.add(s"$k gave $got"); () }
          } catch { case e: Throwable =>
            val w = new java.io.StringWriter; e.printStackTrace(new java.io.PrintWriter(w)); bad.add(s"$k failed: " + w.toString.split("\n").filter(l => !l.contains("scalatest")).take(14).map(_.trim).mkString(" <- ").take(1500)); () })
        t.setDaemon(true); t.start(); t }
      val until = System.currentTimeMillis + 40000
      inner.foreach(t => t.join(math.max(1, until - System.currentTimeMillis)))
      val stuck = inner.filter(_.isAlive)
      if (stuck.nonEmpty) {
        println(s"BENCH nested: round $r, ${stuck.size} threads do not end")
        stuck.foreach { t => bad.add("a thread still runs: " + t.getState + " " + t.getStackTrace.toList.map(_.toString).filter(l => l.contains("ConcurrentHashMap") || l.contains("Semaphore") || l.contains("ScalaCompilerPool") || l.contains("DotcScalaCompiler$.") || l.contains("DynCompiled") || l.contains("ToolBox")).take(12).mkString(" <- ")) }
        bad.forEach(b => println("BENCH nested: " + b.take(900)))
        fail("threads do not end")
      }
    }
    println(s"BENCH nested: ${bad.size} of ${rounds * 16} wrong")
    bad.forEach(b => println("BENCH nested: " + b))
    bad.size shouldBe 0
    println("BENCH isolation right")
  }
  private def put(n: Int, value: String): Unit = { out.put(n, value); () }
  private val out = new java.util.concurrent.ConcurrentHashMap[Int, String]
}

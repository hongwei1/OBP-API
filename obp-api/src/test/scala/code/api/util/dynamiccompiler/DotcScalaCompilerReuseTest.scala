package code.api.util.dynamiccompiler

import code.setup.PropsReset
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.file.Files
import java.util.concurrent.{Callable, Executors, TimeUnit}
import scala.concurrent.duration.DurationInt
import scala.jdk.CollectionConverters._

/**
 * The compiler is used again for one snippet after another. Nothing of a snippet may be left
 * behind for the next one, and a snippet has to give the same result whatever ran before it.
 */
class DotcScalaCompilerReuseTest extends AnyFlatSpec with Matchers with PropsReset {

  private def refusal(code: String) =
    DotcScalaCompiler.check(code).map(d => (d.line, d.column, d.message))

  "A snippet" should "give the same result and messages after refused ones" in {
    val refused = "val a = 1\nval b: String = a\nb"
    val first = refusal(refused)

    DotcScalaCompiler.compile("case class Half(n: Int); val x: Int = \"a\"").isLeft shouldBe true
    DotcScalaCompiler.compile("object Loop extends Loop; 1").isLeft shouldBe true

    refusal(refused) shouldBe first
    DotcScalaCompiler.compile("case class Half(n: Int)\nHalf(2).n") shouldBe Right(2)
  }

  it should "report the message and the line that it reported before compilers were reused" in {
    refusal("val a = 1\nval b: String = a\nb") shouldBe
      List((2, 17, "Found:    (a : Int)\nRequired: String"))
    refusal("val a = 1\n\nmissing(a)") shouldBe List((3, 1, "Not found: missing"))
  }

  it should "not see a class of an earlier snippet" in {
    val first = DotcScalaCompiler.compile("case class Crate(n: Int)\nCrate(1)").getOrElse(fail("refused"))
    val wrapper = first.getClass.getName.takeWhile(_ != '$')

    DotcScalaCompiler.check("Crate(2).n").map(_.message).mkString should startWith("Not found: Crate")
    DotcScalaCompiler.compile(s"$wrapper.Crate(2).n").isLeft shouldBe true
    DotcScalaCompiler.compile("case class Crate(s: String)\nCrate(\"a\").s") shouldBe Right("a")
  }

  it should "not see a definition that an earlier snippet put outside its wrapper" in {
    DotcScalaCompiler.compile("true } }\nobject ObpOutside { def one = 1 }\nobject ObpRest { def two: Any = { true")

    DotcScalaCompiler.compile("ObpOutside.one").isLeft shouldBe true
  }

  it should "not be able to put a definition into a package of OBP" in {
    DotcScalaCompiler.compile("true } }\npackage code.api.util { object ObpInjected }\nobject ObpRest { def two: Any = { true")

    DotcScalaCompiler.check("code.api.util.ObpInjected") should not be empty
  }

  it should "be named in messages without the package it was compiled in" in {
    refusal("case class Crate(n: Int)\nCrate(1).missing").map(_._3).mkString should not include "obpdyn"
    DotcScalaCompiler.compile("case class Crate(n: Int)\nval s: String = Crate(1)\ns")
      .left.getOrElse(fail("the code compiled")).message should not include "obpdyn"
  }

  "A refused snippet" should "be compiled once with each of its texts and settings" in {
    // Four settings, without and with the built-in imports; the snippet has one text only. Code that is
    // nested deeply takes seconds for each run.
    def runs(work: => Any): Int = {
      val before = ScalaCompilerPool.default.sourcesCompiled
      work
      ScalaCompilerPool.default.sourcesCompiled - before
    }

    runs(DotcScalaCompiler.compile("val onceEach: Int = \"compiled\"\nonceEach").isLeft shouldBe true) shouldBe 8
    runs(DotcScalaCompiler.check("val onceEach: Int = \"checked\"\nonceEach") should not be empty) shouldBe 8
  }

  "Snippets compiled at the same time" should "each give their own result" in {
    val threads = Executors.newFixedThreadPool(8)
    try {
      val tasks = (1 to 40).map { n =>
        new Callable[Boolean] {
          override def call(): Boolean =
            if (n % 4 == 0) DotcScalaCompiler.compile(s"val refused$n: String = $n; 1").isLeft
            else DotcScalaCompiler.compile(s"case class Parcel(n: Int)\nParcel($n).n * 2") == Right(n * 2)
        }
      }
      val results = threads.invokeAll(tasks.asJava, 10, TimeUnit.MINUTES).asScala.map(_.get())
      results.count(identity) shouldBe 40
    } finally { threads.shutdownNow(); () }
  }

  "A snippet that compiles another snippet" should "not wait for itself" in {
    val inner = "code.api.util.dynamiccompiler.DotcScalaCompiler.compile(\"40 + 2\")"

    DotcScalaCompiler.compile(s"$inner == Right(42)") shouldBe Right(true)
  }
}

/** When [[ScalaCompilerPool]] makes a new compiler instead of using one again. */
class ScalaCompilerPoolTest extends AnyFlatSpec with Matchers {

  private val settings = List("-classpath", System.getProperty("java.class.path"))

  private def compile(pool: ScalaCompilerPool, code: String): List[String] = {
    val directory = Files.createTempDirectory("obp-compiler-pool-test")
    val source = Files.writeString(directory.resolve("Snippet.scala"), code)
    try pool.compile(settings, source, directory).map(_.message)
    finally {
      val walk = Files.walk(directory)
      try walk.sorted(java.util.Comparator.reverseOrder[java.nio.file.Path]()).forEach(p => Files.delete(p))
      finally walk.close()
    }
  }

  "The pool" should "use one compiler for snippets compiled one after another, also after errors" in {
    val pool = new ScalaCompilerPool(4, 100, 1.minute)

    compile(pool, "object A") shouldBe Nil
    compile(pool, "object B { val x: Int = \"\" }") should not be empty
    compile(pool, "object A") shouldBe Nil
    pool.compilersCreated shouldBe 1
  }

  it should "replace a compiler after its number of runs" in {
    val pool = new ScalaCompilerPool(1, 2, 1.minute)

    (1 to 5).foreach(n => compile(pool, s"object A$n") shouldBe Nil)
    pool.compilersCreated shouldBe 3
  }

  it should "replace a compiler after a run that threw" in {
    val pool = new ScalaCompilerPool(1, 100, 1.minute)
    val directory = Files.createTempDirectory("obp-compiler-pool-test")

    compile(pool, "object A") shouldBe Nil
    a[Throwable] should be thrownBy pool.compile(settings, directory.resolve("Missing.scala"), directory)
    compile(pool, "object A") shouldBe Nil
    pool.compilersCreated shouldBe 2
    Files.delete(directory)
  }

  it should "free the compiler of a thread that had nothing to do" in {
    val pool = new ScalaCompilerPool(1, 100, 100.millis)

    compile(pool, "object A") shouldBe Nil
    Thread.sleep(1000)
    compile(pool, "object A") shouldBe Nil
    pool.compilersCreated shouldBe 2
  }
}

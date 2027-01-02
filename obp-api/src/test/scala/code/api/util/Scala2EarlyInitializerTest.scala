package code.api.util

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * Early initializers in stored code, which Scala 3 does not have. The expected texts are what Scala 2.13.18
 * gave: what was logged, in its order, and the value.
 */
class Scala2EarlyInitializerTest extends AnyFlatSpec with Matchers {

  private def resultOf(body: String): Any = {
    val code =
      "val out = scala.collection.mutable.ListBuffer.empty[String]\n" +
      "def log(s: Any): Unit = out += s.toString\n" +
      "def run = {\n" + body + "}\n" +
      "val result = run\n" +
      "out.mkString(\",\") + \"->\" + result\n"
    DynamicUtil.compileScalaCode[Any](code) match {
      case net.liftweb.common.Full(value) => value
      case other => fail(other.toString)
    }
  }

  "An early initializer" should "be refused, not run differently, where a parent argument has the name of an early value" in {
    val code =
      """val a = 100
        |abstract class P(n: Int) { def a: Int; val seen = n }
        |val x = new { val a = 1 } with P(a)
        |x.seen
        |""".stripMargin

    DynamicUtil.compileScalaCode[Any](code).isEmpty shouldBe true
  }

  it should "run classParent as Scala 2 did" in {
    resultOf(
      """|abstract class P { def a: Int; log("P " + a) }
        |val x = new { val a = 1 } with P
        |x.a
        |""".stripMargin) shouldBe "P 1->1"
  }

  it should "run argsAndTrait as Scala 2 did" in {
    resultOf(
      """|abstract class P(n: Int) { def a: Int; log("P " + n + " " + a) }
        |trait T { val a: Int; log("T " + a) }
        |val x = new { val a = { log("a"); 1 }; val b = { log("b"); a + 1 } } with P({ log("arg"); 3 }) with T { log("body " + b) }
        |x.a + x.b
        |""".stripMargin) shouldBe "a,b,arg,P 3 1,T 1,body 2->3"
  }

  it should "run overrides as Scala 2 did" in {
    resultOf(
      """|trait T { val a: Int = 5; log("T " + a) }
        |val x = new { override val a = 1 } with T
        |x.a
        |""".stripMargin) shouldBe "T 1->1"
  }

  it should "run typed as Scala 2 did" in {
    resultOf(
      """|abstract class P { def names: List[String]; val n = names.size; log("P " + n) }
        |val x = new { val names: List[String] = List("u", "v") } with P
        |x.names.mkString + x.n
        |""".stripMargin) shouldBe "P 2->uv2"
  }

  it should "run variable as Scala 2 did" in {
    resultOf(
      """|trait T { var a: Int; log("T " + a) }
        |class B
        |val x = new { var a: Int = 1 } with B with T
        |x.a += 1
        |x.a
        |""".stripMargin) shouldBe "T 1->2"
  }

  it should "run extra as Scala 2 did" in {
    resultOf(
      """|class P { log("P") }
        |val x = new { val a = 1; val more = "m" } with P
        |x.more + x.a
        |""".stripMargin) shouldBe "P->m1"
  }

  it should "run inLambda as Scala 2 did" in {
    resultOf(
      """|abstract class P { def a: Int; log("P " + a) }
        |List(1, 2).map(i => (new { val a = i * 10 } with P).a).sum
        |""".stripMargin) shouldBe "P 10,P 20->30"
  }

  it should "run anObject as Scala 2 did" in {
    resultOf(
      """|abstract class P { def a: Int; log("P " + a) }
        |object O extends { val a = 4 } with P
        |O.a
        |""".stripMargin) shouldBe "P 4->4"
  }

  it should "run typeParameter as Scala 2 did" in {
    resultOf(
      """|trait T { val a: String; log("T " + a) }
        |class C[X](x: X) extends { val a = x.toString + "!" } with T
        |new C(7).a
        |""".stripMargin) shouldBe "T 7!->7!"
  }

  it should "run twoLists as Scala 2 did" in {
    resultOf(
      """|trait T { val a: Int; log("T " + a) }
        |class C(x: Int)(val y: Int) extends { val a = x + y } with T
        |val c = new C(1)(2)
        |c.a + c.y
        |""".stripMargin) shouldBe "T 3->5"
  }

  it should "run implicitList as Scala 2 did" in {
    resultOf(
      """|trait T { val m: Any; log("T " + m) }
        |class C[+X](x: X)(implicit o: Ordering[String]) extends { val m = o.max(x.toString, "b") } with T
        |new C("a").m
        |""".stripMargin) shouldBe "T b->b"
  }

  it should "run onlyTypeParameter as Scala 2 did" in {
    resultOf(
      """|trait T { val a: Any; log("T " + a) }
        |class C[X] extends { val a = List.empty[X] } with T
        |new C[Int].a
        |""".stripMargin) shouldBe "T List()->List()"
  }

  it should "run multiLine as Scala 2 did" in {
    resultOf(
      """|abstract class P { def a: Int; log("P " + a) }
        |val x = new {
        |  val a = 1
        |  val b = "s" // val c = 2
        |} with P {
        |  def c = a + b
        |}
        |x.c
        |""".stripMargin) shouldBe "P 1->1s"
  }

  it should "run bodyOnNextLine as Scala 2 did" in {
    resultOf(
      """|abstract class P { def a: Int; log("P " + a) }
        |val x = new { val a = 2 } with P
        |{
        |  def c = a * 3
        |}
        |x.c
        |""".stripMargin) shouldBe "P 2->6"
  }

  it should "run twoInitializers as Scala 2 did" in {
    resultOf(
      """|trait T { val a: Int = 0; log("T " + a) }
        |class B
        |val x = new { override val a = 1 } with T
        |val y = new { override val a = x.a + 1 } with B with T
        |x.a + y.a
        |""".stripMargin) shouldBe "T 1,T 2->3"
  }
}

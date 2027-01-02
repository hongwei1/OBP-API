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

  "An early initializer" should "run parentArgSameName as Scala 2 did" in {
    resultOf(
      """|val a = 100
        |abstract class P(n: Int) { def a: Int; val seen = n; log("P " + n + " " + a) }
        |val x = new { val a = 1 } with P(a)
        |x.seen
        |""".stripMargin) shouldBe "P 1 1->1"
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

  it should "run ofClass as Scala 2 did" in {
    resultOf(
      """|abstract class P { def a: Int; log("P " + a) }
        |class C extends { val a = 1 } with P
        |new C().a
        |""".stripMargin) shouldBe "P 1->1"
  }

  it should "run ofClassArgs as Scala 2 did" in {
    resultOf(
      """|abstract class P(n: Int) { def a: Int; def b: Int; log("P " + n + " " + a + " " + b) }
        |trait T { val a: Int; log("T " + a) }
        |class C(x: Int) extends { val a = { log("a"); x + 1 }; val b = { log("b"); a * 2 } } with P({ log("arg"); x * 10 }) with T { log("body " + b) }
        |val c = new C(1)
        |val d = new C(2)
        |c.a + " " + c.b + " " + d.a + " " + d.b
        |""".stripMargin) shouldBe "a,b,arg,P 10 2 4,T 2,body 4,a,b,arg,P 20 3 6,T 3,body 6->2 4 3 6"
  }

  it should "run ofClassOverride as Scala 2 did" in {
    resultOf(
      """|trait T { val a: Int = 5; log("T " + a) }
        |class C extends { override val a = 1 } with T
        |new C().a
        |""".stripMargin) shouldBe "T 1->1"
  }

  it should "run ofClassGeneric as Scala 2 did" in {
    resultOf(
      """|abstract class P { def size: Int; log("P " + size) }
        |class C[X](x: X, more: Int = 2) extends { val items: List[X] = List.fill(more)(x); val size = items.size } with P
        |val c = new C("u")
        |c.items.mkString + c.size + new C(1, more = 3).items.sum
        |""".stripMargin) shouldBe "P 2,P 3->uu23"
  }

  it should "run ofClassLists as Scala 2 did" in {
    resultOf(
      """|abstract class P(s: String) { def a: String; log(s + " " + a) }
        |class C(val n: Int)(m: String, k: => Int) extends { val a = m + n + k } with P(m)
        |val c = new C(3)("v", 4)
        |c.a + c.n
        |""".stripMargin) shouldBe "v v34->v343"
  }

  it should "run ofClassVariable as Scala 2 did" in {
    resultOf(
      """|abstract class P { var a: Int; log("P " + a) }
        |class C(start: Int) extends { var a: Int = start } with P
        |val c = new C(1)
        |c.a += 1
        |c.a
        |""".stripMargin) shouldBe "P 1->2"
  }

  it should "run ofClassSubclass as Scala 2 did" in {
    resultOf(
      """|class B { def hello = "b" }
        |trait T { val name: String; val greeting = "hi " + name }
        |class C(who: String) extends { val name = who.toUpperCase } with B with T
        |class D extends C("d")
        |case class E(k: Int) extends { val name = "e" + k } with B with T
        |object F extends C("f")
        |def show(c: C) = c.greeting + c.hello
        |show(new C("c")) + show(new D) + E(1).greeting + E(1) + show(F)
        |""".stripMargin) shouldBe "->hi Cbhi Dbhi e1E(1)hi Fb"
  }

  it should "run privateVal as Scala 2 did" in {
    resultOf(
      """|abstract class P { def b: Int; log("P " + b) }
        |val x = new { private val a = 1; val b = a + 1 } with P
        |x.b
        |""".stripMargin) shouldBe "P 2->2"
  }

  it should "run privateUsedInBody as Scala 2 did" in {
    resultOf(
      """|abstract class P { def b: Int; log("P " + b) }
        |val x = new { private[this] val a = 5; val b = a + 1 } with P { def c = a * b * 2 }
        |x.c
        |""".stripMargin) shouldBe "P 6->60"
  }

  it should "run varargsTrait as Scala 2 did" in {
    resultOf(
      """|trait T { val n: Int; log("T " + n) }
        |class C(xs: Int*) extends { val n = xs.size } with T
        |new C(1, 2, 3).n
        |""".stripMargin) shouldBe "T 3->3"
  }

  it should "run varargsClass as Scala 2 did" in {
    resultOf(
      """|abstract class P { def n: String; log("P " + n) }
        |class C(name: String, xs: Int*) extends { val n = name + xs.sum } with P
        |new C("s", 1, 2).n
        |""".stripMargin) shouldBe "P s3->s3"
  }

  it should "run implicitListOfClassParent as Scala 2 did" in {
    resultOf(
      """|abstract class P { def m: String; log("P " + m) }
        |class C(x: Int)(implicit o: Ordering[String]) extends { val m = o.max(x.toString, "0") } with P
        |new C(7).m + new C(8)(Ordering.String.reverse).m
        |""".stripMargin) shouldBe "P 7,P 0->70"
  }

  it should "run pattern as Scala 2 did" in {
    resultOf(
      """|abstract class P { def a: Int; def b: String; log("P " + a + b) }
        |val x = new { val (a, b) = (1, "s") } with P
        |x.b + x.a
        |""".stripMargin) shouldBe "P 1s->s1"
  }

  it should "run untypedVar as Scala 2 did" in {
    resultOf(
      """|class B
        |trait T { var a: Int; log("T " + a) }
        |val x = new { var a = 1 } with B with T
        |x.a += 1
        |x.a
        |""".stripMargin) shouldBe "T 1->2"
  }

  it should "run typeInBlock as Scala 2 did" in {
    resultOf(
      """|abstract class P { type K; def a: Int; log("P " + a) }
        |val x = new { type K = Int; val a = 2 } with P
        |val y: x.K = 3
        |x.a + y
        |""".stripMargin) shouldBe "P 2->5"
  }

  it should "run plainTraitEarly as Scala 2 did" in {
    resultOf(
      """|trait T { val a: Int; log("T " + a) }
        |trait U extends { val a = { log("a"); 1 } } with T
        |class C extends U
        |new C().a
        |""".stripMargin) shouldBe "T 0,a->1"
  }

  it should "run traitEarlyOfNew as Scala 2 did" in {
    resultOf(
      """|trait T { val a: Int; log("T " + a) }
        |trait U extends { val a = { log("a"); 1 } } with T
        |(new U {}).a
        |""".stripMargin) shouldBe "T 0,a->1"
  }

  it should "run traitEarlyAfterOtherParents as Scala 2 did" in {
    resultOf(
      """|trait S { log("S") }
        |class B { log("B") }
        |trait T { val a: Int; log("T " + a) }
        |trait U extends { val a = { log("a"); 1 } } with T
        |class C extends B with S with U { log("C " + a) }
        |new C().a
        |""".stripMargin) shouldBe "B,S,T 0,a,C 1->1"
  }

  it should "run traitEarlyWithClassParent as Scala 2 did" in {
    resultOf(
      """|class B { log("B") }
        |trait T { val a: Int; log("T " + a) }
        |trait U extends { val a = { log("a"); 1 } } with B with T
        |class C extends U
        |new C().a
        |""".stripMargin) shouldBe "B,T 0,a->1"
  }

  it should "run traitEarlyReadByParent as Scala 2 did" in {
    resultOf(
      """|trait T { def a: Int; val twice = a * 2 }
        |trait U extends { val a = 3 } with T { self => def thrice = self.a * 3 }
        |class C extends U
        |val c = new C
        |c.twice + " " + c.thrice
        |""".stripMargin) shouldBe "->0 9"
  }

  it should "run traitEarlyOverride as Scala 2 did" in {
    resultOf(
      """|trait T { val a: Int = 5; log("T " + a) }
        |trait U extends { override val a = 1 } with T
        |class C extends U
        |new C().a
        |""".stripMargin) shouldBe "T 0->1"
  }

  it should "run a class whose body has a member that its parent declares as Scala 2 did" in {
    resultOf(
      """|abstract class P { def a: Int; def b: Int; log("P " + b) }
        |class C(x: Int) extends { val b = x } with P { def a = b + 1 }
        |new C(1).a
        |""".stripMargin) shouldBe "P 1->2"
  }

  it should "run an instance whose body has one as Scala 2 did" in {
    resultOf(
      """|abstract class P { def a: Int; def b: Int; log("P " + b) }
        |val c = new { val b = 2 } with P { def a = b + 1 }
        |c.a
        |""".stripMargin) shouldBe "P 2->3"
  }

  it should "run an object whose body has one as Scala 2 did" in {
    resultOf(
      """|abstract class P { def a: Int; def b: Int; log("P " + b) }
        |object O extends { val b = 3 } with P { def a = b + 1 }
        |O.a
        |""".stripMargin) shouldBe "P 3->4"
  }

  it should "run a class with an implicit parameter whose body has one as Scala 2 did" in {
    resultOf(
      """|abstract class P { def a: Int; def b: Int; log("P " + b) }
        |class C(x: Int)(implicit s: String) extends { val b = x + s.length } with P { def a = b + 1 }
        |implicit val s: String = "xx"
        |new C(1).a
        |""".stripMargin) shouldBe "P 3->4"
  }

  it should "run a class whose body has one that a trait declares as Scala 2 did" in {
    resultOf(
      """|abstract class P { def b: Int; log("P " + b) }; trait T { def a: Int }
        |class C(x: Int) extends { val b = x } with P with T { def a = b + 1 }
        |new C(4).a
        |""".stripMargin) shouldBe "P 4->5"
  }

  it should "run an instance without a body as Scala 2 did" in {
    resultOf(
      """|abstract class P { def b: Int; log("P " + b) }
        |(new { val b = 5 } with P).b
        |""".stripMargin) shouldBe "P 5->5"
  }
}

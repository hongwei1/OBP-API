package code.api.util

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** The names of classes and objects declared in stored code are the ones that Scala 2.13 gave them. */
class Scala2ClassNamesTest extends AnyFlatSpec with Matchers {

  private val code =
    """
      |  def n(x: Any) = x.getClass.getSimpleName + " " + x.getClass.getName.split('$').drop(1).mkString("$") + (if (x.getClass.getName.endsWith("$")) "$" else "")
      |  val a = { object O; n(O) }
      |  val b = { object O; n(O) }
      |  val c = { class K; n(new K) }
      |  val d = { object K; n(K) }
      |  val e = { case class P(a: Int); val q = P.apply(1); n(q) + " / " + n(P) }
      |  def inner = { class M; object N; n(new M) + " / " + n(N) }
      |  val f = List(1).map { i => class L; n(new L) }.head
      |  val g = { class W { class V; object U; def show = n(new V) + " / " + n(U) }; val w = new W; n(w) + " / " + w.show }
      |  val h = { object Outer { class In; object Deep; def show = n(new In) + " / " + n(Deep) }; n(Outer) + " / " + Outer.show }
      |  val i = { object Colour extends Enumeration { val Red = Value }; Colour.toString + " " + n(Colour) }
      |  val j = { sealed trait S; case object One extends S; case class Two(x: Int) extends S; n(One) + " / " + n(Two(2)) + " / " + One.toString }
      |  val k = { lazy val z = { object Z; n(Z) }; z }
      |  List(a, b, c, d, e, inner, f, g, h, i, j, k).zip("abcdefghijk l".filter(_ != ' ')).map { case (v, t) => t.toString + "=" + v }.mkString(" ;; ")
      |""".stripMargin

  // What Scala 2.13.18 gave for the same code: for each, the simple name and the binary name after the first `$`.
  private val onScala2 = List(
      "a=O$1$ O$1$",
      "b=O$3$ O$3$",
      "c=K$1 K$1",
      "d=K$2$ K$2$",
      "e=P$1 P$1 / P$2$ P$2$",
      "f=M$1 M$1 / N$1$ N$1$",
      "g=L$1 L$1",
      "h=W$1 W$1 / V W$1$V / U$ W$1$U$",
      "i=Outer$1$ Outer$1$ / In Outer$1$In / Deep$ Outer$1$Deep$",
      "j=1 Colour$1$ Colour$1$",
      "k=One$1$ One$1$ / Two$1 Two$1 / One",
      "l=Z$1$ Z$1$")

  "Classes and objects declared in stored code" should "have the names that Scala 2 gave them" in {
    val compiled = DynamicUtil.compileScalaCode[Any](code)

    compiled.map(_.toString.split(" ;; ").toList) shouldBe net.liftweb.common.Full(onScala2)
  }

  // The outer names: a class declared in a method of a local class or object.
  private val nested =
    """
      |def n(x: Any) = x.getClass.getName.split('$').drop(1).mkString("$") + (if (x.getClass.getName.endsWith("$")) "$" else "")
      |val out = scala.collection.mutable.ListBuffer.empty[String]
      |def run(): Unit = {
      |  out += "A " + { object W { def show = { object V; n(V) } }; n(W) + " / " + W.show }
      |  out += "B " + { object W { object M; def show = { object V; n(V) }; def m = n(M) }; W.show + " / " + W.m }
      |  out += "C " + { class C1 { def show = { object V; n(V) } }; (new C1).show }
      |  out += "D " + { object A { def f = { object B { def g = { object C; class K; n(C) + " / " + n(new K) } }; n(B) + " / " + B.g } }; n(A) + " / " + A.f }
      |  out += "E " + { object W { val v = { object V; n(V) }; lazy val z = { object Z; n(Z) } }; W.v + " / " + W.z }
      |  out += "F " + { object W { def f = List(1).map { _ => object V; n(V) }.head }; W.f }
      |  out += "G " + { object W { def f = { def g = { object V; n(V) }; g } }; W.f }
      |  out += "H " + { object X; val a = n(X); val b = { object W { def f = { object X; n(X) } }; W.f }; val c = { object X; n(X) }; a + " / " + b + " / " + c }
      |  out += "I " + { class C1 { object O; def o = n(O); def show = { class K; object V; n(new K) + " / " + n(V) } }; val c = new C1; n(c) + " / " + c.o + " / " + c.show }
      |  out += "J " + { object W { class In { def f = { object V; n(V) } } }; val i = new W.In; n(i) + " / " + i.f }
      |  out += "K " + { trait T { def f = { object V; n(V) } }; val t = new T {}; n(t) + " / " + t.f }
      |  out += "M " + { case class P(a: Int) { def f = { object V; case class Q(b: Int); n(V) + " / " + n(Q(1)) + " / " + n(Q) } }; P(1).f + " / " + n(P(1)) + " / " + n(P) }
      |  out += "O " + { object W { def a = { object V; n(V) }; def b = { object V; n(V) }; class V }; W.a + " / " + W.b + " / " + n(new W.V) }
      |}
      |def method(): Unit = {
      |  object Top { def f = { object Sub; n(Sub) } }
      |  out += "P " + Top.f + " / " + n(Top)
      |}
      |run()
      |method()
      |out.mkString(" ;; ")
      |""".stripMargin

  private val nestedOnScala2 = List(
      "A W$1$ / W$1$V$1$",
      "B W$3$V$3$ / W$3$M$",
      "C C1$1$V$5$",
      "D A$1$ / A$1$B$1$ / A$1$B$1$C$1$ / A$1$B$1$K$1",
      "E W$5$V$7$ / W$5$Z$1$",
      "F W$7$V$9$",
      "G W$9$V$11$",
      "H X$1$ / W$11$X$3$ / X$5$",
      "I C1$2 / C1$2$O$ / C1$2$K$2 / C1$2$V$13$",
      "J W$13$In / W$13$In$V$15$",
      "K $anon$1 / T$1$V$17$",
      "M P$1$V$19$ / P$1$Q$1 / P$1$Q$2$ / P$1 / P$2$",
      "O W$15$V$21$ / W$15$V$23$ / W$15$V",
      "P Top$1$Sub$1$ / Top$1$")

  it should "have them also in a method of a local class or object" in {
    val compiled = DynamicUtil.compileScalaCode[Any](nested)

    compiled.map(_.toString.split(" ;; ").toList) shouldBe net.liftweb.common.Full(nestedOnScala2)
  }

  private val moved =
    """
      |def n(x: Any) = x.getClass.getName.split('$').drop(1).mkString("$") + (if (x.getClass.getName.endsWith("$")) "$" else "")
      |trait T { def f: String }
      |val out = scala.collection.mutable.ListBuffer.empty[String]
      |def run(): Unit = {
      |  out += "A " + { object W { def f = { object W { def f = { object W; n(W) } }; n(W) + " / " + W.f } }; n(W) + " / " + W.f }
      |  out += "B " + { object W { def f = { class W; n(new W) } }; n(W) + " / " + W.f }
      |  out += "C " + { class W { def f = { object W { def f = { class W; n(new W) } }; n(W) + " / " + W.f } }; n(new W) + " / " + (new W).f }
      |  out += "D " + { class W { def f = { def g() = { val t = new T { def f = "" }; n(t) }; g() } }; (new W).f }
      |  out += "E " + { class W { def f = List(1).map { _ => val t = new T { def f = "" }; n(t) }.head }; (new W).f }
      |  out += "F " + { object O { def f = List(1).map { _ => List(2).map { _ => val t = new T { def f = "" }; n(t) }.head }.head }; O.f }
      |  out += "G " + { class W { def f = { lazy val z = { val t = new T { def f = "" }; n(t) }; z } }; (new W).f }
      |  out += "H " + { class W { def f = List(1).map { _ => def g() = { val t = new T { def f = "" }; n(t) }; g() }.head }; (new W).f }
      |  out += "I " + { object O { val v = { def g() = { val t = new T { def f = "" }; n(t) }; g() } }; O.v }
      |  out += "J " + { class W { def f = List(1).map { _ => val t = new T { def f = { class V; n(new V) } }; n(t) + " / " + t.f }.head }; (new W).f }
      |}
      |run()
      |out.mkString(" ;; ")
      |""".stripMargin

  private val movedOnScala2 = List(
      "A W$1$ / W$1$W$2$ / W$1$W$2$W$3$",
      "B W$7$ / W$7$W$8",
      "C W$10 / W$10$W$11$ / W$10$W$11$W$12",
      "D W$14$$anon$1",
      "E W$15$$anon$2",
      "F O$1$$anon$3",
      "G W$16$$anon$4",
      "H W$17$$anon$5",
      "I O$3$$anon$6",
      "J W$18$$anon$7 / W$18$$anon$7$V$1")

  // Scala 3 numbers objects of one name differently, and moves local methods and function literals outwards.
  it should "have them also for objects in objects of the same name, and in local methods and function literals" in {
    val compiled = DynamicUtil.compileScalaCode[Any](moved)

    compiled.map(_.toString.split(" ;; ").toList) shouldBe net.liftweb.common.Full(movedOnScala2)
  }

  it should "have the simple name also when the class is moved out of the method to be extracted into" in {
    val moved =
      """def run(): String = {
        |  implicit val formats: org.json4s.Formats = org.json4s.DefaultFormats
        |  case class Q(n: Int)
        |  case class P(q: Q, other: List[String])
        |  case class NeverRead(a: Int)
        |  val p = org.json4s.native.JsonMethods.parse("{\"q\":{\"n\":2},\"other\":[\"x\"]}").extract[P]
        |  List(p, p.q, NeverRead(1)).map(_.getClass.getSimpleName).mkString(" ") + " " + p.q.n + p.other.mkString
        |}
        |run()
        |""".stripMargin

    DynamicUtil.compileScalaCode[Any](moved) shouldBe net.liftweb.common.Full("P$1 Q$1 NeverRead$1 2x")
  }

  private val anonymous =
    """
      |def n(x: Any) = x.getClass.getName.split('$').drop(1).mkString("$") + (if (x.getClass.getName.endsWith("$")) "$" else "")
      |trait T { def f: String }
      |val out = scala.collection.mutable.ListBuffer.empty[String]
      |def run(): Unit = {
      |  out += "Q " + new T { def f = { object V; n(V) } }.f
      |  out += "R " + { object W { def show = { val t = new T { def f = "" }; n(t) } }; W.show }
      |  out += "S " + { val g = new (() => String) { def apply() = { object V; class K; case class P(a: Int); n(V) + " / " + n(new K) + " / " + n(P(1)) } }; g() }
      |  out += "U " + { val g = new T { def f = { val h = new T { def f = { object V; n(V) } }; n(h) + " / " + h.f } }; n(g) + " / " + g.f }
      |  out += "V " + { class C { def f = { val h = new T { def f = "" }; n(h) } }; (new C).f }
      |  out += "X " + { val a = new T { def f = "" }; class C { val t = new T { def f = "" } }; n(a) + " / " + n((new C).t) }
      |}
      |run()
      |out.mkString(" ;; ")
      |""".stripMargin

  private val anonymousOnScala2 = List(
      "Q $anon$1$V$1$",
      "R W$1$$anon$2",
      "S $anon$3$V$3$ / $anon$3$K$1 / $anon$3$P$1",
      "U $anon$4 / $anon$4$$anon$5 / $anon$4$$anon$5$V$5$",
      "V C$1$$anon$6",
      "X $anon$7 / C$2$$anon$8")

  // The connector template of stored code is an anonymous class, so what it declares is named after one.
  it should "have them also in and around anonymous classes" in {
    val compiled = DynamicUtil.compileScalaCode[Any](anonymous)

    compiled.map(_.toString.split(" ;; ").toList) shouldBe net.liftweb.common.Full(anonymousOnScala2)
  }

  // The same name in a `val` or statement and in a `def` or member object: Scala 2 numbered them as they are written.
  private val mixed =
    """
      |def n(x: Any) = x.getClass.getName.split('$').drop(1).mkString("$") + (if (x.getClass.getName.endsWith("$")) "$" else "")
      |class A {
      |  def f = { class P; n(new P) }
      |  val x = { class P; n(new P) }
      |  def g = { class P; n(new P) }
      |  val y = { class P; n(new P) }
      |  object m { def h = { class P; n(new P) } }
      |  val z = { class P; n(new P) }
      |  def a1 = n(new Runnable { def run() = () })
      |  val a2 = n(new Runnable { def run() = () })
      |  def a3 = n(new Runnable { def run() = () })
      |}
      |class B {
      |  def f: String = {
      |    class R {
      |      val inner = { class R; n(new R) }
      |      def later = { class R; n(new R) }
      |    }
      |    val r = new R
      |    n(r) + " " + r.inner + " " + r.later
      |  }
      |  def d(v: Any = { class Q; new Q }) = n(v)
      |  lazy val l = { class Q; n(new Q) }
      |  val lambdas = List(1).map { _ => class Q; n(new Q) }
      |  def m(v: Int) = v match { case 1 => class Q; n(new Q); case _ => class Q; n(new Q) }
      |  val s = { class Q; n(new Q) }
      |}
      |val a = new A
      |val b = new B
      |List(a.f, a.x, a.g, a.y, a.m.h, a.z, a.a1, a.a2, a.a3, b.f, b.d(), b.l, b.lambdas.head, b.m(1), b.m(2), b.s).mkString(" ;; ")
      |""".stripMargin

  private val mixedOnScala2 = List(
      "A$1$P$1",
      "A$1$P$2",
      "A$1$P$3",
      "A$1$P$4",
      "A$1$m$P$5",
      "A$1$P$6",
      "A$1$$anon$1",
      "A$1$$anon$2",
      "A$1$$anon$3",
      "B$1$R$1 B$1$R$1$R$2 B$1$R$1$R$3",
      "B$1$Q$1",
      "B$1$Q$2",
      "B$1$Q$3",
      "B$1$Q$4",
      "B$1$Q$5",
      "B$1$Q$6")

  it should "number classes of one name in the order in which they are written" in {
    val compiled = DynamicUtil.compileScalaCode[Any]("val result = {\n" + mixed + "}\nresult\n")

    compiled.map(_.toString.split(" ;; ").toList) shouldBe net.liftweb.common.Full(mixedOnScala2)
  }

  // Type definitions are compiled before the other statements, and an object takes two numbers.
  private val withTypes =
    """
      |def n(x: Any) = x.getClass.getName.split('$').drop(1).mkString("$") + (if (x.getClass.getName.endsWith("$")) "$" else "")
      |val a = { class P; n(new P) }
      |class Foo { def f = { class P; n(new P) }; val g = n(new Runnable { def run() = () }) }
      |val b = { class P; n(new P) }
      |val r = n(new Runnable { def run() = () })
      |object Bar { def f = { class P; n(new P) } }
      |val foo = new Foo
      |def d = { object O; n(O) }
      |val e = { object O; n(O) }
      |def f2 = { class O; n(new O) }
      |val g2 = { object O; n(O) }
      |List(a, b, r, d, e, f2, g2).mkString(" ;; ")
      |""".stripMargin

  private val withTypesOnScala2 = List("P$1", "P$3", "$anon$2", "O$1$", "O$3$", "O$5", "O$6$")

  it should "count the classes in type definitions where they are written" in {
    val compiled = DynamicUtil.compileScalaCode[Any]("val result = {\n" + withTypes + "}\nresult\n")

    compiled.map(_.toString.split(" ;; ").toList) shouldBe net.liftweb.common.Full(withTypesOnScala2)
  }

  it should "count the classes in type definitions at the top of the code where they are written" in {
    val compiled = DynamicUtil.compileScalaCode[Any](withTypes)

    compiled.map(_.toString.split(" ;; ").toList) shouldBe net.liftweb.common.Full(withTypesOnScala2)
  }

  // Scala 2 numbered a companion object that the code does not write after what is in its class.
  private val companions =
    """
      |def n(x: Any) = x.getClass.getName.split('$').drop(1).mkString("$") + (if (x.getClass.getName.endsWith("$")) "$" else "")
      |val a = { case class P(k: Int) { def m = { case class P(k: Int); n(P(1)) + " " + n(P) } }; n(P(1)) + " " + P(1).m + " " + n(P) }
      |def b = { case class P(k: Int) { def m = { object P; n(P) } }; object P; n(new P(1)) + " " + new P(1).m + " " + n(P) }
      |val c = { case class P(k: Int); class Q { def m = { class P; n(new P) } }; n(P(1)) + " " + n(P) + " " + (new Q).m }
      |def d = { class P(val k: Int = 1) { def m = { class P; n(new P) } }; n(new P) + " " + (new P).m }
      |val e = { class P; n(new P) }
      |def f = { object R; case class R(k: Int) { def m = { class R; n(new R) } }; n(R) + " " + n(new R(1)) + " " + new R(1).m }
      |List(a, b, c, d, e, f).mkString(" ;; ")
      |""".stripMargin

  private val companionsOnScala2 = List(
      "P$1 P$1$P$2 P$1$P$3$ P$5$",
      "P$7 P$7$P$8$ P$10$",
      "P$12 P$13$ Q$1$P$15",
      "P$16 P$16$P$17",
      "P$20",
      "R$1$ R$3 R$3$R$4")

  it should "number a companion object after the classes in its class" in {
    val compiled = DynamicUtil.compileScalaCode[Any]("val result = {\n" + companions + "}\nresult\n")

    compiled.map(_.toString.split(" ;; ").toList) shouldBe net.liftweb.common.Full(companionsOnScala2)
  }

  // Scala 2 had a name of its own for the class of `{ case ... }` where a PartialFunction is expected.
  private val partialFunctions =
    """
      |def n(x: Any) = x.getClass.getName.split('$').drop(1).mkString("$") + "/" + x.getClass.getSimpleName
      |def p(f: PartialFunction[Int, Any]) = f
      |def a = { val f = p { case 1 => class P; n(new P) + " " + n(new Runnable { def run() = () }) }; n(f) + " " + f(1) }
      |val b = n(new Runnable { def run() = () })
      |val c = n(p { case 2 => 1 })
      |class K { val g = p { case 3 => 1 }; def h = p { case 4 => 1 }; def i = n(new Runnable { def run() = () }) }
      |def d = n(new PartialFunction[Int, Int] { def isDefinedAt(x: Int) = true; def apply(x: Int) = x })
      |val k = new K
      |val e = List(1).map { x => p { case 5 => x }; n(new Runnable { def run() = () }) }.head
      |List(a, b, c, n(k.g), k.i, d, e).mkString(" ;; ")
      |""".stripMargin

  private val partialFunctionsOnScala2 = List(
      "$anonfun$1/ $anonfun$1$P$1/P$1 $anonfun$1$$anon$1/",
      "$anon$2/",
      "$anonfun$2/",
      "K$1$$anonfun$3/",
      "K$1$$anon$3/",
      "$anon$4/",
      "$anon$5/")

  "Partial functions written with `case`" should "have a name of their own, and take no number of an anonymous class" in {
    val compiled = DynamicUtil.compileScalaCode[Any]("val result = {\n" + partialFunctions + "}\nresult\n")

    compiled.map(_.toString.split(" ;; ").toList) shouldBe net.liftweb.common.Full(partialFunctionsOnScala2)
  }
}

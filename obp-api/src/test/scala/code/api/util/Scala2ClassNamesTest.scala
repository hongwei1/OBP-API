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
}

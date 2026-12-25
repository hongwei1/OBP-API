package code.api.util.dynamiccompiler

import code.setup.PropsReset
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * Code that OBP stored before it moved to Scala 3 has to keep compiling, and code written for
 * Scala 3 has to compile as before.
 */
class DotcScalaCompilerOldSyntaxTest extends AnyFlatSpec with Matchers with PropsReset {

  private val scala2 = List(
    "do ... while" -> "var i = 0; do { i += 1 } while (i < 3); i == 3",
    "procedure syntax" -> "var n = 0; def add(k: Int) { n += k }; add(2); n == 2",
    "a symbol literal" -> "val s = 'abc; s.name == \"abc\"",
    "enum as a name" -> "val enum = 1; enum == 1",
    "given as a name" -> "val given = 1; given == 1",
    "a call without its empty parentheses" -> "def size() = 3; size == 3",
    "a lambda parameter without parentheses" -> "List(1, 2).map { x: Int => x + 1 } == List(2, 3)",
    "a by-name procedure" -> "var n = 0; def twice(f: => Unit) { f; f }; twice { n += 1 }; n == 2",
    "a value added to a String" -> "val o: Any = 1; (o + \"a\") == \"1a\"",
    // Importing the conversion that the last case needs hides the methods of String.
    "do ... while around a String method" -> "var i = 0; do { i += 1 } while (\"abc\".nonEmpty && i < 3)\ni == 3"
  )

  private val scala3 = List(
    "if ... then" -> "val a = 1; (if a > 0 then 1 else 2) == 1",
    "given and using" -> "given factor: Int = 3; def by(k: Int)(using f: Int) = k * f; by(2) == 6",
    "enum" -> "enum C { case R, G }\nC.R != C.G",
    "a match without braces" -> "val a = 1\nval r = a match\n  case 1 => \"x\"\n  case _ => \"y\"\nr == \"x\""
  )

  (scala2 ++ scala3).foreach { case (name, code) =>
    s"Code with $name" should "compile, validate and give its result" in {
      DotcScalaCompiler.check(code) shouldBe Nil
      DotcScalaCompiler.compile(code) shouldBe Right(true)
    }
  }

  "Code that Scala 2 and Scala 3 both refuse" should "report what Scala 3 says" in {
    val code = "val x: Int = \"a\"; x"

    DotcScalaCompiler.check(code).map(_.severity).distinct shouldBe List("ERROR")
    val failure = DotcScalaCompiler.compile(code).left.getOrElse(fail("the code compiled"))
    failure.cause shouldBe None
    failure.message should include("Required: Int")
  }

  "Old code" should "be evaluated once" in {
    val property = "obp.test.old.syntax.evaluations"
    System.clearProperty(property)
    val code =
      s"""System.setProperty("$property", System.getProperty("$property", "") + "x"); var i = 0; do { i += 1 } while (i < 1); i"""

    DotcScalaCompiler.compile(code) shouldBe Right(1)
    DotcScalaCompiler.compile(code) shouldBe Right(1)
    System.getProperty(property) shouldBe "x"
    System.clearProperty(property)
  }
}

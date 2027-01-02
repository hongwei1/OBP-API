package code.api.util.dynamiccompiler

import code.setup.PropsReset
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}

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
    // The pair and the String method come from Predef, which has to stay imported.
    "a value added to a String next to a pair" -> "val o: Any = 1; val m = Map(\"k\" -> (o + \"a\")); m(\"k\").nonEmpty",
    // Importing the conversion that such a case needs must not hide the methods of String.
    "do ... while around a String method" -> "var i = 0; do { i += 1 } while (\"abc\".nonEmpty && i < 3)\ni == 3",
    // Scala 2 ignores indentation. Each of these also compiles as Scala 3 with another result.
    "an indented line after an if without braces" -> "var n = 0\nif (n > 0)\n  n += 1\n  n += 10\nn == 10",
    "indented lines after a for without braces" -> "var n = 0; var m = 0\nfor (k <- 1 to 3)\n  n += k\n  m += 1\nn == 6 && m == 1",
    "an indented line after else" -> "var n = 1\nif (n == 1) n = 1\nelse\n  n = 2\n  n += 10\nn == 11",
    "then and export as names" -> "val then = \"then export\"; val export = 1\nexport == 1 && then == \"then export\"",
    "a member of an anonymous class" -> "val o = new { def hello = \"hi\" }; o.hello == \"hi\"",
    "a member of an anonymous class of a trait" ->
      "trait Named { def name: String }\nval made = new Named { def name = \"a\"; def say() = \"hi\" }\nmade.say() == \"hi\" && made.name == \"a\"",
    "a member of an anonymous class with constructor arguments" ->
      "class Base(val s: String)\nval made = new Base(\"(\" + List(1).size) { def twice = s + s }\nmade.twice == \"(1(1\"",
    "a member of an anonymous class of two traits" ->
      "trait A; trait B[T]\nval made = new A with B[List[Int]] { def n = 1 }\nmade.n == 1",
    "a member of an anonymous class whose body starts on the next line" ->
      "trait A\nval made = new A\n{\n  def n = 1\n}\nmade.n == 1",
    "an existential type" -> "val l: List[T] forSome { type T } = List(1); l.size == 1",
    // Scala 2 compared values of any two types; each of these comparisons is false there.
    "a Char compared with a String" -> "val verb = \"GET\"; !verb.exists(_ == \"GET\") && verb.exists(_ != \"GET\")",
    "a number compared with a String" -> "val n = 1; val s = \"1\"; n != s && !(n == s)",
    "a number compared with None" -> "val n = 1; !(n == None) && n != None",
    "an element of a mixed array compared with null" -> "val x = Array(1, true); x.filter(_ != null).length == 2",
    "a case class compared with values of other types" ->
      "case class A(i: Int)\ncase class B(i: Int)\nval a = A(1)\n!(a == B(1)) && !(a == 1) && a != null && a != \"A\"",
    "a tuple, a list and an option compared with a number" -> "!((1, 2) == 1) && List(1) != 1 && !(Some(1) == 1)",
    "such a comparison next to old syntax" -> "var i = 0; do { i += 1 } while (i < 2); !\"GET\".exists(_ == \"GET\")"
  )

  // `check` writes a number on each line. It must leave an empty line empty, which ends an expression.
  private val emptyLines = List(
    "a postfix call before an empty line" ->
      "import scala.language.postfixOps\ndef f() = {\nval l = List(3, 4)\nval n = l size\n\nn + 1 == 3\n}\nf()",
    "an empty line before - 1" -> "def f() = {\nval a = 5\nval b = a\n\n- 1\nb\n}\nf() == 5",
    "an empty line before a block" ->
      "def f() = {\nvar n = 0\nval v = List(1)\n\n{ n += 1 }\nv == List(1) && n == 1\n}\nf()"
  )

  private val structuralTypes = List(
    "a call through a structural type of a parameter" ->
      "def size(x: { def size: Int }) = x.size\nsize(List(1, 2)) == 2",
    "methods with arguments of a structural type" ->
      ("class Till { var n = 0; def add(k: Int): Int = { n += k; n }; def close(): Unit = n = 0 }\n" +
        "def use(t: { def add(k: Int): Int; def close(): Unit }) = { val sum = t.add(2) + t.add(3); t.close(); sum }\n" +
        "val till = new Till\nuse(till) == 7 && till.n == 0"),
    "a structural type used by an object" ->
      "object Sizes { def of(x: { def size: Int }) = x.size }\nSizes.of(List(1)) == 1",
    "a structural type next to old syntax" ->
      "def size(x: { def size: Int }) = x.size\nvar i = 0; do { i += 1 } while (i < size(List(1, 2)))\ni == 2"
  )

  private val scala3 = List(
    "if ... then" -> "val a = 1; (if a > 0 then 1 else 2) == 1",
    "given and using" -> "given factor: Int = 3; def by(k: Int)(using f: Int) = k * f; by(2) == 6",
    "enum" -> "enum C { case R, G }\nC.R != C.G",
    "a match without braces" -> "val a = 1\nval r = a match\n  case 1 => \"x\"\n  case _ => \"y\"\nr == \"x\"",
    "an indented if block" -> "var n = 0\nif n > 0 then\n  n += 1\n  n += 10\nn == 0",
    "an indented for block" -> "var s = \"\"\nfor k <- 1 to 2 do\n  s += \"a\"\n  s += \"b\"\ns == \"abab\"",
    "an indented method body" -> "def f(k: Int) =\n  val y = k + 1\n  y\nf(1) == 2"
  )


  // Scala 2 gave the value of the last expression, also when a type is defined on the same line.
  private val typesOnOneLine = List(
    "a case class and its use on one line" -> "case class Half(n: Int); Half(2).n == 2",
    "a case class, a value and its use on one line" -> "case class Half(n: Int); val half = Half(2); half.n == 2",
    "an object and its use on one line" -> "object Ones { def one = 1 }; Ones.one == 1",
    "two types and their use on one line" -> "trait Named; case class Half(n: Int) extends Named; Half(2).n == 2",
    "a string with a semicolon next to a type" -> "case class Text(s: String); Text(\"a;b\").s == \"a;b\""
  )

  // In Scala 2 a type of the code hid an imported name, and could use imported types.
  private val typesAndImports = List(
    "a case class named like an imported class" -> "case class Box(n: Int)\nBox(2).n == 2",
    "a case class named like an imported object" -> "case class Full(n: Int)\nFull(2).n == 2",
    "a case class named like a class of OBP" -> "case class Consent(n: Int)\nConsent(2).n == 2",
    "a field of an imported type" -> "case class Seen(at: Date, bank: BankId)\nSeen(new Date(0), BankId(\"b\")).bank.value == \"b\"",
    "a field of a type that the code imports" ->
      "import java.time.LocalDate\ncase class Born(on: LocalDate)\nBorn(LocalDate.of(2000, 1, 2)).on.getYear == 2000",
    "a case class named like an import that the code repeats" ->
      (code.api.util.DynamicUtil.importStatements + "\ncase class Box(n: Int)\nBox(2).n == 2")
  )

  // Scala 2 compiled the code as one block, so a type at the top of it saw the values and methods beside it.
  private val typesThatUseTheCode = List(
    "a class that uses a method beside it" ->
      "def twice(x: Int) = x * 2\nclass Calc(n: Int) { def run = twice(n) }\nnew Calc(3).run == 6",
    "a case class that uses a value beside it" ->
      "val base = 40\ncase class Sum(n: Int) { def total = base + n }\nSum(2).total == 42",
    "an object that changes a variable beside it" ->
      "var n = 1\nobject Count { def up(): Int = { n += 1; n } }\nCount.up()\nCount.up() == 3 && n == 3",
    "a trait that uses a method written after it" ->
      "trait T { def f = g(1) }\ndef g(x: Int) = x + 1\n(new T {}).f == 2",
    "a class that uses a value and a syntax that was removed" ->
      "val base = 1\nclass Add { def run(x: Int) = { var i = x; do { i += base } while (i < 5); i } }\nnew Add().run(0) == 5"
  )

  (scala2 ++ scala3 ++ typesOnOneLine ++ typesAndImports ++ typesThatUseTheCode ++ emptyLines ++ structuralTypes).foreach { case (name, code) =>
    s"Code with $name" should "compile, validate and give its result" in {
      DotcScalaCompiler.check(code) shouldBe Nil
      DotcScalaCompiler.compile(code) shouldBe Right(true)
    }
  }

  "A refused type on the line of another statement" should "be reported on that line" in {
    DotcScalaCompiler.check("val a = 1\ncase class Half(n: Missing); a").map(_.line) shouldBe List(2)
  }

  "A name that does not exist" should "still be reported next to a type that uses the code" in {
    val code = "def twice(x: Int) = x * 2\nclass Calc { def run = twice(1) }\nmissing(1)"

    val reported = DotcScalaCompiler.check(code)
    reported.map(_.line) should contain(3)
    DotcScalaCompiler.compile(code).left.map(_.message).swap.getOrElse("") should include("missing")
  }

  "An expression with empty lines before its end" should "be refused by the check as by the compiler" in {
    val code = "def f(x: Int) = {\nval y = x +\n\n\n1\ny\n}\nf(1)"

    DotcScalaCompiler.compile(code).isLeft shouldBe true
    DotcScalaCompiler.check(code) should not be empty
  }

  // The templates of stored code put it in a method body. Scala 3 writes no generic signature for a class
  // that is defined there, and json4s needs that signature to extract into it.
  private def inMethodBody(body: String) = s"def m() = {\nval result = {\n$body\n}\nresult\n}\nm()"

  "A JSON value" should "be extracted into the case classes that a method body defines" in {
    val code = inMethodBody(
      """import org.json4s._
        |import org.json4s.native.JsonMethods._
        |implicit val formats: Formats = DefaultFormats
        |case class Q(n: BigDecimal, ok: Boolean)
        |case class P(id: Long,
        |             qs: List[Q], m: Map[String, String]) // on two lines
        |parse("{\"id\":3,\"qs\":[{\"n\":1.5,\"ok\":true}],\"m\":{\"k\":\"v\"}}").extract[P].toString""".stripMargin)

    DotcScalaCompiler.check(code) shouldBe Nil
    DotcScalaCompiler.compile(code) shouldBe Right("P(3,List(Q(1.5,true)),Map(k -> v))")
  }

  it should "leave a case class where it is when it uses a value of the method body" in {
    val code = inMethodBody(
      """implicit val formats: org.json4s.Formats = org.json4s.DefaultFormats
        |val start = 40
        |case class Sum(n: Int = start)
        |org.json4s.JInt(2).extract[Int] + Sum().n""".stripMargin)

    DotcScalaCompiler.compile(code) shouldBe Right(42)
  }

  it should "be extracted into a case class next to a type that uses the code" in {
    val code =
      """implicit val formats: org.json4s.Formats = org.json4s.DefaultFormats
        |def twice(x: Int) = x * 2
        |case class P(id: Int, names: List[String])
        |class Calc(p: P) { def run = twice(p.id) + p.names.mkString }
        |new Calc(org.json4s.native.JsonMethods.parse("{\"id\":3,\"names\":[\"a\",\"b\"]}").extract[P]).run""".stripMargin

    DotcScalaCompiler.check(code) shouldBe Nil
    DotcScalaCompiler.compile(code) shouldBe Right("6ab")
  }

  // The ABAC and endpoint templates of Scala 2 did not import `DynamicUtil.importStatements`, so stored
  // code could use these names in its own way.
  "A case class that names what the body imports" should "still be extracted into" in {
    val start = "import org.json4s._\nimport org.json4s.native.JsonMethods._\n" +
      "implicit val formats: Formats = DefaultFormats\n"
    def extracted(definitions: String, json: String, result: String) = DotcScalaCompiler.compile(
      inMethodBody(s"""$start$definitions\nparse("$json").extract[P]$result"""))
    val dated = """{\"d\":\"2020-01-02T03:04:05Z\",\"l\":[\"x\"]}"""

    extracted("import java.util.Date\ncase class P(d: Date, l: List[String])", dated, ".l.mkString") shouldBe Right("x")
    extracted("import java.util.{Date => D,\n  UUID}\ncase class P(d: D, l: List[String])", dated, ".l.mkString") shouldBe Right("x")
    extracted("import com.openbankproject.commons.model._\ncase class P(a: List[AmountOfMoneyJsonV121])",
      """{\"a\":[{\"currency\":\"EUR\",\"amount\":\"1\"}]}""", ".a.head.currency") shouldBe Right("EUR")
    extracted("case class P(j: JValue, l: List[JValue])", """{\"j\":1,\"l\":[2]}""", ".l.size") shouldBe Right(1)
    extracted("type Names = List[String]\ncase class P(l: Names)", """{\"l\":[\"x\"]}""", ".l.mkString") shouldBe Right("x")
  }

  it should "still be extracted into when another import or alias needs a value of the body" in {
    val code = inMethodBody(
      """object Held { val number = 40; type Kind = Int }
        |import Held._
        |type Same = Held.type
        |implicit val formats: org.json4s.Formats = org.json4s.DefaultFormats
        |case class P(l: List[String])
        |org.json4s.native.JsonMethods.parse("{\"l\":[\"x\"]}").extract[P].l.size + number""".stripMargin)

    DotcScalaCompiler.compile(code) shouldBe Right(41)
  }

  // Scala 3 joins such a line to the one before it. Scala 2 started a new statement there.
  "A line that starts with an operator and a space" should "be a statement of its own, as in Scala 2" in {
    def gives(code: String, expected: Any) = withClue(code) {
      DotcScalaCompiler.check(code) shouldBe Nil
      DotcScalaCompiler.compile(code) shouldBe Right(expected)
    }
    List("-", "+", "~").foreach(operator => gives(inMethodBody(s"val a = 5\nval b = a\n$operator 1\nb"), 5))
    gives(inMethodBody("val a = true\nval b = a // the flag\n! false\nb"), true)
    gives(inMethodBody("val a = \"x\"\nval b = a.length\n/* then */\n- 1\nb"), 1)
    gives("val a = 5\nval b = a\n- 1\nb", 5)
  }

  it should "stay part of the line before it where Scala 2 read it so" in {
    def gives(code: String, expected: Any) = withClue(code) {
      DotcScalaCompiler.compile(code) shouldBe Right(expected)
    }
    gives(inMethodBody("val a = 5\n(a\n- 1)"), 4)
    gives(inMethodBody("val a = 5\nList(a\n- 1).head"), 4)
    gives(inMethodBody("val a = 5 -\n- 1\na"), 6)
    gives(inMethodBody("val a =\n- 1\na"), -1)
    gives(inMethodBody("var a = 5\nif (a > 0)\n- 1\nif (a > 9) a = 0 else\n- 1\na"), 5)
    gives(inMethodBody("val text = \"\"\"x\n- 1\"\"\"\ntext"), "x\n- 1")
  }

  "A line that starts with a name in backticks, or with a name that Scala 3 reserves" should "be a statement of its own" in {
    def gives(code: String, expected: Any) = withClue(code) {
      DotcScalaCompiler.check(code) shouldBe Nil
      DotcScalaCompiler.compile(code) shouldBe Right(expected)
    }
    gives(inMethodBody("val `my val` = 3\n`my val` + 1"), 4)
    gives(inMethodBody("val then = 3\nthen + 1"), 4)
    gives(inMethodBody("val inline = 3\nval open = 4\ninline + open"), 7)
  }

  private def givesAsOnScala2(code: String, expected: Any) = withClue(code) {
    DotcScalaCompiler.check(code) shouldBe Nil
    DotcScalaCompiler.compile(code) shouldBe Right(expected)
  }

  "Code with `then` as a name at the end of a line" should "compile, although it looks like Scala 3 layout" in {
    givesAsOnScala2(inMethodBody("val then = 3\ndef f(n: Int) = {\nval m = n\nthen + m\n}\nf(1) + then"), 7)
  }

  // Scala 2 put the `()` in itself where the parameter can take it.
  "A call without its Unit argument" should "be given it" in {
    givesAsOnScala2(inMethodBody("def f(u: Unit) = 1\nf() + f ()"), 2)
    givesAsOnScala2(inMethodBody("def g[T](a: T) = a\ndef h(a: Any) = a\ng().toString + h() + g[Unit]()"), "()()()")
    givesAsOnScala2(inMethodBody("scala.concurrent.Future.successful().value.get.get.toString"), "()")
    givesAsOnScala2(inMethodBody("net.liftweb.common.Full().openOr(1).toString"), "()")
    givesAsOnScala2(inMethodBody("def f(u: Unit) = 1\nval text = \"f()\"\ntext + f()"), "f()1")
  }

  it should "stay refused where Scala 2 refused it" in {
    List("Int", "AnyRef", "Option[Int]", "String").foreach { kind =>
      val code = inMethodBody(s"def f(a: $kind) = 1\nf()")
      withClue(code) {
        DotcScalaCompiler.check(code).map(_.message).mkString should include("missing argument")
        DotcScalaCompiler.compile(code).left.map(_.message).left.getOrElse("") should include("missing argument")
      }
    }
  }

  "`tupled` and `curried` on the name of a case class" should "work" in {
    val classes = "object Held { case class Q(a: Int, b: Int) }\ncase class P(a: Int, b: Int)\n"
    givesAsOnScala2(inMethodBody(classes + "P.tupled((1, 2)).a + P.curried(3)(4).b + Held.Q.tupled((5, 6)).a"), 10)
    givesAsOnScala2(inMethodBody("case class P(a: Int, b: Int)\nP.tupled((1, 2)).a"), 1)
    givesAsOnScala2(inMethodBody(classes + "def f(u: Unit) = 1\nList((1, 2)).map(P.tupled).head.b + f()"), 3)
  }

  // Where no type was expected, Scala 2 gave the numbers of branches and of repeated arguments the largest of
  // their types. Scala 3 does that for Int literals only.
  private def withNumbers(code: String) = inMethodBody("val n = \"1\".toInt\nval c = \"true\".toBoolean\n" + code)

  "Numbers of different types in branches and repeated arguments" should "become the largest of the types" in {
    givesAsOnScala2(withNumbers("(if (c) n else 2.5) > 0"), true)
    givesAsOnScala2(withNumbers("List((if (c) n else 2.5) * 2, List(n, 2.5).sum, List(n, 2.5).max, (if (c) n else 2.5) / n)"),
      List(2.0, 3.5, 2.5, 1.0))
    givesAsOnScala2(withNumbers("val r = if (c) n else 2.5\nr.toString + r.equals(1.0)"), "1.0true")
    givesAsOnScala2(withNumbers("val r = n match { case 1 => n case _ => 2L }\nr.getClass.getName"), "long")
    givesAsOnScala2(withNumbers("val r = try n catch { case _: Exception => 2.5 }\nr.toString"), "1.0")
    givesAsOnScala2(withNumbers("def f(b: Boolean) = if (b) n else 2.5\nList(true).map(f).mkString + List(true).map(b => if (b) n else 2L).head.getClass.getName"),
      "1.0long")
    givesAsOnScala2(withNumbers("List(n, 2.5).mkString(\" \") + Array(n, 2.5).mkString(\" \")"), "1.0 2.51.0 2.5")
    givesAsOnScala2(withNumbers("List(1, 'a').toString + (if (c) 'a' else n) + (if (!c) n else if (c) 2L else 3.5f)"), "List(1, 97)a2")
    givesAsOnScala2(withNumbers("(if (c) { val x = n; if (c) x else 2L } else 2.5).toString"), "1.0")
    givesAsOnScala2(withNumbers("(if (c) n else if (!c) 2.5 else throw new Exception).toString"), "1.0")
  }

  it should "become an Int where a Char stands with a Byte or a Short" in {
    givesAsOnScala2(withNumbers("List(1.toByte, 'a').mkString + (if (c) 1.toShort else 'a')"), "1971")
  }

  it should "stay as they are where a type is expected, and where they have none in common" in {
    givesAsOnScala2(withNumbers("val x: Any = if (c) n else 2.5\nx.toString"), "1")
    givesAsOnScala2(withNumbers("def f(a: Any*) = a.mkString(\" \")\nList[Any](n, 2.5).mkString(\" \") + f(n, 2.5)"), "1 2.51 2.5")
    givesAsOnScala2(withNumbers("List(n, \"x\").mkString + List(n, BigDecimal(2)).mkString"), "1x12")
  }

  private def withGenerics(code: String) = withNumbers(
    "def pair[T](a: T, b: T) = a.toString + \" \" + b\ndef first[T](a: T, b: T): T = a\n" +
      "def both[T](a: T, b: T) = (a, b)\ndef all[T](a: T*) = a.mkString(\" \")\n" +
      "def after[T](p: String, a: T*) = p + a.mkString(\" \")\nclass Box[T](val v: T)\n" +
      "def box[T](a: T, b: T): Box[T] = new Box(a)\ncase class P[T](a: T, b: T)\n" + code)

  "Numbers of different types that a method takes as one type" should "become the largest of the types" in {
    def gives(code: String, expected: Any) = givesAsOnScala2(withGenerics(code), expected)
    gives("pair(n, 2.5) + \"/\" + pair(1, 2.5) + \"/\" + pair(n, 'a') + \"/\" + pair(n, 2L)", "1.0 2.5/1.0 2.5/1 97/1 2")
    gives("all(n, 2.5) + \"/\" + all(n, 2L, 2.5) + \"/\" + all(n, 'a') + \"/\" + after(\"x\", n, 2.5)",
      "1.0 2.5/1.0 2.0 2.5/1 97/x1.0 2.5")
    gives("def byName[T](a: => T, b: => T) = a.toString + \" \" + b\nbyName(n, 2.5)", "1.0 2.5")
    gives("def upTo[T <: AnyVal](a: T*) = a.mkString(\" \")\nupTo(n, 2.5)", "1.0 2.5")
    gives("all(if (c) n else 2.5, n)", "1.0 1.0")
    gives("both(n, 2.5).toString + P(n, 2.5) + new P(n, 2.5) + box(n, 2.5).v", "(1.0,2.5)P(1.0,2.5)P(1.0,2.5)1.0")
    gives("val x = both(n, 2.5)\n(x._1 * 2).toString + (first(n, 2.5) * 2)", "2.02.0")
    gives("val x: Any = first(n, 2.5)\nval y: AnyVal = first(n, 2.5)\nx.toString + y + first(n, 2.5)", "1.01.01.0")
  }

  it should "stay as they are where the type is said, or where they have none in common" in {
    def gives(code: String, expected: Any) = givesAsOnScala2(withGenerics(code), expected)
    gives("pair[Any](n, 2.5) + \"/\" + all[Any](n, 2.5) + \"/\" + all(n, \"x\")", "1 2.5/1 2.5/1 x")
    gives("val a: Box[Any] = box(n, 2.5)\nval b: Box[AnyVal] = box(n, 2.5)\nval p: P[Any] = P(n, 2.5)\n" +
      "a.v.toString + b.v + p", "11P(1,2.5)")
    gives("def two[A, B](a: A, b: B) = a.toString + \" \" + b\ntwo(n, 2.5)", "1 2.5")
    gives("Option(n).getOrElse(2.5).toString + (n :: List(2.5)) + (n -> 2.5)", "1List(1, 2.5)(1,2.5)")
  }

  // Scala 2 did not widen where another argument had already said what the type parameter holds, and doing so
  // anyway reads an Integer as a Double.
  "Numbers that share a type parameter with another argument" should "stay where that argument holds the old type" in {
    def gives(code: String, expected: String) = givesAsOnScala2(withNumbers(code), expected)
    gives("def g[T](l: List[T], a: T, b: T): T = l.head\nval r = g(List(n), n, 2.5)\nr.toString", "1")
    gives("def g[T](l: => List[T], a: T, b: T): T = l.head\nval r = g(List(n), n, 2.5)\nr.toString", "1")
    gives("def g[T](l: List[T], a: T*): T = l.head\nval r = g(List(n), n, 2.5)\nr.toString", "1")
    gives("def g[T](a: T, b: T, h: () => T) = a.toString + \" \" + b + \" \" + h()\ng(n, 2.5, () => n)", "1 2.5 1")
    gives("def g[T](o: Option[T], a: T, b: T) = o.get.toString + a + b\ng(Some(n), n, 2.5)", "112.5")
    gives("class C[T](val l: List[T], val a: T, val b: T)\nval x = new C(List(n), n, 2.5)\n" +
      "x.l.head.toString + x.a + x.b", "112.5")
    gives("case class C[T](l: List[T], a: T, b: T)\nC(List(n), n, 2.5).toString", "C(List(1),1,2.5)")
  }

  it should "become the largest of the types where that argument still fits" in {
    def gives(code: String, expected: String) = givesAsOnScala2(withNumbers(code), expected)
    gives("def g[T](a: T, b: T, h: T => String) = h(a) + h(b)\ng(n, 2.5, (x: Any) => x.toString)", "1.02.5")
    gives("def g[T](l: List[T], a: T, b: T) = a.toString + \" \" + b\ng(Nil, n, 2.5)", "1.0 2.5")
    gives("def g[T](l: List[T], a: T, b: T) = l.head.toString + a + b\ng(List(2.5), n, 2.5)", "2.51.02.5")
  }

  // Scala 2 refused these calls, so no stored code has them. They compiled before numbers were widened, and the
  // list that is spread into them is not converted.
  "A list that is spread into a repeated parameter" should "not be read as a list of the larger type" in {
    def compiles(code: String, expected: String) =
      DotcScalaCompiler.compile(withNumbers(code)) shouldBe Right(expected)
    compiles("def g[T](a: T, b: T, c: T*): T = c.head\nval r = g(n, 2.5, List(n): _*)\nr.toString", "1")
    compiles("def g[T](a: T, c: T*) = a.toString + c.mkString\nval xs = List(n)\ng(2.5, xs: _*)", "2.51")
    compiles("def g[T](a: T, b: T, c: T*) = a.toString + \" \" + b + c.mkString\ng(n, 2.5, List(2.5): _*)",
      "1.0 2.52.5")
  }

  // `v` is a value whose number Scala 2 widened only where it expected no type of it.
  private def withV(code: String) = withNumbers(
    "def v = if (c) n else 2.5\nclass Box[T](val v: T)\ncase class P[T](a: T, b: T)\n" + code)

  "A number in a value that an Any is expected of" should "stay as it is, as it did on Scala 2" in {
    def gives(code: String, expected: String) = givesAsOnScala2(withNumbers(
      "class Box[T](val v: T)\ncase class P[T](a: T, b: T)\n" + code.replace("MIX", "(if (c) n else 2.5)")), expected)
    // Maps, whether the types are written with them or with the call.
    gives("val m: Map[String, Any] = Map(\"a\" -> MIX, \"b\" -> n, \"c\" -> 2.5)\nm.toString", "Map(a -> 1, b -> 1, c -> 2.5)")
    gives("val m: Map[String, AnyVal] = Map((\"a\", MIX))\nm.toString", "Map(a -> 1)")
    gives("val m: Map[Any, Any] = Map(MIX -> MIX)\nm.toString", "Map(1.0 -> 1)")
    gives("Map[String, Any](\"a\" -> MIX).toString", "Map(a -> 1)")
    gives("def g(m: Map[String, Any]) = m.toString\ng(Map(\"a\" -> MIX))", "Map(a -> 1)")
    gives("val m: Map[String, _] = Map(\"a\" -> MIX)\nm.toString", "Map(a -> 1)")
    gives("val m: Map[String, Any] = Map(\"a\" -> (n match { case 1 => n case _ => 2.5 }), " +
      "\"b\" -> (try n catch { case _: Exception => 2.5 }), \"c\" -> { val x = n; if (c) x else 2.5 })\nm.toString",
      "Map(a -> 1, b -> 1, c -> 1)")
    // Lists, options, eithers and tuples.
    gives("val l: List[Any] = List(MIX, \"x\")\nl.toString", "List(1, x)")
    gives("val r = (List(MIX): List[Any])\nr.toString", "List(1)")
    gives("val v: Vector[Any] = Vector(MIX, n)\nv.toString", "Vector(1, 1)")
    gives("val v: Iterable[Any] = List(MIX)\nval o: Option[Any] = Some(MIX)\nv.toString + o", "List(1)Some(1)")
    gives("val e: Either[Any, Any] = Left(MIX)\nval r: Either[Any, Any] = Right(MIX)\ne.toString + r", "Left(1)Right(1)")
    gives("val t: (String, Any) = (\"a\", MIX)\nval u: (String, Any) = \"a\" -> MIX\nt.toString + u", "(a,1)(a,1)")
    gives("val b: Box[Any] = new Box(MIX)\nval p: P[Any] = P(MIX, 2.5)\nb.v.toString + p", "1P(1,2.5)")
    // One inside another.
    gives("val o: Option[Map[String, Any]] = Some(Map(\"a\" -> MIX))\nval l: List[List[Any]] = List(List(MIX))\n" +
      "o.toString + l", "Some(Map(a -> 1))List(List(1))")
    gives("val m: Map[String, List[Map[String, Any]]] = Map(\"a\" -> List(Map(\"b\" -> MIX)))\nm.toString",
      "Map(a -> List(Map(b -> 1)))")
    gives("val m: Map[String, (Int, List[Any])] = Map(\"a\" -> ((1, List(MIX))))\nm.toString", "Map(a -> (1,List(1)))")
    gives("val m: Map[String, Map[String, Any]] = Map(\"a\" -> Map(\"b\" -> n, \"c\" -> 2.5))\nm.toString",
      "Map(a -> Map(b -> 1, c -> 2.5))")
    gives("def g(): Map[String, Option[Any]] = Map(\"a\" -> Some(n))\ng().toString", "Map(a -> Some(1))")
  }

  // Unlike `List` or `Seq`, these have one type for their values, and the expected type says which.
  it should "stay as it is among the arguments of a Set, an Array or a buffer" in {
    def gives(code: String, expected: String) = givesAsOnScala2(withNumbers(code), expected)
    gives("val s: Set[Any] = Set(n, 2.5)\nval a: Array[Any] = Array(n, 2.5)\ns.toString + a.mkString(\" \")", "Set(1, 2.5)1 2.5")
    gives("val b: collection.mutable.ArrayBuffer[Any] = collection.mutable.ArrayBuffer(n, 2.5)\n" +
      "val l: scala.collection.mutable.ListBuffer[AnyVal] = scala.collection.mutable.ListBuffer(n, 2.5)\n" +
      "b.mkString(\" \") + l.mkString(\" \")", "1 2.51 2.5")
    gives("val m: Map[String, Set[Any]] = Map(\"a\" -> Set(n, 2.5))\nval t: (Int, Set[Any]) = (1, Set(n, 2.5))\n" +
      "m.toString + t", "Map(a -> Set(1, 2.5))(1,Set(1, 2.5))")
  }

  // Scala 2 did not pass the expected type into these, although an Any is written.
  it should "become the largest of the types where Scala 2 did not pass the Any on" in {
    def gives(code: String, expected: String) = givesAsOnScala2(withV(code), expected)
    gives("val l: Seq[Any] = Seq(n, 2.5)\nval k: List[Any] = List(n, 2.5)\nl.toString + k", "List(1.0, 2.5)List(1.0, 2.5)")
    gives("val m: Map[String, Any] = Map(\"a\" -> Map(\"b\" -> v))\nm.toString", "Map(a -> Map(b -> 1.0))")
    gives("val m: Map[String, List[Any]] = Map(\"a\" -> List(n, 2.5))\nm.toString", "Map(a -> List(1.0, 2.5))")
    gives("val m: Map[String, Any] = Map(\"a\" -> v) ++ Map(\"b\" -> n)\nm.toString", "Map(a -> 1.0, b -> 1)")
    gives("val s: Set[_] = Set(n, 2.5)\nval a: Array[_] = Array(n, 2.5)\ns.toString + a.mkString(\" \")", "Set(1.0, 2.5)1.0 2.5")
    gives("val d: Map[String, Double] = Map(\"a\" -> v)\nval b: Box[Double] = new Box(v)\nd.toString + b.v", "Map(a -> 1.0)1.0")
    gives("val m = Map(\"a\" -> v)\nval o = Some(v)\nm.toString + o + List(v) + (1, v)", "Map(a -> 1.0)Some(1.0)List(1.0)(1,1.0)")
    gives("def List(x: Double) = x.toString\nval r: Any = List(v)\nr.toString", "1.0")
  }

  // Scala 2 also took the type parameters of a call from what its result is expected to be, so an Any written
  // there reached the arguments.
  it should "stay as it is where the result type of a call carries the Any to it" in {
    def gives(code: String, expected: String) = givesAsOnScala2(withNumbers(
      "class Box[T](val v: T)\ncase class P[T](a: T, b: T)\n" + code.replace("MIX", "(if (c) n else 2.5)")), expected)
    gives("def f[T](a: T): T = a\nval r: Any = f(MIX)\nr.toString", "1")
    gives("def f[T](a: T): List[T] = List(a)\ndef g[T <: AnyVal](a: T): Option[T] = Some(a)\n" +
      "val r: List[Any] = f(MIX)\nval o: Option[AnyVal] = g(MIX)\nr.toString + o", "List(1)Some(1)")
    gives("def f[T](a: T): Int => T = _ => a\nval r: Int => Any = f(MIX)\nr(0).toString", "1")
    gives("val m: Map[String, Any] = Map(\"z\" -> n)\nval r: Map[String, Any] = m + (\"a\" -> MIX)\n" +
      "val u: Map[String, Any] = m.updated(\"b\", MIX)\nr(\"a\").toString + u(\"b\")", "11")
    gives("val r: List[Any] = List(3) :+ MIX\nr.toString", "List(3, 1)")
    gives("val r: List[Any] = List(1, 2).map(x => MIX)\nval s: Seq[Any] = for (x <- Seq(1)) yield MIX\nr.toString + s",
      "List(1, 1)List(1)")
    gives("val r: List[Any] = List(1).flatMap(x => List(MIX))\nval s: List[Any] = List(1).collect { case 1 => MIX }\n" +
      "r.toString + s", "List(1)List(1)")
    gives("val r: Any = Option.empty[String].getOrElse(MIX)\nr.toString", "1")
    gives("val r: List[Any] = List.fill(1)(MIX)\nval s: Seq[Any] = Seq.tabulate(1)(i => MIX)\n" +
      "val a: Array[Any] = Array.fill(1)(MIX)\nr.toString + s + a.mkString", "List(1)List(1)1")
    gives("import scala.util._\nval r: Try[Any] = Try(MIX)\nval s: Try[Any] = Success(MIX)\nr.get.toString + s.get", "11")
  }

  // Here Scala 2 did not, so the numbers become the largest of the types although an Any is written.
  it should "become the largest of the types where Scala 2 typed the argument on its own" in {
    def gives(code: String, expected: String) = givesAsOnScala2(withNumbers(
      "class Box[T](val v: T)\ncase class P[T](a: T, b: T)\n" + code.replace("MIX", "(if (c) n else 2.5)")), expected)
    gives("val r: List[Any] = MIX :: List(3)\nval s: List[Any] = MIX +: Nil\nr.toString + s", "List(1.0, 3)List(1.0)")
    gives("def f[T](a: T)(b: Int): T = a\nval r: Any = f(MIX)(0)\nr.toString", "1.0")
    gives("val r: List[Any] = List(1).map(x => MIX).filter(x => true)\nr.toString", "List(1.0)")
    gives("def f[T](a: T): String = a.toString\nval r: Any = f(MIX)\nr.toString", "1.0")
    gives("\"sum \" + List(1, 2).foldRight(0)(_ + _)", "sum 3")
  }

  // Of two implicits for a contravariant type class Scala 2 took the one with the more specific type.
  "An implicit of a contravariant type class" should "be the one that Scala 2 chose" in {
    def gives(code: String, expected: String) = givesAsOnScala2(inMethodBody(
      "trait Show[-T] { def show: String }\n" +
        "implicit val any: Show[Any] = new Show[Any] { def show = \"any\" }\n" +
        "implicit val int: Show[Int] = new Show[Int] { def show = \"int\" }\n" + code), expected)
    gives("implicitly[Show[Int]].show", "any")
    gives("def f(implicit s: Show[Int]) = s.show\nf", "any")
    gives("implicit val list: Show[List[Int]] = new Show[List[Int]] { def show = \"list-int\" }\n" +
      "implicitly[Show[List[Int]]].show", "any")
  }

  it should "be chosen as before where the type class is covariant or invariant" in {
    def gives(code: String, expected: String) = givesAsOnScala2(inMethodBody(code), expected)
    gives("class Show[+T](val show: String)\nimplicit val any: Show[Any] = new Show[Any](\"any\")\n" +
      "implicit val int: Show[Int] = new Show[Int](\"int\")\nimplicitly[Show[Any]].show", "int")
    gives("List(2, 1).sorted.mkString + List(2, 1).sorted(Ordering.Int.reverse).mkString", "1221")
  }

  // The Any that a result is expected to be must not become the type that an implicit is looked for, as it would
  // where a lambda were declared to give it, or where the type parameter were not covariant in what is taken.
  it should "not make an Any the type that an implicit is looked for" in {
    def gives(code: String, expected: String) = givesAsOnScala2(withNumbers(
      "class Box[T](val v: T)\ncase class P[T](a: T, b: T)\n" + code.replace("MIX", "(if (c) n else 2.5)")), expected)
    gives("def tot[T](l: List[T])(implicit m: Numeric[T]): T = l.sum\nval r: Any = tot(List(1, 2).map(x => x + 1))\n" +
      "val s: Any = tot(for (x <- List(1, 2)) yield x + 1)\nr.toString + s", "55")
    gives("def tot[T](l: List[T])(implicit m: Numeric[T]): T = l.sum\ndef inc(x: Int) = x + 1\n" +
      "val r: Any = tot(List(1, 2).map(inc))\nval s: Any = tot(List(1, 2).collect { case x => x + 1 })\n" +
      "r.toString + s", "55")
    gives("def top[T](s: Set[T])(implicit o: Ordering[T]): T = s.max\nval r: Any = top(Set(1, 2))\nr.toString", "2")
    gives("trait N[T] { def n: String }\nimplicit val i: N[Int] = new N[Int] { def n = \"int\" }\n" +
      "implicit val a: N[Any] = new N[Any] { def n = \"any\" }\n" +
      "def u[T](l: List[T])(implicit s: N[T]): (T, String) = (l.head, s.n)\n" +
      "val r: (Any, String) = u(List(1).map(x => x))\nr.toString", "(1,int)")
    gives("def f[T](s: Set[T], a: T): T = a\ndef g[T](a: T, h: T => String): T = a\nval r: Any = f(Set(1), 2)\n" +
      "val s: Any = g(1, (x: Int) => x.toString)\nr.toString + s", "21")
  }

  it should "become the largest of the types where the type parameter is not covariant in what is taken" in {
    def gives(code: String, expected: String) = givesAsOnScala2(withNumbers(
      "class Box[T](val v: T)\ncase class P[T](a: T, b: T)\n" + code.replace("MIX", "(if (c) n else 2.5)")), expected)
    gives("def f[T](s: Set[T]): T = s.head\nval r: Any = f(Set(MIX))\nr.toString", "1.0")
    gives("def f[T](b: Box[T]): T = b.v\nval r: Any = f(new Box(MIX))\nr.toString", "1.0")
    gives("def f[T](a: T): T => String = _ => a.toString\nval r: Any => String = f(MIX)\nr(0)", "1.0")
  }

  // An `if`, a `match` or a `try` is on Scala 2 of the type that it is expected to be, not of what its branches give.
  it should "take an Any that is expected of an if as the type of the if" in {
    def gives(code: String, expected: String) = givesAsOnScala2(withNumbers(code.replace("MIX", "(if (c) n else 2.5)")), expected)
    gives("trait Z[T] { def n: String }\nimplicit val a: Z[Any] = new Z[Any] { def n = \"any\" }\n" +
      "implicit val d: Z[Double] = new Z[Double] { def n = \"double\" }\n" +
      "def f[T](x: T)(implicit z: Z[T]): (T, String) = (x, z.n)\nval r: (Any, String) = f(MIX)\nr.toString", "(1,any)")
    gives("def f[T](a: T)(implicit c: scala.reflect.ClassTag[T]): (T, String) = (a, c.toString)\n" +
      "val r: (Any, String) = f(MIX)\nr.toString", "(1,Any)")
    gives("def f[T](l: List[T])(implicit c: scala.reflect.ClassTag[T]): (T, String) = (l.head, c.toString)\n" +
      "val r: (Any, String) = f(List(1).map(x => n match { case 1 => n case _ => 2.5 }))\nr.toString", "(1,Any)")
    gives("val r: Map[String, AnyVal] = Map(\"a\" -> MIX)\nr.toString", "Map(a -> 1)")
    gives("def f[T](a: T): T = a\nval r: AnyVal = f(MIX)\nr.toString", "1")
    gives("class Z[T](val s: String)\nimplicit val z: Z[AnyVal] = new Z[AnyVal](\"AnyVal\")\n" +
      "def f[T](a: T)(implicit z: Z[T]): (T, String) = (a, z.s)\nval r: (AnyVal, String) = f(MIX)\nr.toString",
      "(1,AnyVal)")
    val tag = "def f[T](a: T)(implicit c: scala.reflect.ClassTag[T]): (T, String) = (a, c.toString)\n"
    gives(tag + "val r: (Any, String) = f(try n catch { case _: Exception => 2.5 })\nr.toString", "(1,Any)")
    gives(tag + "val r: (Any, String) = f(if (c) \"x\" else \"y\")\nr.toString", "(x,Any)")
  }

  // For Scala 3 the `T` of these has to hold an Int too, and it refuses a function that takes a Double.
  it should "give numbers the type of a larger one where an argument beside them asks for that" in {
    def gives(code: String, expected: String) = givesAsOnScala2(
      withNumbers("def s(x: Any): String = x.toString + \":\" + x.getClass.getSimpleName\n" + code), expected)
    val last = "def f[T](a: T, b: T, g: T => String): String = g(a)\n"
    gives(last + "f(n, 2.5, (x: Double) => s(x))", "1.0:Double")
    gives(last + "f(2.5, n, (x: Double) => s(x))", "2.5:Double")
    gives(last + "f(n, 2.5, (x: Any) => s(x))", "1.0:Double")
    gives(last + "val fn: Double => String = s(_)\nf(n, 2.5, fn)", "1.0:Double")
    gives("def f[T](g: T => String, a: T, b: T): String = g(a)\nf((x: Double) => s(x), n, 2.5)", "1.0:Double")
    gives("def f[T](a: T, b: T)(g: T => String): String = g(a)\nf(n, 2.5)((x: Double) => s(x))", "1.0:Double")
    gives("def f[T](a: T, b: T, c: Ordering[T]): T = if (c.lt(a, b)) a else b\n" +
      "s(f(n, 2.5, Ordering.Double.TotalOrdering))", "1.0:Double")
    gives("def f[T](a: T, b: T, c: Set[T]): String = s(a) + c\nf(n, 2.5, Set[Double](1.0))", "1.0:DoubleSet(1.0)")
    gives("def f[T](g: T => String, as: T*): String = as.map(g).mkString\nf((x: Double) => s(x), n, 2.5)",
      "1.0:Double2.5:Double")
    gives("class C { def f[T](a: T, b: T, g: T => String): String = g(a) }\nnew C().f(n, 2.5, (x: Double) => s(x))",
      "1.0:Double")
  }

  // Scala 2 refused these too: no number that is written is a Double, or the function takes a smaller number.
  it should "still refuse a function that takes another number than the largest" in {
    val last = "def f[T](a: T, b: T, g: T => String): String = g(a)\n"
    List("f(n, 2, (x: Double) => x.toString)", "f(n, 2.5, (x: Int) => x.toString)", "f(n, 2.5, (x: String) => x)")
      .foreach(call => withClue(call)(DotcScalaCompiler.compile(withNumbers(last + call)).isLeft shouldBe true))
  }

  it should "give the ClassTag that Scala 2 gave a value of one of several types" in {
    def gives(value: String, expected: String) = givesAsOnScala2(withNumbers(
      "def t[B](g: B)(implicit c: scala.reflect.ClassTag[B]): String = g.toString + \",\" + c\nval x = \"x\"\n" + value), expected)
    gives("t(if (n > 0) n else x)", "1,Any")
    gives("t(if (n > 0) n else ())", "1,AnyVal")
    gives("t(if (n > 0) n else true)", "1,AnyVal")
    gives("t(if (n > 0) n else null)", "1,Any")
    gives("t(if (n > 0) List(1) else Vector(1))", "List(1),scala.collection.immutable.AbstractSeq")
    gives("t(if (n > 0) Some(1) else None)", "Some(1),scala.Option")
    gives("t(n match { case 1 => n; case 2 => x; case _ => () })", "1,Any")
    gives("t(n match { case 1 => n; case _ => () })", "1,AnyVal")
    gives("t[Any](if (n > 0) n else x)", "1,Any")
    gives("Array(n, x).getClass.getSimpleName + Array(n, true).getClass.getSimpleName", "Object[]Object[]")
    gives("List(1, 2).map(v => if (v > 1) v else x).toArray.getClass.getSimpleName", "Object[]")
  }

  // The second typing of a call must not define anything twice, or run it twice. Scala 2 itself fails to compile
  // statements in such an argument, so there is no value of Scala 2 to compare with here.
  it should "define and run once what an argument holds where a call is typed again" in {
    val code = withNumbers("def f[T](a: T)(implicit m: Numeric[T]): T = a\nvar k = 0\n" +
      "val r: Any = f({ case class Q(v: Int); class K; object O { def z = 1 }; def d = 2; k += Q(1).v + O.z + d\n" +
      "  if (c) n else 2.5 })\nr.toString + k")
    DotcScalaCompiler.compile(code) shouldBe Right("1.04")
  }

  it should "type calls that are nested deeply, each of them twice" in {
    givesAsOnScala2(withNumbers("def f[T](a: T)(implicit m: Numeric[T]): T = a\nval r: Any = " + "f(" * 14 +
      "(if (c) n else 2.5)" + ")" * 14 + "\nr.toString"), "1.0")
  }

  // Every call around another one is typed twice where the first try fails, and that must not add up: 30 calls
  // that are nested would then be typed a thousand million times.
  it should "report an error inside deeply nested calls without typing them over and over" in {
    val nested = (0 until 30).map(i => s"g(List(1).map(x$i => ").mkString + "nothingHere" + "))" * 30
    val code = "def g[T](a: T): T = a\nval r: Any = " + nested + "\nr.toString"
    val compiled = Future(DotcScalaCompiler.compile(code))(ExecutionContext.global)
    Await.result(compiled, 2.minutes).left.map(_.toString) should matchPattern {
      case Left(message: String) if message.contains("nothingHere") =>
    }
  }

  // A call that could not be typed once must be typed again where something around it differs, as the type of a
  // parameter does that an overloaded method gives a lambda.
  it should "type a call again where an overloaded method gives a lambda around it another parameter" in {
    givesAsOnScala2(withNumbers("def f[T](a: T): T = a\n" +
      "object O {\n  def m(g: String => Any): String = \"s\" + g(\"x\")\n" +
      "  def m(g: Int => Any, d: Int): String = \"i\" + g(d)\n}\n" +
      "O.m(x => f(if (x > 0) (if (c) n else 2.5) else 0), 1)"), "i1")
  }

  // Scala 3 keeps the key of `a -> b` in a local of its own, and such a method grew past what the JVM allows.
  "A long body of `Map` entries that Scala 2 compiled" should "compile" in {
    val maps = (0 until 600).map(i => "Map(\"id\" -> \"a" + i + "\", \"amount\" -> " + i + ", \"currency\" -> \"EUR\")")
    givesAsOnScala2(withNumbers("val l: List[Map[String, Any]] = List(" + maps.mkString(",\n") + ")\nl.size"), 600)
  }

  it should "leave the order of key and value, and a `->` of the code itself, as they were" in {
    givesAsOnScala2(withNumbers("case class R(s: Int) { def ->(o: Int) = s * 10 + o }\nvar log = \"\"\n" +
      "val pair = { log += \"k\"; \"a\" } -> { log += \"v\"; n }\nlog + pair + (R(n) -> 2)"), "kv(a,1)12")
  }

  private val mixed = "(if (c) n else 2.5)"

  private def gives(expected: String, code: String) = givesAsOnScala2(withNumbers(code.replace("MIX", mixed)), expected)

  "A number in a `case` lambda that an `Any` is expected of" should "stay as it is" in {
    gives("List(1, 2.5)", "val r: List[Any] = List(1, 2).map { case 1 => n; case _ => 2.5 }\nr.toString")
    gives("List(1.0, 2.5)", "val r = List(1, 2).map { case 1 => n; case _ => 2.5 }\nr.toString")
  }

  "A number in a Java list" should "stay as it is where the type of the list says `Any`" in {
    gives("[1]", "val r: java.util.List[Any] = java.util.Collections.singletonList(MIX)\nr.toString")
    gives("[1, 2.5]", "val r: java.util.List[Any] = java.util.Arrays.asList(n, 2.5)\nr.toString")
    gives("[1.0, 2.5]", "val r = java.util.Arrays.asList(n, 2.5)\nr.toString")
  }

  "A number given to an overloaded method" should "stay as it is where Scala 2 passed an `Any` on to it" in {
    gives("Map(z -> 3, a -> 1)", "val r: Map[String, Any] = Map(\"z\" -> 3) ++ Map(\"a\" -> MIX)\nr.toString")
    gives("Map(z -> 3, a -> 1)", "val r: Map[String, Any] = Map(\"z\" -> 3).concat(Map(\"a\" -> MIX))\nr.toString")
    gives("Map(a -> 1)", "val r: Map[String, Any] = Map(\"a\" -> 1).map { case (k, v) => k -> MIX }\nr.toString")
    gives("TreeMap(z -> 1)", "val r: scala.collection.immutable.SortedMap[String, Any] = " +
      "scala.collection.immutable.SortedMap(\"z\" -> 0).map(p => p._1 -> MIX)\nr.toString")
    gives("Full(1)", "val r: net.liftweb.common.Box[Any] = net.liftweb.util.Helpers.tryo(MIX)\nr.toString")
    gives("List(1)", "object O {\n  def f[B](x: List[B]): List[B] = x\n  def f[B](x: Set[B]): Set[B] = x\n}\n" +
      "val r: List[Any] = O.f(List(MIX))\nr.toString")
  }

  // Scala 2 did not pass the expected type on in these, so the number became a Double there too.
  it should "become the larger type where Scala 2 made it one" in {
    gives("List(1.0)", "val r: Iterable[Any] = Map(\"a\" -> 1).map(p => MIX)\nr.toString")
    gives("List((k,1), 1.0)", "val r: Iterable[Any] = Map(\"k\" -> 1) ++ List(MIX)\nr.toString")
    gives("Vector(1.0)", "val r: Seq[Any] = \"a\".flatMap(ch => List(MIX))\nr.toString")
    gives("Set(0, 1.0)", "val r: Set[Any] = Set[Any](0) ++ List(MIX)\nr.toString")
    gives("Full(1.0)", "val r: Any = net.liftweb.util.Helpers.tryo(MIX)\nr.toString")
  }

  // Scala 2 passed the expected type on where only one of the methods of an overloaded name was left: one that
  // takes as many arguments, and gives what can be what the call is expected to give.
  "A number given to a method that one of several is left of" should "stay as it is" in {
    gives("List(1)", "object O {\n  def f(g: Int => Int): String = \"i\"\n  def f[B](g: Int => B): List[B] = " +
      "List(g(1))\n}\nval r: List[Any] = O.f(x => MIX)\nr.toString")
    gives("List(1)", "object O {\n  def f[B](g: Int => B): List[B] = List(g(1))\n  def f[B](g: (Int, Int) => B): " +
      "List[B] = List(g(1, 2))\n}\nval r: List[Any] = O.f((x: Int) => MIX)\nr.toString")
    gives("List(1)", "object O {\n  def f[B](x: B): List[B] = List(x)\n  def f[B](x: B, y: B): List[B] = " +
      "List(x, y)\n}\nval r: List[Any] = O.f(MIX)\nr.toString")
    gives("a=1", "val r: java.util.Map.Entry[String, Any] = java.util.Map.entry(\"a\", MIX)\nr.toString")
  }

  "A number given to a method that several are left of" should "become the larger type, as on Scala 2" in {
    gives("[1.0]", "val r: java.util.List[Any] = java.util.List.of(MIX)\nr.toString")
    gives("[1.0, s]", "val r: java.util.List[Any] = java.util.List.of(MIX, \"s\")\nr.toString")
    gives("List(1.0)", "object O {\n  def f[B](x: List[B]): List[B] = x\n  def f[B](x: Option[B]): List[B] = " +
      "x.toList\n}\nval r: List[Any] = O.f(List(MIX))\nr.toString")
    gives("List(1.0)", "object O {\n  def f[B](x: B): List[B] = List(x)\n  def f[B](x: B*): List[B] = x.toList\n}\n" +
      "val r: List[Any] = O.f(MIX)\nr.toString")
    gives("ArraySeq(1.0)", "val r: IndexedSeq[Any] = \"a\".map(ch => MIX)\nr.toString")
  }

  "A number in a call that takes a default value" should "stay as it is, as on Scala 2" in {
    gives("List(1, 2.5)", "def f[T](v: T = 1, w: T = 2) = List(v, w)\nval r = f(w = 2.5)\nr.toString")
    gives("List(2.5, 2)", "def f[T](v: T, w: T = 2) = List(v, w)\nval r = f(2.5)\nr.toString")
    gives("Q(2.5,0)", "case class Q[T](v: T, w: T = 0)\nval r = Q(2.5)\nr.toString")
    gives("List(1.0, 2.5)", "def f[T](v: T, w: T) = List(v, w)\nval r = f(w = 2.5, v = 1)\nr.toString")
    // A default value of another type does not keep the numbers that were written apart.
    gives("List(1.0, 2.5, c)", "def f[T](a: T, b: T, c: String = \"c\") = List[Any](a, b, c)\nval r = f(n, 2.5)\nr.toString")
    gives("List(1.0, 2.5, List())", "def f[T](a: T, b: T, c: List[T] = Nil) = List[Any](a, b, c)\nval r = f(n, 2.5)\nr.toString")
    gives("List(1.0, 2.5, 7)", "def f[A, B](a: A, b: A, c: B = 7) = List[Any](a, b, c)\nval r = f(n, 2.5)\nr.toString")
  }

  "A number that `copy` keeps" should "get the type that it had on Scala 2" in {
    val p = "case class P[T](v: T, w: T)\n"
    gives("P(1.0,2.5)", p + "val r = P(1, 2).copy(w = 2.5)\nr.toString")
    gives("P(1.0,2.5)", p + "val r = new P(1, 2).copy(w = 2.5)\nr.toString")
    gives("P(1.0,2.5)", p + "def make = P(1, 2)\nval r = make.copy(w = 2.5)\nr.toString")
    gives("P(2.5,2.0)", p + "val r = P(1, 2).copy(v = 2.5)\nr.toString")
    gives("P(3.0,2.5)", p + "val r = P(1, 2).copy(w = 2.5).copy(v = 3)\nr.toString")
    gives("P(1.5,3.0)", p + "val r = P(1.5, 2).copy(w = 3)\nr.toString")
    gives("P(1,s)", p + "val r = P(1, 2).copy(w = \"s\")\nr.toString")
    gives("P(1,2.5)", p + "val r: P[Any] = P(1, 2).copy(w = 2.5)\nr.toString")
    gives("Q(1,2,2.5)", "case class Q[A, B](a: A, b: A, c: B)\nval r = Q(1, 2, 3).copy(c = 2.5)\nr.toString")
  }

  "A number that the expected type bounds from outside" should "stay as it is" in {
    gives("Some((1,2))", "val r: Option[(Any, Int)] = Option(1).flatMap(x => Option(2).map(y => (MIX, y)))\nr.toString")
    gives("Some((1,2))", "val r: Option[(Any, Int)] = for (x <- Option(1); y <- Option(2)) yield (MIX, y)\nr.toString")
  }

  "A call that has to be typed once more by itself" should "leave what the calls beside it are expected to give" in {
    gives("List(2.0, 1)", "def f[T](a: T)(implicit m: Numeric[T]): T = m.plus(a, a)\ndef g[T](a: T): T = a\n" +
      "val r: List[Any] = List(f(MIX), g(MIX))\nr.toString")
    gives("5.5", "def l[T](a: List[T])(implicit m: Numeric[T]): T = a.sum(m)\n" +
      "val r: Any = l(List((1, 2), (3, 4)).map { case (x, y) if x > 1 => y; case (x, _) => x + 0.5 })\nr.toString")
  }

  "A pattern that looks like a call" should "be typed as before where an Any is expected" in {
    def gives(code: String, expected: String) = givesAsOnScala2(inMethodBody(code), expected)
    gives("val a: Array[Any] = Array(\"x\", \"y\")\na match { case Array(p, q) => p.toString + q\n case _ => \"no\" }", "xy")
    gives("val a: Array[AnyVal] = Array(1, 2)\nval Array(p, q) = a\np.toString + q", "12")
    gives("val o: Option[Any] = Some(\"x\")\no match { case Some(p) => p.toString\n case None => \"no\" }", "x")
  }

  // Scala 2 gave the value of the branch. Scala 3 types the branch as a Unit where there is no `else`.
  "An if without else that is used as a value" should "give the value of its branch" in {
    def gives(code: String, expected: String) = givesAsOnScala2(withNumbers(code), expected)
    gives("val r = if (n > 0) n\nr.toString", "1")
    gives("val r = if (n < 0) n\nr.toString", "()")
    gives("s\"${if (n > 0) \"b\"}\" + (\"\" + (if (n > 0) \"c\")) + (if (n > 0) 2.5).toString", "bc2.5")
    gives("def f(b: Boolean): Any = if (b) \"b\"\n\"\" + f(c) + f(!c)", "b()")
    gives("val buf = scala.collection.mutable.Set[Int]()\ndef f(b: Boolean) = if (b) buf.add(1)\nf(c).toString", "true")
    gives("List(1, -1).map(x => if (x > 0) x).toString + Some(if (n > 0) \"b\")", "List(1, ())Some(b)")
    gives("val r = if (n > 0) if (n > 5) \"a\"\nr.toString", "()")
  }

  it should "give the values of the branches in a chain whose last else is missing" in {
    def gives(code: String, expected: String) = givesAsOnScala2(withNumbers(code), expected)
    gives("def f(x: Int) = if (x == 1) \"one\" else if (x == 2) \"two\"\nf(1).toString + f(2) + f(3)", "onetwo()")
    gives("def g(x: Int) = if (x == 1) x else if (x == 2) 2.5\ng(1).toString + g(2) + g(3)", "12.5()")
    gives("def f(x: Int) = if (x == 1) \"a\" else if (x == 2) \"b\" else if (x == 3) \"c\"\nf(1).toString + f(2) + f(3) + f(4)", "abc()")
    gives("val r = if (n == 2) \"x\" else if (n == 1) \"y\"\nr.toString", "y")
    gives("val m: Map[String, Any] = Map(\"k\" -> (if (n == 1) \"y\" else if (n == 2) \"z\"))\nm.toString", "Map(k -> y)")
    gives("List(1, 2, 3).map(x => if (x == 1) \"a\" else if (x == 2) \"b\").toString", "List(a, b, ())")
    gives("def f(x: Int) = if (x == 1) \"one\" else { if (x == 2) \"two\" }\nf(1).toString + f(2) + f(3)", "onetwo()")
  }

  it should "run each statement of a chain once" in {
    givesAsOnScala2(withNumbers(
      "var k = 0\nval buf = scala.collection.mutable.ListBuffer.empty[Int]\n" +
        "if (n == 1) k += 1 else if (n == 2) k += 10\nif (n == 2) buf += 2 else if (n == 1) buf += 1\n" +
        "def h(x: Int): Unit = if (x == 1) buf += 5 else if (x == 2) buf += 6\nh(1)\nh(2)\nh(3)\n" +
        "\"\" + k + buf.mkString(\",\")"), "11,5,6")
  }

  it should "stay a Unit where Unit is expected, and as a statement" in {
    givesAsOnScala2(withNumbers("def f(b: Boolean) = if (b) println(\"x\")\nf(!c).toString"), "()")
    givesAsOnScala2(withNumbers(
      "var k = 0\nval buf = scala.collection.mutable.Set[Int]()\nif (n > 0) k += 1\nif (n > 0) buf.add(2)\n" +
        "def g(b: Boolean): Unit = if (b) 5\nList(1).foreach(x => if (x > 0) buf.add(x))\ng(c)\n\"\" + k + buf.size"), "12")
    // A call whose type argument Scala takes from what is expected keeps doing so in a statement.
    givesAsOnScala2(withNumbers("def none[T]: T = null.asInstanceOf[T]\nif (n > 0) none\n\"ok\""), "ok")
  }

  it should "stay as Scala 3 reads it in code with Scala 3 layout" in {
    DotcScalaCompiler.compile(inMethodBody("val n = 1\nval r = if n > 0 then\n  n\nr.toString")) shouldBe Right("()")
  }

  "Code that the built-in imports get in the way of" should "compile as it did without them" in {
    val executionContext = inMethodBody(
      """import scala.concurrent._
        |import scala.concurrent.duration._
        |import ExecutionContext.Implicits.global
        |Await.result(Future(1), 5.seconds)""".stripMargin)
    val added = inMethodBody("\"GET /x\".exists(_ == '/') + \"abc\"(1).toString")

    DotcScalaCompiler.check(executionContext) shouldBe Nil
    DotcScalaCompiler.compile(executionContext) shouldBe Right(1)
    DotcScalaCompiler.check(added) shouldBe Nil
    DotcScalaCompiler.compile(added) shouldBe Right("trueb")
  }

  "Code that Scala 2 and Scala 3 both refuse" should "report what Scala 3 says" in {
    val code = "val x: Int = \"a\"; x"

    DotcScalaCompiler.check(code).map(_.severity).distinct shouldBe List("ERROR")
    val failure = DotcScalaCompiler.compile(code).left.getOrElse(fail("the code compiled"))
    failure.cause shouldBe None
    failure.message should include("Required: Int")
  }

  // Looking for an import that would help searches the whole classpath, which takes seconds for each run.
  "Refused code" should "be reported without a search for an import that would help" in {
    val code = "val value: Any = 1; (value + 2) == null"

    val checked = DotcScalaCompiler.check(code).map(_.message).mkString
    val compiled = DotcScalaCompiler.compile(code).left.getOrElse(fail("the code compiled")).message
    List(checked, compiled).foreach { message =>
      message should include("is not a member of Any")
      message should not include "might fix the problem"
    }
  }

  // Stored code stands inside a method, which is where each of these is compiled.
  "Code with an early initializer" should "set its values before a trait reads them, as on Scala 2" in {
    def gives(code: String, expected: Any) =
      givesAsOnScala2(inMethodBody("trait T { val a: Int; val b = a + 1 }\n" + code), expected)
    gives("val x = new { val a = 5 } with T\nx.b", 6)
    // The values may use the parameters of the class that is defined, as early initializers mostly did.
    gives("class B(k: Int) extends { val a = k * 2 } with T { def t = b }\nnew B(3).t", 7)
    gives("class B(val k: Int, names: Map[String, Int]) extends { val a = k + names(\"x\"); val c = a } with T\n" +
      "new B(1, Map(\"x\" -> 2)).b", 4)
    gives("val x = new { val a = 5; val e = 9 } with T\nx.e", 9)
    gives("val k = 7\nval x = new {\n  val a = k * 2\n} with T\nx.b", 15)
    gives("def f(k: Int) = (new { val a = k } with T).b\nf(2)", 3)
    gives("object O extends { val a = 5 } with T\nO.b", 6)
    givesAsOnScala2(inMethodBody("val log = new StringBuilder\n" +
      "trait U { val a: String; log.append(\"U:\" + a + \" \") }\n" +
      "val x = new { val a = { log.append(\"early \"); \"v\" } } with U { log.append(\"body\") }\nlog.toString"), "early U:v body")
  }

  it should "override a value that a trait sets, as on Scala 2" in {
    givesAsOnScala2(inMethodBody(
      "trait T { val a: Int = 1; val b = a + 1 }; val t = new { override val a = 5 } with T; t.b == 6"), true)
  }

  "Code with an early initializer that no class can stand in for" should "be refused with a message that says to rewrite it" in {
    // A parent that is a class needs the values as parameters, and a type cannot be one.
    val code = "class P; class C extends { type N = Int; val a: N = 5 } with P; new C().a == 5"

    DotcScalaCompiler.check(code).map(_.message).mkString should include("early initializer")
    DotcScalaCompiler.compile(code).left.getOrElse(fail("the code compiled")).message should include("early initializer")
  }

  "Code that uses a library that was removed" should "be refused with a message that says which" in {
    def messagesOf(code: String) = List(
      DotcScalaCompiler.check(code).map(_.message).mkString,
      DotcScalaCompiler.compile(code).left.getOrElse(fail("the code compiled")).message)

    messagesOf("import scala.reflect.runtime.universe._\ntypeOf[Int].decls.toString")
      .foreach(_ should include("of scala.reflect.runtime only TypeTag, typeOf and the name"))
    messagesOf("import net.liftweb.mapper.By\nval found = code.model.dataAccess.MappedBank.find(By(1, 2))\nfound")
      .foreach(_ should include("Lift Mapper was removed"))
  }

  // Scala 2 said what a type parameter is after the argument list that names it, and so widened a number of a later one.
  "A number in a later argument list" should "be widened to what the first list said, as on Scala 2" in {
    def gives(code: String, expected: String) = givesAsOnScala2(withNumbers(code.replace("MIX", "(if (c) n else 2.5)")), expected)
    val two = "def f[B](x: B)(y: B): List[B] = List(x, y)\n"
    gives(two + "val r: List[Any] = f(MIX)(3)\nr.toString", "List(1.0, 3.0)")
    gives("object O {\n  def f[B](x: B)(y: B): List[B] = List(x, y)\n  def f[B](x: B, y: B, z: B): List[B] = List(x)\n}\n" +
      "val r: List[Any] = O.f(MIX)(3)\nr.toString", "List(1.0, 3.0)")
    gives("val r: Any = Option(1).fold(2.5)(x => MIX)\nr.toString", "1.0")
    gives("val r: Any = Option(0).fold(2.5)(x => n)\nr.toString", "1.0")
    gives("val r: List[Any] = Option(1).fold(List(2.5))(x => List(MIX))\nr.toString", "List(1.0)")
    gives(two + "val r: List[Any] = f(\"a\": Any)(MIX)\nr.toString", "List(a, 1)")
  }

  // Scala 2 widened the numbers of any argument list, and of a call that takes a default value where the default
  // is of the larger type, or of the type parameter.
  "Numbers of later argument lists and beside default values" should "become what they became on Scala 2" in {
    def gives(code: String, expected: String) = givesAsOnScala2(withNumbers(code), expected)
    val later = "def f[T](s: String = \"x\")(xs: T*) = xs.mkString(\"|\")\n"
    gives(later + "f()(n, 2.5)", "1.0|2.5")
    gives(later + "f(\"y\")(n, 2.5)", "1.0|2.5")
    gives(later + "f()('a', n)", "97|1")
    gives("def f[T](s: String)(a: T, b: T) = List[Any](a, b).mkString(\"|\")\nf(\"y\")(n, 2.5)", "1.0|2.5")
    def same(default: String) = s"def f[T](a: T, b: T, d: T = $default) = List[Any](a, b, d).mkString(\"|\")\n"
    gives(same("9.5") + "f(n, 2.5)", "1.0|2.5|9.5")
    gives(same("null.asInstanceOf[T]") + "f(n, 2.5)", "1.0|2.5|null")
    gives(same("9") + "f(n, 2.5)", "1|2.5|9")
    gives(same("9.5") + "f(n, 2)", "1|2|9.5")
    val named = "def f[T, U](a: T, b: T, u: U = \"u\", k: Long = 5) = List[Any](a, b, u, k).mkString(\"|\")\n"
    gives(named + "f(n, 2.5, k = n)", "1.0|2.5|u|1")
    val overloaded = "class K {\n  def f[T](a: T, b: T, s: String = \"x\") = List[Any](a, b).mkString(\"|\")\n  def f(a: String) = a\n}\n"
    gives(overloaded + "new K().f(n, 2.5)", "1.0|2.5")
  }

  // Typing such a call again because of its numbers, although it has an error, doubles the time for every level.
  "An error inside calls that are nested with `++`" should "be reported without twice the time for each level" in {
    val entries = (0 until 12).foldRight("Map(\"z\" -> nothingHere)") { (level, inner) =>
      s"""Map("k$level" -> MIX) ++ ($inner)"""
    }
    val code = withNumbers(s"val r: Map[String, Any] = $entries\nr.toString".replace("MIX", mixed))
    val started = System.nanoTime()

    DotcScalaCompiler.compile(code).left.getOrElse(fail("the code compiled")).message should include("nothingHere")
    (System.nanoTime() - started) / 1000000000L should be < 120L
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

  "Compiling" should "leave no directory behind and still load the classes used only later" in {
    def directories(): Set[String] =
      new java.io.File(System.getProperty("java.io.tmpdir")).list().filter(_.startsWith("obp-dynamic-")).toSet
    val before = directories()
    // Crate and the inner function are linked only when the returned function is first called.
    val compiled = DotcScalaCompiler.compile(
      """case class Crate(n: Int)
        |val function = (k: Int) => {
        |  val box = List(k).map(Crate(_)).head
        |  val loader = box.getClass.getClassLoader
        |  val name = box.getClass.getName.replace('.', '/') + ".class"
        |  val stream = loader.getResourceAsStream(name)
        |  val readable = try stream.read() == 0xca finally stream.close()
        |  val urlReadable = loader.getResource(name).openStream().read() == 0xca
        |  box.copy(n = box.n + 1).n + (if readable && urlReadable then 0 else 100)
        |}
        |function""".stripMargin)
    DotcScalaCompiler.compile("val x: Int = \"a\"; x").isLeft shouldBe true

    (directories() -- before) shouldBe empty
    compiled.map(_.asInstanceOf[Int => Int].apply(1)) shouldBe Right(2)
  }

  // A connector method may hold a whole JSON answer in one string. A service thread has the default stack, and the
  // text is scanned on it.
  "A long string in stored code" should "be read on a thread with the default stack" in {
    def onNewThread[T](body: => T): T = {
      val result = new java.util.concurrent.FutureTask[T](() => body)
      new Thread(result).start()
      result.get()
    }
    for {
      length <- List(12000, 60000)
      (name, piece) <- List("plain" -> "x", "escaped" -> "\\\"a\\\":1,")
    } withClue(s"$length characters, $name: ") {
      val written = piece * (length / piece.length)
      val code = "var n = 0; do { n += 1 } while (n < 2)\nval text = \"" + written + "\"\nn + text.length"
      val expected = 2 + written.replace("\\", "").length
      onNewThread(DotcScalaCompiler.compile(code)) shouldBe Right(expected)
      onNewThread(DotcScalaCompiler.check(code)) shouldBe Nil
    }
  }

  it should "be read as the value of an early initializer" in {
    val text = "x" * 20000
    DotcScalaCompiler.compile("class P\ntrait T { def s: String; val size = s.length }\n" +
      "(new { var s = \"" + text + "\" } with P with T).size") shouldBe Right(20000)
  }

  // The compiler puts a cast to an array of what the element type erases to after the call, so the array that the
  // ClassTag makes has to be one of that class.
  "An array of values of unrelated types" should "be made, read and written" in {
    val types = "case class Q(a: Int)\nclass S2 extends Serializable { override def toString = \"S2\" }\n"
    val pairs = List("Q(2)" -> "Integer.valueOf(3)", "new RuntimeException(\"x\").getMessage" -> "Q(2)",
      "new S2" -> "Q(2)", "\"a\"" -> "Q(2)", "\"a\"" -> "Integer.valueOf(3)", "BigDecimal(1)" -> "\"a\"",
      "\"a\"" -> "List(1)", "Q(2)" -> "List(1)", "Some(1)" -> "\"a\"", "List(1)" -> "Set(1)", "Q(2)" -> "1", "1" -> "\"a\"",
      "1" -> "true", "new java.util.Date(0L).getTime" -> "\"a\"", "java.time.LocalDate.of(2020, 1, 2)" -> "\"a\"",
      "new java.util.UUID(1L, 2L)" -> "Q(2)", "Array(1).length" -> "Array(\"a\").toList")
    for ((a, b) <- pairs) withClue(s"$a and $b: ") {
      val code = types + s"val n = \"1\".toInt\nval x = $a\nval y = $b\n" +
        """val made = Array(x, y)
          |made(0) = y
          |val more = made ++ Array(x)
          |def first[T: scala.reflect.ClassTag](a: T, b: T): Array[T] = Array(a, b).take(1)
          |List(made.length, made.map(_.toString).mkString(","), more.length, List(x, y).toArray.length, Seq(x, y).toArray.last,
          |  Array.fill(2)(if (n > 0) x else y).length, Option(if (n > 0) x else y).toArray.head, first(x, y).length,
          |  made.reverse.head, made.filter(_ != null).length, made.toList.size, Array.tabulate(2)(i => if (i > 0) x else y).last)
          |  .mkString("|")""".stripMargin
      val shown = DotcScalaCompiler.compile(types + s"val x = $a\nval y = $b\nList(x.toString, y.toString)") match {
        case Right(List(x: String, y: String)) => (x, y)
        case other => fail(other.toString)
      }
      val (x, y) = shown
      DotcScalaCompiler.compile(code) shouldBe Right(s"2|$y,$y|3|2|$y|2|$x|1|$y|2|2|$x")
    }
  }

  it should "be made where no value says what the elements are" in {
    def gives(code: String, expected: Any) = withClue(code)(DotcScalaCompiler.compile(code) shouldBe Right(expected))
    gives("Array().length + List().toArray.length + Array.empty.length + Option(null).toArray.length", 0)
    gives("List(null).toArray.length + Array(None, null).length", 3)
    gives("def f(x: Array[String]) = x.getClass.getSimpleName\nf(Array()) + f(List().toArray) + f(Array.empty)",
      "String[]String[]String[]")
    gives("val a: Array[String] = Array()\nval b: Array[Int] = Array.empty\na.getClass.getSimpleName + b.getClass.getSimpleName",
      "String[]int[]")
    gives("def g[T: scala.reflect.ClassTag](x: T*): Int = x.toArray.length\ng() + g(1, \"a\")", 2)
    gives("val a = Array.ofDim[Int](2, 2)\na(0)(1) + Array.concat(Array(1), Array(2)).sum", 3)
  }
}

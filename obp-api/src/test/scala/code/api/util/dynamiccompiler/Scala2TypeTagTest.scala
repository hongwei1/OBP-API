package code.api.util.dynamiccompiler

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

package scala2types {
  case class P(name: String, age: Option[Int])
  class Q
  trait Tr
  class R extends Q with Tr
  class X1[T]
  case class Out(a: Int)
  object Ob {
    case class In(b: Int)
    type A2 = Out
    class G[T]
    trait Co[+T]
    trait Con[-T]
  }
  object Aliases {
    type Al = List[Int]
    type Gen[X] = Map[String, X]
  }
}

/**
 * `TypeTag` and `typeOf` of scala-reflect, in code that was stored on the Scala 2 build. Every expected value was
 * taken from Scala 2.13.18 and the real scala-reflect, with classes of the same shape.
 */
class Scala2TypeTagTest extends AnyFlatSpec with Matchers {

  private val Names = "import scala.reflect.runtime.universe._\nimport scala.reflect.runtime.{universe => ru}\n" +
    "def f[T: TypeTag] = typeOf[T].toString\ndef nested[T: TypeTag] = typeOf[List[T]].toString\n" +
    "def g[T](x: T)(implicit t: TypeTag[T]) = t.tpe\n"

  // One snippet for a group of expressions: every snippet has to be compiled.
  private def give(cases: List[(String, String)]) = {
    val code = cases.map { case (expression, _) => s"(\n$expression\n).toString" }.mkString(Names + "List[String](", ",\n", ")")
    DotcScalaCompiler.compile(code) match {
      case Right(values: List[_]) =>
        cases.lazyZip(values).toList.collect { case ((expression, expected), value) if value != expected =>
          s"$expression: $value, and on Scala 2 $expected" } shouldBe Nil
      case other => fail(other.toString)
    }
  }

  "TypeTag" should "describe and compare types as scala-reflect did" in {
    give(List(
      "f[List[Int]]" -> "List[Int]",
      "f[String]" -> "String",
      "f[Map[String, Option[Int]]]" -> "Map[String,Option[Int]]",
      "f[code.api.util.dynamiccompiler.scala2types.P]" -> "code.api.util.dynamiccompiler.scala2types.P",
      "f[(Int, String)]" -> "(Int, String)",
      "f[Int => String]" -> "Int => String",
      "f[Any]" -> "Any",
      "f[Array[Byte]]" -> "Array[Byte]",
      "f[java.util.Date]" -> "java.util.Date",
      "f[BigDecimal]" -> "BigDecimal",
      "f[Seq[_]]" -> "Seq[_]",
      "f[Unit]" -> "Unit",
      "typeOf[List[Int]] =:= typeOf[List[Int]]" -> "true",
      "typeOf[List[Int]] <:< typeOf[Seq[Any]]" -> "true",
      "typeOf[List[Int]].typeSymbol.name" -> "List",
      "typeOf[List[Int]].typeSymbol.fullName" -> "scala.collection.immutable.List",
      "typeOf[Map[String, Int]].typeArgs" -> "List(String, Int)",
      "typeOf[List[Int]].typeSymbol" -> "class List",
      "implicitly[TypeTag[List[Int]]]" -> "TypeTag[List[Int]]",
      "typeTag[code.api.util.dynamiccompiler.scala2types.P].tpe" -> "code.api.util.dynamiccompiler.scala2types.P",
      "weakTypeOf[code.api.util.dynamiccompiler.scala2types.P]" -> "code.api.util.dynamiccompiler.scala2types.P"))
    give(List(
      "typeOf[List[Int]].typeConstructor" -> "List",
      "typeOf[code.api.util.dynamiccompiler.scala2types.P].typeSymbol.isClass" -> "true",
      "typeOf[code.api.util.dynamiccompiler.scala2types.P].typeSymbol.asClass.isCaseClass" -> "true",
      "typeOf[Option[Int]].baseClasses.map(_.name).mkString(\",\")" -> "Option,Serializable,Product,Equals,IterableOnce,Object,Any",
      "typeOf[code.api.util.dynamiccompiler.scala2types.Aliases.Al]" -> "code.api.util.dynamiccompiler.scala2types.Aliases.Al",
      "typeOf[code.api.util.dynamiccompiler.scala2types.Aliases.Al].dealias" -> "List[Int]",
      "typeOf[code.api.util.dynamiccompiler.scala2types.Aliases.Al] =:= typeOf[List[Int]]" -> "true",
      "g(List(1))" -> "List[Int]",
      "g(\"x\")" -> "String",
      "g(1)" -> "Int",
      "ru.typeOf[code.api.util.dynamiccompiler.scala2types.P]" -> "code.api.util.dynamiccompiler.scala2types.P",
      "typeOf[List[Int]].typeArgs.head =:= typeOf[Int]" -> "true",
      "typeOf[String] == typeOf[String]" -> "true",
      "typeOf[List[String]].hashCode == typeOf[List[String]].hashCode" -> "true"))
    give(List(
      "f[code.api.util.dynamiccompiler.scala2types.Out]" -> "code.api.util.dynamiccompiler.scala2types.Out",
      "f[code.api.util.dynamiccompiler.scala2types.Ob.In]" -> "code.api.util.dynamiccompiler.scala2types.Ob.In",
      "f[code.api.util.dynamiccompiler.scala2types.Ob.A2]" -> "code.api.util.dynamiccompiler.scala2types.Ob.A2",
      "f[code.api.util.dynamiccompiler.scala2types.P]" -> "code.api.util.dynamiccompiler.scala2types.P",
      "f[code.api.util.dynamiccompiler.scala2types.Aliases.Al]" -> "code.api.util.dynamiccompiler.scala2types.Aliases.Al",
      "f[code.api.util.dynamiccompiler.scala2types.Aliases.Gen[Int]]" -> "code.api.util.dynamiccompiler.scala2types.Aliases.Gen[Int]",
      "typeOf[code.api.util.dynamiccompiler.scala2types.Aliases.Gen[Int]].dealias" -> "scala.collection.immutable.Map[String,Int]",
      "typeOf[List[code.api.util.dynamiccompiler.scala2types.Aliases.Al]].dealias" -> "List[code.api.util.dynamiccompiler.scala2types.Aliases.Al]",
      "f[scala.collection.immutable.List[Int]]" -> "List[Int]",
      "f[scala.collection.immutable.Map[Int, Int]]" -> "scala.collection.immutable.Map[Int,Int]",
      "f[scala.collection.mutable.Map[Int, Int]]" -> "scala.collection.mutable.Map[Int,Int]",
      "f[scala.math.BigDecimal]" -> "scala.math.BigDecimal",
      "f[java.math.BigDecimal]" -> "java.math.BigDecimal",
      "f[java.lang.Integer]" -> "Integer",
      "f[java.lang.String]" -> "String",
      "f[Seq[Int]]" -> "Seq[Int]",
      "f[Vector[Int]]" -> "Vector[Int]",
      "f[Set[Int]]" -> "Set[Int]",
      "f[scala.concurrent.Future[Int]]" -> "scala.concurrent.Future[Int]",
      "f[Either[String, Int]]" -> "Either[String,Int]",
      "f[java.util.List[String]]" -> "java.util.List[String]",
      "f[Throwable]" -> "Throwable"))
    give(List(
      "f[Exception]" -> "Exception",
      "f[Iterable[Int]]" -> "Iterable[Int]",
      "f[scala.util.Try[Int]]" -> "scala.util.Try[Int]",
      "f[StringBuilder]" -> "StringBuilder",
      "f[Object]" -> "Object",
      "f[AnyRef]" -> "AnyRef",
      "f[AnyVal]" -> "AnyVal",
      "f[Nothing]" -> "Nothing",
      "f[Null]" -> "Null",
      "f[Some[Int]]" -> "Some[Int]",
      "f[None.type]" -> "None.type",
      "f[code.api.util.dynamiccompiler.scala2types.Ob.type]" -> "code.api.util.dynamiccompiler.scala2types.Ob.type",
      "f[scala.collection.Seq[Int]]" -> "scala.collection.Seq[Int]",
      "f[() => Int]" -> "() => Int",
      "f[(Int, Int) => Int]" -> "(Int, Int) => Int",
      "f[(Int => Int) => Int]" -> "(Int => Int) => Int",
      "f[((Int, Int)) => Int]" -> "((Int, Int)) => Int",
      "f[Int => Int => Int]" -> "Int => (Int => Int)",
      "f[Option[(Int, String)]]" -> "Option[(Int, String)]",
      "f[Option[Int => Int]]" -> "Option[Int => Int]",
      "f[Tuple2[Int, String]]" -> "(Int, String)",
      "f[PartialFunction[Int, Int]]" -> "PartialFunction[Int,Int]"))
    give(List(
      "f[Tuple1[Int]]" -> "(Int,)",
      "nested[Int]" -> "List[Int]",
      "nested[Option[String]]" -> "List[Option[String]]",
      "f[List[_]]" -> "List[_]",
      "f[Map[_, _]]" -> "Map[_, _]",
      "f[code.api.util.dynamiccompiler.scala2types.Ob.G[Int]]" -> "code.api.util.dynamiccompiler.scala2types.Ob.G[Int]",
      "f[Option[List[Map[String, Int]]]]" -> "Option[List[Map[String,Int]]]",
      "typeOf[code.api.util.dynamiccompiler.scala2types.Ob.Co[code.api.util.dynamiccompiler.scala2types.R]] <:< typeOf[code.api.util.dynamiccompiler.scala2types.Ob.Co[code.api.util.dynamiccompiler.scala2types.Q]]" -> "true",
      "typeOf[code.api.util.dynamiccompiler.scala2types.Ob.Con[code.api.util.dynamiccompiler.scala2types.Q]] <:< typeOf[code.api.util.dynamiccompiler.scala2types.Ob.Con[code.api.util.dynamiccompiler.scala2types.R]]" -> "true",
      "typeOf[code.api.util.dynamiccompiler.scala2types.Ob.G[code.api.util.dynamiccompiler.scala2types.R]] <:< typeOf[code.api.util.dynamiccompiler.scala2types.Ob.G[code.api.util.dynamiccompiler.scala2types.Q]]" -> "false",
      "typeOf[Int] <:< typeOf[AnyVal]" -> "true",
      "typeOf[Int] <:< typeOf[Long]" -> "false",
      "typeOf[Null] <:< typeOf[String]" -> "true",
      "typeOf[Nothing] <:< typeOf[Int]" -> "true",
      "typeOf[List[Int]] <:< typeOf[List[_]]" -> "true",
      "typeOf[List[Int]] <:< typeOf[Iterable[Any]]" -> "true",
      "typeOf[code.api.util.dynamiccompiler.scala2types.Aliases.Al] == typeOf[List[Int]]" -> "false",
      "typeOf[code.api.util.dynamiccompiler.scala2types.R] <:< typeOf[code.api.util.dynamiccompiler.scala2types.Tr]" -> "true",
      "typeOf[String] <:< typeOf[java.io.Serializable]" -> "true",
      "typeOf[Null] <:< typeOf[Int]" -> "false",
      "typeOf[Some[Int]] <:< typeOf[Option[AnyVal]]" -> "true",
      "typeOf[Int => code.api.util.dynamiccompiler.scala2types.Q] <:< typeOf[Int => Any]" -> "true"))
    give(List(
      "typeOf[Array[Int]] <:< typeOf[Array[Any]]" -> "false",
      "typeOf[AnyRef] =:= typeOf[Object]" -> "true",
      "typeOf[String] <:< typeOf[AnyVal]" -> "false",
      "typeOf[List[String]] =:= typeOf[List[Int]]" -> "false",
      "typeOf[List[_]] =:= typeOf[List[_]]" -> "true",
      "typeOf[Map[String, Int]] <:< typeOf[Map[String, Any]]" -> "true",
      "typeOf[code.api.util.dynamiccompiler.scala2types.Out].typeSymbol.fullName" -> "code.api.util.dynamiccompiler.scala2types.Out",
      "typeOf[code.api.util.dynamiccompiler.scala2types.Aliases.Al].typeSymbol.name" -> "List",
      "typeOf[code.api.util.dynamiccompiler.scala2types.P].typeSymbol.fullName" -> "code.api.util.dynamiccompiler.scala2types.P",
      "typeOf[code.api.util.dynamiccompiler.scala2types.Aliases.Al].typeArgs" -> "List()",
      "typeOf[code.api.util.dynamiccompiler.scala2types.Aliases.Gen[Int]].typeArgs" -> "List(Int)",
      "typeOf[Int].typeSymbol" -> "class Int",
      "typeOf[code.api.util.dynamiccompiler.scala2types.Tr].typeSymbol" -> "trait Tr",
      "typeOf[Map[String, Int]].typeSymbol.fullName" -> "scala.collection.immutable.Map",
      "typeOf[Map[String, Int]].typeSymbol.name.toString" -> "Map",
      "typeOf[(Int, Int)].typeSymbol.name.decodedName" -> "Tuple2",
      "typeOf[List[Int]].typeSymbol == typeOf[List[String]].typeSymbol" -> "true",
      "typeOf[None.type].typeSymbol" -> "object None",
      "typeOf[code.api.util.dynamiccompiler.scala2types.Ob.type].typeSymbol.fullName" -> "code.api.util.dynamiccompiler.scala2types.Ob",
      "typeTag[List[Int]] == typeTag[List[Int]]" -> "true",
      "typeTag[Int]" -> "TypeTag[Int]",
      "typeTag[String]" -> "TypeTag[String]"))
    give(List(
      "weakTypeTag[code.api.util.dynamiccompiler.scala2types.P]" -> "TypeTag[code.api.util.dynamiccompiler.scala2types.P]",
      "typeOf[code.api.util.dynamiccompiler.scala2types.Aliases.Gen[Int]].typeSymbol" -> "trait Map",
      "typeOf[code.api.util.dynamiccompiler.scala2types.Aliases.Al].typeConstructor" -> "code.api.util.dynamiccompiler.scala2types.Aliases.Al",
      "typeOf[Option[code.api.util.dynamiccompiler.scala2types.Aliases.Al]].typeArgs.head" -> "code.api.util.dynamiccompiler.scala2types.Aliases.Al",
      "typeOf[List[_]].typeArgs" -> "List(Any)",
      "typeOf[String => Int].typeArgs" -> "List(String, Int)",
      "typeOf[code.api.util.dynamiccompiler.scala2types.Aliases.Gen[Int]] =:= typeOf[Map[String, Int]]" -> "true",
      "typeOf[code.api.util.dynamiccompiler.scala2types.Tr].typeSymbol.asClass.isTrait" -> "true",
      "typeOf[code.api.util.dynamiccompiler.scala2types.R].baseClasses" -> "List(class R, trait Tr, class Q, class Object, class Any)",
      "typeOf[code.api.util.dynamiccompiler.scala2types.R].baseType(typeOf[code.api.util.dynamiccompiler.scala2types.Q].typeSymbol)" -> "code.api.util.dynamiccompiler.scala2types.Q",
      "typeOf[List[Int]].baseType(typeOf[Iterable[_]].typeSymbol)" -> "Iterable[Int]",
      "typeOf[List[Int]].finalResultType" -> "List[Int]"))
    give(List(
      "typeOf[Map[String, _]]" -> "Map[String, _]",
      "typeOf[Option[List[_]]]" -> "Option[List[_]]",
      "typeOf[Either[_, Int]]" -> "Either[_, Int]",
      "typeOf[Map[String, _]].typeArgs" -> "List(String, Any)",
      "typeOf[Option[_]].typeSymbol" -> "class Option",
      "typeOf[Option[List[_]]].typeArgs" -> "List(List[_])",
      "typeOf[Option[_]].typeConstructor" -> "Option",
      "typeOf[scala.collection.Iterable[Int]]" -> "Iterable[Int]",
      "typeOf[scala.collection.immutable.Seq[Int]]" -> "Seq[Int]",
      "typeOf[scala.collection.IndexedSeq[Int]]" -> "scala.collection.IndexedSeq[Int]",
      "typeOf[scala.collection.immutable.Vector[Int]]" -> "scala.collection.immutable.Vector[Int]",
      "typeOf[scala.collection.immutable.Set[Int]]" -> "scala.collection.immutable.Set[Int]",
      "typeOf[scala.collection.mutable.StringBuilder]" -> "StringBuilder",
      "typeOf[scala.collection.Iterator[Int]]" -> "Iterator[Int]",
      "typeOf[IndexedSeq[Int]]" -> "IndexedSeq[Int]",
      "typeOf[Iterator[Int]]" -> "Iterator[Int]",
      "typeOf[scala.collection.immutable.IndexedSeq[Int]]" -> "IndexedSeq[Int]",
      "typeOf[scala.util.Either[Int, Int]]" -> "scala.util.Either[Int,Int]",
      "typeOf[scala.util.Left[Int, Int]]" -> "scala.util.Left[Int,Int]",
      "typeOf[Left[Int, Int]]" -> "Left[Int,Int]",
      "typeOf[java.lang.Exception]" -> "Exception",
      "typeOf[scala.Option[Int]]" -> "Option[Int]"))
    give(List(
      "typeOf[scala.Predef.Map[Int, Int]]" -> "Map[Int,Int]",
      "typeOf[java.lang.Object]" -> "Object",
      "typeOf[BigInt]" -> "BigInt",
      "typeOf[Ordering[Int]]" -> "Ordering[Int]",
      "typeOf[scala.math.Ordering[Int]]" -> "scala.math.Ordering[Int]",
      "typeOf[Numeric[Int]]" -> "Numeric[Int]",
      "typeOf[Class[_]]" -> "Class[_]",
      "typeOf[Class[String]]" -> "Class[String]",
      "typeOf[scala.collection.immutable.Iterable[Int]]" -> "scala.collection.immutable.Iterable[Int]",
      "typeOf[LazyList[Int]]" -> "LazyList[Int]",
      "typeOf[Integer]" -> "Integer",
      "typeOf[::[Int]]" -> "::[Int]",
      "typeOf[Right[Int, Int]]" -> "Right[Int,Int]",
      "typeOf[NumberFormatException]" -> "NumberFormatException",
      "typeOf[scala.collection.mutable.Seq[Int]]" -> "scala.collection.mutable.Seq[Int]",
      "typeOf[java.util.Map.Entry[String, String]]" -> "java.util.Map.Entry[String,String]",
      "typeOf[scala.concurrent.duration.Duration]" -> "scala.concurrent.duration.Duration",
      "typeOf[Equiv[Int]]" -> "Equiv[Int]",
      "typeOf[Map[String, Int]].dealias" -> "scala.collection.immutable.Map[String,Int]",
      "typeOf[Set[Int]].dealias" -> "scala.collection.immutable.Set[Int]",
      "typeOf[BigDecimal].dealias" -> "scala.math.BigDecimal",
      "typeOf[String].dealias" -> "String"))
    give(List(
      "typeOf[Seq[Int]].dealias" -> "Seq[Int]",
      "typeOf[AnyRef].dealias" -> "Object",
      "typeOf[Exception].dealias" -> "Exception",
      "typeOf[Either[Int, Int]].dealias" -> "scala.util.Either[Int,Int]",
      "typeOf[Vector[Int]].dealias" -> "scala.collection.immutable.Vector[Int]",
      "typeOf[Throwable].dealias" -> "Throwable",
      "typeOf[Iterable[Int]].dealias" -> "Iterable[Int]",
      "typeOf[Map[String, Int]].typeSymbol == typeOf[scala.collection.immutable.Map[_, _]].typeSymbol" -> "true",
      "typeOf[Map[String, Int]].typeArgs" -> "List(String, Int)",
      "typeOf[Map[String, Int]].typeConstructor" -> "Map",
      "typeOf[String].typeSymbol.fullName" -> "java.lang.String",
      "typeOf[AnyRef].typeSymbol.fullName" -> "java.lang.Object",
      "typeOf[Array[Int]].typeSymbol.fullName" -> "scala.Array",
      "typeOf[Int].typeSymbol.fullName" -> "scala.Int",
      "typeOf[String => Int].typeSymbol.fullName" -> "scala.Function1",
      "typeOf[String].typeSymbol" -> "class String",
      "typeOf[Option[Int]].typeSymbol.asType.name" -> "Option",
      "typeOf[Option[Int]].typeSymbol.isAbstract" -> "true",
      "typeOf[java.util.List[Int]].typeSymbol" -> "trait List",
      "typeOf[Some[Int]].baseClasses.head" -> "class Some",
      "typeOf[List[Int]].baseType(typeOf[Seq[_]].typeSymbol)" -> "Seq[Int]",
      "typeOf[List[Int]].baseType(typeOf[Map[_, _]].typeSymbol)" -> "<notype>"))
    give(List(
      "typeTag[Map[String, Int]]" -> "TypeTag[Map[String,Int]]",
      "typeTag[List[Int]].tpe.typeArgs.head" -> "Int",
      "typeOf[Option[Int]] <:< typeOf[Option[_]]" -> "true",
      "typeOf[Some[Int]] <:< typeOf[Option[_]]" -> "true",
      "typeOf[Map[String, Int]] <:< typeOf[Map[_, _]]" -> "true",
      "typeOf[code.api.util.dynamiccompiler.scala2types.X1[Int]] <:< typeOf[code.api.util.dynamiccompiler.scala2types.X1[_]]" -> "true",
      "typeOf[code.api.util.dynamiccompiler.scala2types.X1[_]] <:< typeOf[code.api.util.dynamiccompiler.scala2types.X1[Int]]" -> "false",
      "typeOf[java.util.ArrayList[String]] <:< typeOf[java.util.List[String]]" -> "true",
      "typeOf[String] <:< typeOf[CharSequence]" -> "true",
      "typeOf[String] <:< typeOf[Comparable[String]]" -> "true",
      "typeOf[Any] <:< typeOf[AnyRef]" -> "false",
      "typeOf[Unit] <:< typeOf[AnyVal]" -> "true",
      "typeOf[Int] <:< typeOf[AnyRef]" -> "false",
      "typeOf[Option[_]] <:< typeOf[Option[Any]]" -> "true",
      "typeOf[List[Int]] <:< typeOf[PartialFunction[Int, Int]]" -> "true",
      "typeOf[List[Int]] <:< typeOf[Int => Any]" -> "true",
      "typeTag[List[Int]].hashCode == typeTag[List[Int]].hashCode" -> "true",
      "typeTag[Option[_]]" -> "TypeTag[Option[_]]",
      "typeOf[List[Int]].toString == \"List[Int]\"" -> "true",
      "typeOf[(Int, String)].typeArgs" -> "List(Int, String)"))
  }

  // `T` is not solved yet where the call is an argument of another one.
  it should "be made for the type that the value of an argument has" in {
    val code = "import scala.reflect.runtime.universe._\n" +
      "def name[T: TypeTag](x: T): String = typeOf[T].toString\n" +
      "def symbol[T](x: T)(implicit t: TypeTag[T]): String = t.tpe.typeSymbol.name.toString\n" +
      "def pair[A: TypeTag, B: TypeTag](a: A, b: B): String = typeOf[A] + \"-\" + typeOf[B]\n" +
      "def weak[T: WeakTypeTag](x: T): String = weakTypeOf[T].toString\n" +
      "def same[T: TypeTag](x: T): T = x\n" +
      "def caller[T: TypeTag](x: T): String = name(\"a\") + name(x) + name(List(x))\n" +
      "val text: Any = name(\"a\")\n"
    def gives(value: String, expected: String) =
      withClue(value)(DotcScalaCompiler.compile(code + value) shouldBe Right(expected))
    gives("name(List(1)) + name(\"a\") + name((1, 2.5)) + name(Map(1 -> \"b\"))",
      "List[Int]String(Int, Double)scala.collection.immutable.Map[Int,String]")
    gives("symbol(Seq(1)) + symbol(Some(2)) + symbol(\"a\")", "SeqSomeString")
    gives("\"\" + pair(1, \"a\") + weak(2L) + weak(Option(1))", "Int-StringLongOption[Int]")
    gives("List(name(1), name(\"a\"), name(true)).mkString(\",\") + text", "Int,String,BooleanString")
    gives("String.valueOf(name(2.5)) + List(1, 2).map(i => name(i)).mkString + same(3)", "DoubleIntInt3")
    gives("\"\" + caller(1) + caller(\"x\")", "StringIntList[Int]StringStringList[String]")
    gives("println(name(1)); (name(Nil), name(None), name(null)).toString", "(scala.collection.immutable.Nil.type,None.type,Null)")
  }

  private def refusal(code: String): String =
    DotcScalaCompiler.compile("import scala.reflect.runtime.universe._\n" + code) match {
      case Left(failure) => failure.toString
      case Right(value) => fail(s"$code gave $value")
    }

  // Scala 2 had no TypeTag for these either.
  it should "be missing for a class of a method and for a type parameter without a tag" in {
    List("def f[T] = typeOf[T].toString\nf[Int]", "def f[T] = typeOf[List[T]].toString\nf[Int]")
      .foreach(code => withClue(code)(refusal(code) should include("TypeTag")))
  }

  "What scala-reflect had beyond that" should "be refused with a message that says what is left" in {
    List("typeOf[Int].decls.toString", "typeOf[Int].members.size", "runtimeMirror(getClass.getClassLoader).toString",
      "typeOf[List[Int]] match { case TypeRef(_, _, args) => args.toString }")
      .foreach(code => withClue(code)(refusal(code) should include("only TypeTag, typeOf and the name")))
  }

  "scala.reflect.runtime" should "be found however the code names it, and left alone in a text" in {
    def gives(code: String, expected: String) = withClue(code)(DotcScalaCompiler.compile(code) shouldBe Right(expected))
    gives("import scala.reflect.runtime.universe\nuniverse.typeOf[List[Int]].toString", "List[Int]")
    gives("import scala.reflect.runtime.{universe => ru}\ndef f[T](x: T)(implicit t: ru.TypeTag[T]) = t.tpe.toString\nf(List(1))",
      "List[Int]")
    gives("import scala.reflect.runtime._\nuniverse.typeOf[Int].toString", "Int")
    gives("import reflect.runtime.universe._\ntypeOf[Int].toString", "Int")
    gives("scala.reflect.runtime.universe.typeOf[Int].toString", "Int")
    gives("import scala.reflect.runtime.universe._\nval text = \"scala.reflect.runtime.\"\ntext + typeOf[Int] + classOf[String].getName",
      "scala.reflect.runtime.Intjava.lang.String")
    gives("import scala.reflect.runtime.universe.{TypeTag, typeOf}\ndef kind[T: TypeTag]: String = typeOf[T] match {\n" +
      "  case t if t =:= typeOf[String] => \"text\"\n  case t if t <:< typeOf[Option[_]] => \"option of \" + t.typeArgs.head\n" +
      "  case t => t.typeSymbol.name.toString\n}\nkind[String] + kind[Option[Int]] + kind[BigDecimal]",
      "textoption of IntBigDecimal")
  }

  it should "be what the code itself defines where that has the same name" in {
    DotcScalaCompiler.compile("object reflect { object runtime { val x = 4 } }\nreflect.runtime.x") shouldBe Right(4)
    DotcScalaCompiler.compile("object reflect { object runtime { val x = 4 } }\n" +
      "reflect.runtime.x + scala.reflect.runtime.universe.typeOf[Int].toString") shouldBe Right("4Int")
  }
}

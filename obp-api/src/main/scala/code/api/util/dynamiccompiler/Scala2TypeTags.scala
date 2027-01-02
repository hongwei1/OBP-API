package code.api.util.dynamiccompiler

import dotty.tools.dotc.ast.tpd
import dotty.tools.dotc.ast.tpd.TreeOps
import dotty.tools.dotc.core.Constants.Constant
import dotty.tools.dotc.core.Contexts.{Context, ctx}
import dotty.tools.dotc.core.Flags
import dotty.tools.dotc.core.Names.termName
import dotty.tools.dotc.core.Symbols.{NoSymbol, Symbol, defn, requiredClass, requiredModule}
import dotty.tools.dotc.core.Types.{AndType, AnnotatedType, AppliedType, ConstantType, ExprType, HKTypeLambda, OrType, RefinedType, SingletonType, TermRef, Type, TypeBounds}
import dotty.tools.dotc.util.Spans.Span

import scala.collection.mutable
import scala.reflect.NameTransformer

/**
 * Makes the `TypeTag` that stored code written for Scala 2 asks for, as the Scala 2 compiler did.
 *
 * The type is written as the rows of a table, one for each type that it refers to, which `Scala2Type.read` reads
 * when the code runs. It is made in the typer and not by a macro, because a macro is not told of an alias, and
 * Scala 2 printed the `BigDecimal` of the package `scala` as `BigDecimal` and not as `scala.math.BigDecimal`.
 */
private[dynamiccompiler] object Scala2TypeTags {

  private val Package = "code.api.util.dynamiccompiler.scala2reflect."
  // What Scala 2 named without its package, wherever it is.
  private val shortNames = Set("scala.collection.immutable.List", "scala.collection.immutable.Seq",
    "scala.collection.immutable.IndexedSeq", "scala.collection.Iterable", "scala.collection.Iterator",
    "scala.collection.mutable.StringBuilder")
  private val silentOwners = Set("scala", "scala.Predef", "java.lang", "")
  // Scala 3 gives these to Any and to tuples, and Scala 2 did not have them.
  private val onlyInScala3 = Set("scala.Matchable", "scala.*:", "scala.NonEmptyTuple", "scala.Tuple")
  // A class can extend itself with ever larger arguments. None of OBP or the library comes near this.
  private val MostRows = 5000
  // A constant of a class file has less than 64 KB.
  private val PartLength = 10000

  /** Whether the code that is compiled names what stands in for scala-reflect. */
  def areUsed(using Context): Boolean = ctx.compilationUnit.source.content.containsSlice(Package.init)

  /** Whether `formal` is a `TypeTag` or a `WeakTypeTag`. */
  def isWanted(formal: Type)(using Context): Boolean = {
    val name = formal.dealias.typeSymbol.fullName.toString
    name.startsWith(Package) && name.endsWith("TypeTag")
  }

  /**
   * The tag that `formal` asks for, or none where Scala 2 had none, as for a class that is defined in a method.
   *
   * @param tagOf what the code has in scope for the type parameter that a type mentions
   */
  def make(formal: Type, span: Span)(tagOf: Type => Option[tpd.Tree])(using Context): Option[tpd.Tree] =
    formal.dealias.argInfos match {
      case List(tpe) =>
        val isWeak = formal.dealias.typeSymbol == requiredClass(Package + "Scala2WeakTypeTag")
        val description = new Description(isWeak, tagOf)
        Option.when(description.of(tpe)) {
          val parts = description.rows.mkString("\n").grouped(PartLength).map(part => tpd.Literal(Constant(part))).toList
          val anyTag = requiredClass(Package + "Scala2WeakTypeTag").typeRef.appliedTo(TypeBounds.empty)
          tpd.ref(requiredModule(Package + "Scala2TypeTag")).select(termName("of")).appliedToType(tpe)
            .appliedTo(tpd.JavaSeqLiteral(parts, tpd.TypeTree(defn.StringType)),
              tpd.JavaSeqLiteral(description.tags.toList, tpd.TypeTree(anyTag)))
            .withSpan(span)
        }
      case _ => None
    }

  private final class Description(isWeak: Boolean, tagOf: Type => Option[tpd.Tree])(using Context) {
    private val numbers = mutable.Map[String, Int]()
    val rows = mutable.ArrayBuffer[String]()
    val tags = mutable.ArrayBuffer[tpd.Tree]()
    private var isKnown = true

    /** Writes the type and every type that it refers to, and says whether it could. */
    def of(tpe: Type): Boolean = {
      val own = withoutAnnotations(tpe)
      // A type parameter by itself has no tag but the one that the code has, which is not asked for here.
      if (isClassOrAlias(own)) numberOf(own, isArgument = false) else isKnown = false
      isKnown
    }

    private def refused: List[String] = { isKnown = false; Nil }

    private def constructorOf(tpe: Type): Symbol = tpe match {
      case AppliedType(constructor, _) => constructor.typeSymbol
      case _ => tpe.typeSymbol
    }

    private def isClassOrAlias(tpe: Type): Boolean = tpe match {
      case _: SingletonType => true
      case _ => constructorOf(tpe).isClass || constructorOf(tpe).isAliasType
    }

    // `scala.package$.List` and `pk.Ob$.In` as the source names them.
    private def sourceName(symbol: Symbol): String = symbol.fullName.toString.split('.').toList.map(_.stripSuffix("$"))
      .filterNot(part => part == "package" || part == "<empty>" || part == "_root_")
      .map(part => NameTransformer.encode(part)).mkString(".")

    private def shownAs(symbol: Symbol): String = {
      val name = sourceName(symbol)
      val (owner, own) = name.splitAt(name.lastIndexOf('.') + 1)
      if (silentOwners(owner.stripSuffix(".")) || shortNames(name) || !symbol.isStatic) NameTransformer.decode(own)
      else NameTransformer.decode(name)
    }

    // The library writes annotations into its base types, one more at every step from base type to base type. The
    // base types of `Map[_, _]` have a `Nothing & Any`, which is a Nothing.
    private def withoutAnnotations(tpe: Type): Type = tpe.stripTypeVar match {
      case AndType(left, right) if left <:< right => withoutAnnotations(left)
      case AndType(left, right) if right <:< left => withoutAnnotations(right)
      case AnnotatedType(underlying, _) => withoutAnnotations(underlying)
      case AppliedType(constructor, args) => AppliedType(constructor.stripTypeVar, args.map(withoutAnnotations))
      case TypeBounds(low, high) => TypeBounds(withoutAnnotations(low), withoutAnnotations(high))
      case other => other
    }

    // Tells types apart. An alias is not its target, and neither are two types of one name.
    private def keyOf(tpe: Type): String = tpe match {
      case AppliedType(constructor, args) => args.map(keyOf).mkString(keyOf(constructor) + "[", ",", "]")
      case TypeBounds(low, high) => s"_ >: ${keyOf(low)} <: ${keyOf(high)}"
      case single: TermRef => single.symbol.showFullName + ".type"
      case _ if tpe.typeSymbol.exists && !tpe.isInstanceOf[HKTypeLambda] => s"${tpe.typeSymbol.fullName}#${tpe.typeSymbol.id}"
      case other => other.show
    }

    private def numberOf(written: Type, isArgument: Boolean): Int = {
      val tpe = withoutAnnotations(written)
      val key = s"$isArgument ${keyOf(tpe)}"
      numbers.getOrElse(key, {
        val number = rows.length
        if (number >= MostRows) isKnown = false
        else {
          numbers(key) = number
          rows += ""
          if (isKnown) rows(number) = rowOf(tpe, isArgument).mkString("\t")
        }
        number
      })
    }

    private def all(types: List[Type]): String = types.map(numberOf(_, isArgument = true)).mkString(",")

    private def rowOf(tpe: Type, isArgument: Boolean): List[String] = tpe match {
      case TypeBounds(low, high) =>
        List("wildcard", numberOf(low, isArgument = false).toString, numberOf(high, isArgument = false).toString)
      case _: HKTypeLambda => if (isArgument) List("constructor", tpe.show) else refused
      case _: ConstantType | _: RefinedType | _: OrType | _: AndType | _: ExprType => refused
      case single: SingletonType =>
        val module = objectOf(single)
        if (module.exists) classRow(module.typeRef, shownAs(single.termSymbol) + ".type") else refused
      case _ =>
        val symbol = constructorOf(tpe)
        if (symbol.isAliasType) targetOf(tpe) match {
          case _: HKTypeLambda => if (isArgument) List("constructor", sourceName(symbol)) else refused
          case target => List("alias", shownAs(symbol), sourceName(symbol), all(tpe.argInfos), numberOf(target, isArgument).toString)
        }
        else if (symbol.isClass) {
          // The arguments of a base type may be types that take arguments themselves.
          if (tpe.argInfos.sizeCompare(symbol.typeParams) != 0)
            if (isArgument) List("constructor", sourceName(symbol)) else refused
          else if (isWeak || symbol.isStatic) classRow(tpe, shownAs(symbol))
          else refused
        }
        else tagOf(tpe) match {
          case Some(tag) =>
            tags += tag
            List("parameter", (tags.length - 1).toString)
          case None => refused
        }
    }

    // `dealias` leaves an alias as it is where its arguments are wildcards, as in `Map[_, _]`.
    private def targetOf(tpe: Type): Type = tpe match {
      case AppliedType(constructor, args) => constructor.dealias match {
        case lambda: HKTypeLambda => lambda.instantiate(args)
        case target => AppliedType(target, args)
      }
      case _ => tpe.dealias
    }

    // `Nil` in the package `scala` is a `val` for the object.
    private def objectOf(single: Type): Symbol = single match {
      case ref: TermRef if ref.symbol.is(Flags.Module) => ref.symbol.moduleClass
      case ref: TermRef => ref.info.widenExpr match {
        case next: TermRef => objectOf(next)
        case _ => NoSymbol
      }
      case _ => NoSymbol
    }

    private def classRow(tpe: Type, shown: String): List[String] = {
      val symbol = constructorOf(tpe)
      val kind = if (symbol.is(Flags.Module)) "object" else if (symbol.is(Flags.Trait)) "trait" else "class"
      val flags = (if (symbol.is(Flags.Case) && kind == "class") "c" else "") +
        (if (symbol.isOneOf(Flags.Abstract | Flags.Trait)) "a" else "") +
        (if (tpe.derivesFrom(defn.AnyValClass)) "v" else "")
      val bases = tpe.baseClasses.filterNot(base => onlyInScala3(base.fullName.toString))
        .map(base => if (base == symbol) tpe else tpe.baseType(base))
      List("class", shown, sourceName(symbol), kind, flags, all(tpe.argInfos),
        symbol.typeParams.map(_.paramVarianceSign).mkString(","),
        bases.map(numberOf(_, isArgument = false)).mkString(","))
    }
  }
}

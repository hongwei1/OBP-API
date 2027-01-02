package code.api.util.dynamiccompiler.scala2reflect

import scala.reflect.NameTransformer

/** A name. As on Scala 2 it is not a String: `name.toString` is one. */
final case class Scala2Name(encoded: String) {
  def decodedName: Scala2Name = Scala2Name(NameTransformer.decode(encoded))
  def encodedName: Scala2Name = this
  override def toString: String = encoded
}

/** A class, a trait or an object. Two of them are the same if their full names and kinds are. */
final case class Scala2Symbol(fullName: String, kind: String)(val isCaseClass: Boolean, val isAbstract: Boolean) {
  def name: Scala2Name = Scala2Name(fullName.substring(fullName.lastIndexOf('.') + 1))
  def isClass: Boolean = true
  def isType: Boolean = true
  def isTrait: Boolean = kind == "trait"
  def isModuleClass: Boolean = kind == "object"
  def asClass: Scala2Symbol = this
  def asType: Scala2Symbol = this
  override def toString: String = s"$kind ${name.decodedName}"
}

/** A type as Scala 2 described it: how it is written, and how it relates to others. */
sealed abstract class Scala2Type {
  import Scala2Type._

  def dealias: Scala2Type = this
  def typeSymbol: Scala2Symbol
  def typeArgs: List[Scala2Type] = Nil
  def typeConstructor: Scala2Type = this
  def baseClasses: List[Scala2Symbol] = Nil
  def finalResultType: Scala2Type = this
  /** This type as the class or trait that is asked for, such as `Seq[Int]` for a `List[Int]`. */
  def baseType(symbol: Scala2Symbol): Scala2Type = NoType

  def <:<(other: Scala2Type): Boolean = isSubtype(dealias, other.dealias)
  def =:=(other: Scala2Type): Boolean = (this <:< other) && (other <:< this)
}

object Scala2Type {

  object NoType extends Scala2Type {
    def typeSymbol: Scala2Symbol = throw new NoSuchElementException("<notype> has no symbol")
    override def <:<(other: Scala2Type): Boolean = false
    override def toString: String = "<notype>"
  }

  /** A class with its type arguments. `variances` has 1, 0 or -1 for each of them. */
  private[scala2reflect] final class OfClass(val shown: String, val typeSymbol: Scala2Symbol, val args: List[Scala2Type],
      val variances: List[Int], val isValue: Boolean, baseTypes: => List[Scala2Type]) extends Scala2Type {
    lazy val bases: List[OfClass] = baseTypes.collect { case base: OfClass => base }
    override def typeArgs: List[Scala2Type] = args.map { case wildcard: Wildcard => wildcard.high case arg => arg }
    override def typeConstructor: Scala2Type =
      if (args.isEmpty) this else new OfClass(shown, typeSymbol, Nil, Nil, isValue, Nil)
    override def baseClasses: List[Scala2Symbol] = bases.map(_.typeSymbol)
    override def baseType(symbol: Scala2Symbol): Scala2Type = bases.find(_.typeSymbol == symbol).getOrElse(NoType)
    override def equals(other: Any): Boolean = other match {
      case that: OfClass => typeSymbol == that.typeSymbol && args == that.args
      case _ => false
    }
    override def hashCode: Int = (typeSymbol, args).hashCode
    override def toString: String = (typeSymbol.fullName, args) match {
      case (FunctionName(), _ :+ _) =>
        val parameters = args.init match {
          case List(one) => if (isFunctionOrTuple(one)) s"($one)" else one.toString
          case several => several.mkString("(", ", ", ")")
        }
        s"$parameters => ${if (isFunction(args.last)) s"(${args.last})" else args.last.toString}"
      case (TupleName(), List(one)) => s"($one,)"
      case (TupleName(), _ :: _) => args.mkString("(", ", ", ")")
      case _ => applied(shown, args)
    }
  }

  /** An alias, such as `List` in the package `scala`. It prints as it is named, and stands for its target. */
  private[scala2reflect] final class Alias(shown: String, fullName: String, args: List[Scala2Type],
      target: => Scala2Type) extends Scala2Type {
    override lazy val dealias: Scala2Type = target.dealias
    def typeSymbol: Scala2Symbol = dealias.typeSymbol
    override def typeArgs: List[Scala2Type] = args.map { case wildcard: Wildcard => wildcard.high case arg => arg }
    override def typeConstructor: Scala2Type = if (args.isEmpty) this else new Alias(shown, fullName, Nil, target)
    override def baseClasses: List[Scala2Symbol] = dealias.baseClasses
    override def baseType(symbol: Scala2Symbol): Scala2Type = dealias.baseType(symbol)
    private def key = (fullName, args)
    override def equals(other: Any): Boolean = other match {
      case that: Alias => key == that.key
      case _ => false
    }
    override def hashCode: Int = key.hashCode
    override def toString: String = applied(shown, args)
  }

  /** `_ >: low <: high` as a type argument. */
  private[scala2reflect] final case class Wildcard(low: Scala2Type, high: Scala2Type) extends Scala2Type {
    def typeSymbol: Scala2Symbol = high.typeSymbol
    override def toString: String = "_" + (if (isNamed(low, "scala.Nothing")) "" else s" >: $low") +
      (if (isNamed(high, "scala.Any")) "" else s" <: $high")
  }

  /** A type that takes arguments and has none, as the `List` in `SeqOps[Int, List, List[Int]]`. */
  private[scala2reflect] final case class Constructor(shown: String) extends Scala2Type {
    def typeSymbol: Scala2Symbol = throw new NoSuchElementException(s"$shown is not a class with its arguments")
    override def toString: String = shown
  }

  private val FunctionName = "scala\\.Function\\d+".r
  private val TupleName = "scala\\.Tuple\\d+".r

  private def isNamed(tpe: Scala2Type, name: String): Boolean = tpe.dealias match {
    case of: OfClass => of.typeSymbol.fullName == name
    case _ => false
  }
  private def isFunction(tpe: Scala2Type): Boolean = tpe match {
    case of: OfClass => FunctionName.matches(of.typeSymbol.fullName)
    case _ => false
  }
  private def isFunctionOrTuple(tpe: Scala2Type): Boolean = isFunction(tpe) || (tpe match {
    case of: OfClass => TupleName.matches(of.typeSymbol.fullName)
    case _ => false
  })
  private def applied(shown: String, args: List[Scala2Type]): String =
    if (args.isEmpty) shown
    else args.mkString(s"$shown[", if (args.exists(_.isInstanceOf[Wildcard])) ", " else ",", "]")

  private def isSubtype(left: Scala2Type, right: Scala2Type): Boolean = (left, right) match {
    case (a: OfClass, b: OfClass) =>
      def isReference = !a.isValue && a.typeSymbol.fullName != "scala.Any"
      (a.typeSymbol.fullName, b.typeSymbol.fullName) match {
        case (_, "scala.Any") | ("scala.Nothing", _) => true
        case (_, "java.lang.Object") => isReference
        case ("scala.Null", "scala.Nothing") => false
        case ("scala.Null", _) if a.typeSymbol != b.typeSymbol => !b.isValue
        case _ => a.bases.find(_.typeSymbol == b.typeSymbol).exists { base =>
          base.args.lazyZip(b.args).lazyZip(b.variances).forall(fits)
        }
      }
    case _ => left == right
  }

  private def fits(arg: Scala2Type, wanted: Scala2Type, variance: Int): Boolean = (arg, wanted) match {
    case (Wildcard(low, high), Wildcard(wantedLow, wantedHigh)) => wantedLow <:< low && high <:< wantedHigh
    case (_, Wildcard(low, high)) => low <:< arg && arg <:< high
    case (Wildcard(low, high), _) =>
      if (variance > 0) high <:< wanted else if (variance < 0) wanted <:< low else false
    case _ => if (variance > 0) arg <:< wanted else if (variance < 0) wanted <:< arg else arg =:= wanted
  }

  /** Reads what `Scala2TypeTag.describe` wrote. `tags` are those of the type parameters that the type mentions. */
  private[scala2reflect] def read(table: String, tags: List[Scala2Type]): Scala2Type = {
    val rows = table.split("\n", -1).map(_.split("\t", -1))
    // Rows name each other in any order, so each type is made when it is first asked for.
    val made = new Array[Scala2Type](rows.length)
    def all(numbers: String): List[Scala2Type] =
      if (numbers.isEmpty) Nil else numbers.split(",").toList.map(number => at(number.toInt))
    def at(number: Int): Scala2Type = {
      if (made(number) == null) made(number) = asType(rows(number))
      made(number)
    }
    def asType(row: Array[String]): Scala2Type = row match {
      case Array("class", shown, fullName, kind, flags, args, variances, bases) =>
        new OfClass(shown, Scala2Symbol(fullName, kind)(flags.contains('c'), flags.contains('a')), all(args),
          if (variances.isEmpty) Nil else variances.split(",").toList.map(_.toInt), flags.contains('v'), all(bases))
      case Array("alias", shown, fullName, args, target) => new Alias(shown, fullName, all(args), at(target.toInt))
      case Array("wildcard", low, high) => Wildcard(at(low.toInt), at(high.toInt))
      case Array("constructor", shown) => Constructor(shown)
      case Array("parameter", number) => tags(number.toInt)
    }
    at(0)
  }
}

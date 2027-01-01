package code.api.util.dynamiccompiler

import dotty.tools.dotc.{Compiler, Run}
import dotty.tools.dotc.ast.{tpd, untpd}
import dotty.tools.dotc.ast.tpd.TreeOps
import dotty.tools.dotc.core.Constants.Constant
import dotty.tools.dotc.core.Contexts.{Context, ctx, inContext}
import dotty.tools.dotc.core.Names.termName
import dotty.tools.dotc.core.Symbols.{Symbol, defn}
import dotty.tools.dotc.core.Types.{MethodType, PolyType, ProtoType, Type, TypeParamRef}
import dotty.tools.dotc.typer.Typer
import dotty.tools.dotc.util.Property

private[dynamiccompiler] object Scala2NumbersTyper {
  // Marks an `if` that stands as a statement, whose value nothing reads.
  private val Statement = new Property.StickyKey[Unit]
}

/**
 * A typer that types stored code as Scala 2 did where Scala 3 would give another result without a message.
 *
 * It gives numbers of different types the largest of those types, where no type is expected, as
 * Scala 2 did: `if (c) n else 2.5` with `n: Int` is a `Double`, and so are the elements of `List(n, 2.5)`.
 * Scala 3 does this for Int literals only, so such code is refused, or a `1.0` becomes `1` without a
 * message.
 *
 * The compiler calls `harmonize` for the branches of an `if`, a `match` or a `try` and for repeated
 * arguments, and only when no type is expected.
 *
 * So do the arguments that a method takes as one type of its own: in `f(n, 2.5)`, with
 * `def f[T](a: T, b: T)` or `def f[T](a: T*)`, `T` is a `Double`. The compiler does not call `harmonize` for
 * these unless `T` is part of the result type.
 *
 * It also gives an `if` without `else` the value of its branch where that value is used: `val r = if (c) n`
 * is `n` when `c` holds, and Scala 3 makes it `()`.
 */
private[dynamiccompiler] class Scala2NumbersTyper(nestingLevel: Int) extends Typer(nestingLevel) {

  // The typer of an inner scope has to be one of these too.
  override def newLikeThis(nestingLevel: Int): Typer = new Scala2NumbersTyper(nestingLevel)

  override def typedStats(stats: List[untpd.Tree], exprOwner: Symbol)(using Context): (List[tpd.Tree], Context) = {
    stats.foreach {
      case statement: untpd.If if statement.getAttachment(Scala2NumbersTyper.Statement).isEmpty =>
        statement.putAttachment(Scala2NumbersTyper.Statement, ())
      case _ =>
    }
    super.typedStats(stats, exprOwner)
  }

  override def typedIf(tree: untpd.If, pt: Type)(using Context): tpd.Tree = {
    val valueUsed = lacksElse(tree) && !tree.isInline && !pt.isRef(defn.UnitClass) &&
      tree.getAttachment(Scala2NumbersTyper.Statement).isEmpty
    super.typedIf(if (valueUsed) withElse(tree) else tree, pt)
  }

  // As the compiler asks it: where the last `else` of a chain is missing, it types every branch as a Unit.
  private def lacksElse(tree: untpd.If): Boolean = tree.elsep match {
    case next: untpd.If => lacksElse(next)
    case elsePart => elsePart.isEmpty
  }

  private def withElse(tree: untpd.If)(using Context): untpd.If = {
    val elsePart = tree.elsep match {
      case next: untpd.If => withElse(next)
      case _ => untpd.Literal(Constant(())).withSpan(tree.span.endPos)
    }
    untpd.cpy.If(tree)(tree.cond, tree.thenp, elsePart)
  }

  // The class a value of all of these can be given as, or none where one of them is not a number.
  private def largestNumber(values: List[tpd.Tree])(using Context): Option[Symbol] = {
    // From the smallest to the largest. A value of one can be given as any later one, except that a Char is
    // neither a Byte nor a Short.
    val order: List[Symbol] = List(defn.ByteClass, defn.ShortClass, defn.CharClass, defn.IntClass, defn.LongClass,
      defn.FloatClass, defn.DoubleClass)
    // A branch that throws has no number to change.
    val classes = values.filterNot(value => value.tpe.widen.isRef(defn.NothingClass)).map(_.tpe.widen.classSymbol).distinct
    if (classes.sizeIs < 2 || !classes.forall(order.contains)) None
    else {
      val largest = classes.maxBy(order.indexOf)
      // A Byte or a Short with a Char has no largest type among them, and Scala 2 took Int.
      Some(if (largest == defn.CharClass) defn.IntClass else largest)
    }
  }

  private def toNumber(value: tpd.Tree, number: Symbol)(using Context): tpd.Tree = value match {
    case caseDef: tpd.CaseDef @unchecked => tpd.cpy.CaseDef(caseDef)(body = toNumber(caseDef.body, number))
    case _ =>
      val tpe = value.tpe.widen
      if (tpe.classSymbol == number || tpe.isRef(defn.NothingClass)) value
      else value.select(termName("to" + number.name.toString))
  }

  override def typedApply(tree: untpd.Apply, pt: Type)(using Context): tpd.Tree = {
    val typed = super.typedApply(tree, pt)
    tree.fun match {
      // Where the types are written, as in `f[Any](n, 2.5)`, they stay.
      case _: untpd.TypeApply => typed
      case _ if ctx.isAfterTyper => typed
      case _ => widenArguments(typed, pt)
    }
  }

  // Gives the arguments that share a type parameter of the method the largest of their number types, and the
  // type parameter that type.
  private def widenArguments(typed: tpd.Tree, pt: Type)(using Context): tpd.Tree = typed match {
    case apply @ tpd.Apply(tpd.TypeApply(fun, targs), args) =>
      fun.tpe.widen match {
        case poly: PolyType => poly.resultType match {
          case method: MethodType if method.paramInfos.sizeCompare(args) == 0 =>
            // The number of the type parameter that an argument is taken as, if it is taken as one.
            val takenAs: List[Option[Int]] = method.paramInfos.map { formal =>
              val value = if (formal.isRepeatedParam) formal.argInfos.head else formal.widenExpr
              value match {
                case ref: TypeParamRef if ref.binder eq poly => Some(ref.paramNum)
                case _ => None
              }
            }
            def valuesOf(arg: tpd.Tree, formal: Type): List[tpd.Tree] = arg match {
              case tpd.Typed(sequence: tpd.SeqLiteral, _) if formal.isRepeatedParam => sequence.elems
              case _ if formal.isRepeatedParam => Nil
              case value => List(value)
            }
            val numbers: Map[Int, Symbol] = takenAs.flatten.distinct.flatMap { parameter =>
              val values = args.lazyZip(method.paramInfos).lazyZip(takenAs).toList.flatMap {
                case (arg, formal, Some(`parameter`)) => valuesOf(arg, formal)
                case _ => Nil
              }
              largestNumber(values).filter(number => poly.paramInfos(parameter).contains(number.typeRef))
                .map(parameter -> _)
            }.toMap

            if (numbers.isEmpty) apply
            else {
              val newArgs = args.lazyZip(method.paramInfos).lazyZip(takenAs).toList.map { (arg, formal, parameter) =>
                parameter.flatMap(numbers.get) match {
                  case None => arg
                  case Some(number) => arg match {
                    case tpd.Typed(sequence: tpd.SeqLiteral, _) if formal.isRepeatedParam =>
                      val elements = sequence.elems.map(toNumber(_, number))
                      val literal = tpd.SeqLiteral(elements, tpd.TypeTree(number.typeRef)).withSpan(sequence.span)
                      tpd.Typed(literal, tpd.TypeTree(defn.RepeatedParamType.appliedTo(number.typeRef))).withSpan(arg.span)
                    case _ if formal.isRepeatedParam => arg
                    case value => toNumber(value, number)
                  }
                }
              }
              val newTargs = targs.zipWithIndex.map { (targ, i) =>
                numbers.get(i).fold(targ)(number => tpd.TypeTree(number.typeRef).withSpan(targ.span))
              }
              val widened = (fun match {
                // The type that `new` makes carries the type parameters too.
                case tpd.Select(made: tpd.New, _) =>
                  val classType = made.tpt.tpe.typeConstructor.appliedTo(newTargs.map(_.tpe))
                  tpd.New(classType, fun.symbol.asTerm, newArgs)
                case method => tpd.Apply(method.appliedToTypeTrees(newTargs), newArgs)
              }).withSpan(apply.span)
              // Not where the expected type has already said what the type parameter is, as `Box[Any]` does.
              val fits = pt.isInstanceOf[ProtoType] ||
                inContext(ctx.fresh.setExploreTyperState())(widened.tpe.widen <:< pt)
              if (fits) widened else apply
            }
          case _ => apply
        }
        case _ => apply
      }
    case _ => typed
  }

  override def harmonize(trees: List[tpd.Tree])(using Context): List[tpd.Tree] =
    largestNumber(trees) match {
      case Some(number) if !ctx.isAfterTyper => trees.map(toNumber(_, number))
      case _ => super.harmonize(trees)
    }
}

/** A compiler that types with `Scala2NumbersTyper`. */
private[dynamiccompiler] class Scala2NumbersCompiler extends Compiler {

  override def newRun(using Context): Run = {
    reset()
    new Run(this, ctx) {
      override def rootContext(using Context): Context =
        super.rootContext.fresh.setTyper(new Scala2NumbersTyper(0))
    }
  }
}

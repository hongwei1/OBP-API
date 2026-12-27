package code.api.util.dynamiccompiler

import dotty.tools.dotc.{Compiler, Run}
import dotty.tools.dotc.ast.{tpd, untpd}
import dotty.tools.dotc.ast.tpd.TreeOps
import dotty.tools.dotc.core.Constants.Constant
import dotty.tools.dotc.core.Contexts.{Context, ctx}
import dotty.tools.dotc.core.Names.termName
import dotty.tools.dotc.core.Symbols.{Symbol, defn}
import dotty.tools.dotc.core.Types.Type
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

  override def harmonize(trees: List[tpd.Tree])(using Context): List[tpd.Tree] = {
    // From the smallest to the largest. A value of one can be given as any later one, except that a Char is
    // neither a Byte nor a Short.
    val order: List[Symbol] = List(defn.ByteClass, defn.ShortClass, defn.CharClass, defn.IntClass, defn.LongClass,
      defn.FloatClass, defn.DoubleClass)
    def classOf(tree: tpd.Tree): Symbol = tree.tpe.widen.classSymbol
    // A branch that throws has no number to change.
    val classes = trees.filterNot(tree => tree.tpe.widen.isRef(defn.NothingClass)).map(classOf).distinct

    val target = if (classes.forall(order.contains) && classes.nonEmpty) {
      val largest = classes.maxBy(order.indexOf)
      // A Byte or a Short with a Char has no largest type among them, and Scala 2 took Int.
      Some(if (largest == defn.CharClass && classes.sizeIs > 1) defn.IntClass else largest)
    } else None

    target match {
      case Some(largest) if !ctx.isAfterTyper && classes.sizeIs > 1 =>
        val conversion = termName("to" + largest.name.toString)
        def convert(tree: tpd.Tree): tpd.Tree = tree match {
          case caseDef: tpd.CaseDef @unchecked => tpd.cpy.CaseDef(caseDef)(body = convert(caseDef.body))
          case value if classOf(value) != largest && order.contains(classOf(value)) => value.select(conversion)
          case unchanged => unchanged
        }
        trees.map(convert)
      case _ => super.harmonize(trees)
    }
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

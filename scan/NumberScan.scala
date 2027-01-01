package numberscan

import dotty.tools.dotc.ast.tpd.*
import dotty.tools.dotc.core.Contexts.Context
import dotty.tools.dotc.core.Symbols.*
import dotty.tools.dotc.core.Types.*
import dotty.tools.dotc.core.StdNames.nme
import dotty.tools.dotc.plugins.{PluginPhase, StandardPlugin}
import dotty.tools.dotc.report

/** Lists where branches or repeated arguments are numbers of different types, which Scala 2 widened. */
class NumberScan extends StandardPlugin {
  val name = "numberscan"
  val description = "numbers of different types side by side"
  override def init(options: List[String]): List[PluginPhase] = List(new ScanPhase, new UnitScanPhase)
}

class ScanPhase extends PluginPhase {
  val phaseName = "numberscan"
  override val runsAfter = Set("typer")
  override val runsBefore = Set("pickler")

  private def number(tree: Tree)(using Context): Option[Symbol] = {
    val widened = tree.tpe.widenTermRefExpr.widen.dealias
    if (widened.isNothingType) None else Some(widened.classSymbol)
  }

  private def check(kind: String, trees: List[Tree], at: Tree)(using Context): Unit = {
    val classes = trees.flatMap(number).distinct
    if (classes.size > 1 && classes.forall(c => c.exists && c.isNumericValueClass)) {
      val where = at.sourcePos
      println(s"NUMBERSCAN $kind ${classes.map(_.name).mkString("/")} ${where.source.file.name}:${where.line + 1} ${where.lineContent.trim.take(160)}")
    }
  }

  // An if in an if gives a union, whose class is not a number, so the leaves are looked at.
  private def leaves(tree: Tree)(using Context): List[Tree] = tree match {
    case If(_, a, b) => leaves(a) ::: leaves(b)
    case Match(_, cases) => cases.flatMap(c => leaves(c.body))
    case Block(_, last) => leaves(last)
    case Typed(inner, _) => List(tree)
    case other => List(other)
  }

  override def transformIf(tree: If)(using Context): Tree = { check("if", leaves(tree), tree); tree }
  override def transformMatch(tree: Match)(using Context): Tree = { check("match", leaves(tree), tree); tree }
  override def transformTry(tree: Try)(using Context): Tree = {
    check("try", leaves(tree.expr) ::: tree.cases.flatMap(c => leaves(c.body)), tree); tree
  }
  override def transformSeqLiteral(tree: SeqLiteral)(using Context): Tree = {
    // Any* says nothing about widening: Scala 2 did not widen there either.
    val expected = tree.elemtpt.tpe.dealias
    if (!(expected =:= ctxAny)) check("list", tree.elems.flatMap(leaves), tree)
    tree
  }
  private def ctxAny(using Context): Type = defn.AnyType
}

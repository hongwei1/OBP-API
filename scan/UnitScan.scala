package numberscan

import dotty.tools.dotc.ast.tpd.*
import dotty.tools.dotc.core.Constants.Constant
import dotty.tools.dotc.core.Contexts.Context
import dotty.tools.dotc.core.Symbols.*
import dotty.tools.dotc.plugins.PluginPhase

/** Lists each `if` without a last `else` whose value is used although a branch gives something else than (). */
class UnitScanPhase extends PluginPhase {
  val phaseName = "unitscan"
  override val runsAfter = Set("typer")
  override val runsBefore = Set("pickler")

  override def prepareForUnit(tree: Tree)(using Context): Context = {
    new Scan().traverse(tree)
    summon[Context]
  }

  private class Scan extends TreeTraverser {
    private var seen = Set.empty[Tree]
    private var around = List.empty[String]

    // A value that was thrown away to get a Unit is a block the compiler made: { value; () }.
    private def thrownAway(branch: Tree)(using Context): Option[Tree] = branch match {
      case Block(stats, Literal(Constant(()))) if stats.nonEmpty && stats.last.isTerm && stats.last.span.end == branch.span.end =>
        val last = stats.last.tpe.widen
        if (last.isRef(defn.UnitClass) || last.isNothingType) None else Some(stats.last)
      case Block(_, last) => thrownAway(last)
      case If(_, a, b) => thrownAway(a).orElse(thrownAway(b))
      case Match(_, cases) => cases.flatMap(c => thrownAway(c.body)).headOption
      case Inlined(_, _, inner) => thrownAway(inner)
      case Typed(inner, _) => thrownAway(inner)
      case _ => None
    }
    private def lacksElse(tree: If)(using Context): Boolean = tree.elsep match {
      case next: If => lacksElse(next)
      case Literal(Constant(())) => tree.elsep.span.isZeroExtent || tree.elsep.span.isSynthetic
      case _ => false
    }
    private def skip(tree: Tree)(using Context): Unit = tree match {
      case i: If => seen += i; skip(i.thenp); skip(i.elsep)
      case Block(_, last) => skip(last)
      case Match(_, cases) => cases.foreach(c => skip(c.body))
      case Try(body, cases, _) => skip(body); cases.foreach(c => skip(c.body))
      case _ =>
    }

    override def traverse(tree: Tree)(using Context): Unit = {
      tree match {
        case Block(stats, _) => stats.foreach(skip)
        case t: Template => t.body.foreach(skip)
        case WhileDo(_, body) => skip(body)
        case d: DefDef if !d.tpt.span.isZeroExtent && d.tpt.tpe.isRef(defn.UnitClass) => skip(d.rhs)
        case _ =>
      }
      tree match {
        case i: If if !seen.contains(i) && lacksElse(i) =>
          thrownAway(i).foreach { value =>
            val at = i.sourcePos
            println(s"UNITSCAN ${around.take(3).mkString("<")} [${value.tpe.widen.show.replace('\n', ' ').take(60)}] ${at.source.file.name}:${at.line + 1} ${at.lineContent.trim.take(150)}")
          }
          skip(i)
        case _ =>
      }
      val name = tree match {
        case Apply(f, _) => f.symbol.name.toString + "()"
        case d: DefDef => "def:" + d.name
        case v: ValDef => "val:" + v.name
        case _ => tree.getClass.getSimpleName
      }
      val before = around
      if (!tree.isInstanceOf[Block] && !tree.isInstanceOf[TypeApply] && !tree.isInstanceOf[Select]) around = name :: around
      traverseChildren(tree)
      around = before
    }
  }
}

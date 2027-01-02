package code.api.util.dynamiccompiler

import dotty.tools.dotc.{Compiler, Run}
import dotty.tools.dotc.ast.{tpd, untpd}
import dotty.tools.dotc.ast.tpd.TreeOps
import dotty.tools.dotc.core.Constants.Constant
import dotty.tools.dotc.core.{TypeComparer, TypeErasure}
import dotty.tools.dotc.core.Contexts.{Context, ctx, inContext}
import dotty.tools.dotc.core.Flags
import dotty.tools.dotc.core.Mode
import dotty.tools.dotc.core.NameKinds
import dotty.tools.dotc.core.StdNames.nme
import dotty.tools.dotc.core.Names.termName
import dotty.tools.dotc.core.Phases.Phase
import dotty.tools.dotc.core.Symbols.{Symbol, defn, requiredClass}
import dotty.tools.dotc.core.Types.{AndType, AppliedType, MethodType, NoType, OrType, PolyType, ProtoType, TermRef, Type, TypeAccumulator, TypeBounds, TypeParamRef, TypeVar, WildcardType}
import dotty.tools.dotc.typer.ProtoTypes.{FunProto, wildApprox}
import dotty.tools.dotc.typer.{ForceDegree, Inferencing, Typer}
import dotty.tools.dotc.util.{Property, SimpleIdentitySet}
import dotty.tools.dotc.util.Spans.Span

private[dynamiccompiler] object Scala2NumbersTyper {
  // Marks an `if` that stands as a statement, whose value nothing reads.
  private val Statement = new Property.StickyKey[Unit]
  // What Scala 2 expected of a value, where Scala 3 asks for a type variable: `Any` for an `if`, `match` or
  // `try`, and the type of the whole for a call or a tuple inside another call.
  private val Expected = new Property.StickyKey[Type]
  // What the call that an argument is part of is expected to give.
  private val Outer = new Property.StickyKey[(Type, Int)]
  // What the body of a lambda is expected to give, which is not what the lambda is declared to give.
  private val Body = new Property.StickyKey[Type]
  // Marks a call that is typed once more, without passing on to its arguments what it is expected to give.
  private val Alone = new Property.StickyKey[Unit]
  // What a call was typed with when what it is expected to give could not be passed on.
  private val Failed = new Property.StickyKey[Set[String]]
  // Marks a value that is given as it is where numbers of different types stand beside it, and its typed form.
  private val Kept = new Property.StickyKey[Unit]
  // Marks a number that has been given a larger type.
  private val Widened = new Property.StickyKey[Unit]
  // Marks a typed call that got what it is expected to give, with what it was typed from and against.
  private val Call = new Property.StickyKey[(untpd.Apply, Type)]
  // Marks a call while `typed` types it, which is not so for an argument.
  private val Typing = new Property.StickyKey[Unit]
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

  // Scala 2 let `==`, `!=` and a pattern compare values of any two types. Scala 3 refuses some pairs.
  override def checkCanEqual(left: Type, right: Type, span: Span)(using Context): Unit = ()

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
      else {
        val converted = value.select(termName("to" + number.name.toString))
        converted.putAttachment(Scala2NumbersTyper.Widened, ())
        converted
      }
  }

  // Where an `Any` is expected of a whole `Map`, `List`, tuple or `Some`, Scala 2 passed it on to the values
  // in it, and so did not widen their numbers. Scala 3 asks for a type variable there, which says nothing of it.
  override def typedUnadapted(tree: untpd.Tree, pt: Type, locked: SimpleIdentitySet[TypeVar])(using Context): tpd.Tree = {
    val expected = pt match {
      case _: TypeVar if tree.getAttachment(Scala2NumbersTyper.Expected).exists(isAny) => defn.AnyType
      case _ => tree.getAttachment(Scala2NumbersTyper.Body).getOrElse(
        tree.getAttachment(Scala2NumbersTyper.Outer).fold(pt) { (outer, list) =>
          if (isLambda(tree)) { noteBody(tree, pt, outer, list); pt }
          else asScala2Expected(pt, outer, list)
        })
    }
    // The cases of a lambda are not given one number type, and neither are the arguments of a type parameter that
    // the expected type has said what it is, as `java.util.List[Any]` does.
    tree.removeAttachment(Scala2NumbersTyper.Kept)
    if ((expected ne pt) && isAny(expected) &&
        (tree.getAttachment(Scala2NumbersTyper.Body).isDefined || isFixed(pt, tree)))
      tree.putAttachment(Scala2NumbersTyper.Kept, ())
    val typed = super.typedUnadapted(tree, expected, locked)
    // Noted for `adapt`, which may have to type an argument of this kind once more.
    tree match {
      case call: untpd.Apply if !ctx.isAfterTyper && !ctx.mode.is(Mode.Pattern) &&
          call.getAttachment(Scala2NumbersTyper.Typing).isEmpty && passedOn(call, pt).exists =>
        typed.putAttachment(Scala2NumbersTyper.Call, (call, pt))
      case _ =>
    }
    // On Scala 2 the type of an `if`, a `match` or a `try` is what it is expected to be. Scala 3 takes it from the
    // branches, and would make a type parameter an `AnyVal` where Scala 2 had an `Any`.
    // What the value is expected to be: an `Any` or an `AnyVal`.
    def wanted = tree.getAttachment(Scala2NumbersTyper.Expected).getOrElse(valueType(expected))
    def fits(target: Type) = isAny(target) && inContext(ctx.fresh.setExploreTyperState())(target <:< pt)
    if ((expected eq pt) || !choosesAValue(tree) || !fits(wanted)) typed
    else tpd.Typed(typed, tpd.TypeTree(wanted)).withSpan(typed.span)
  }

  private def choosesAValue(tree: untpd.Tree): Boolean = tree match {
    case _: untpd.If | _: untpd.ParsedTry | _: untpd.Try => true
    case untpd.Match(selector, _) => !selector.isEmpty
    case untpd.Parens(inner) => choosesAValue(inner)
    case untpd.Block(_, result) => choosesAValue(result)
    case _ => false
  }

  // Where the call cannot be typed with what it is expected to give, Scala 2 typed it once more without: in
  // `val r: Any = f(if (c) n else 2.5)` there is no `Numeric[Any]` for `def f[T](a: T)(implicit m: Numeric[T])`,
  // so `T` is a `Double`.
  override def typed(tree: untpd.Tree, pt: Type, locked: SimpleIdentitySet[TypeVar])(using Context): tpd.Tree = {
    val result = tree match {
      case call: untpd.Apply if !ctx.isAfterTyper && !ctx.mode.is(Mode.Pattern) =>
        val typing = call.getAttachment(Scala2NumbersTyper.Typing).isDefined
        call.putAttachment(Scala2NumbersTyper.Typing, ())
        try
          if (passedOn(call, pt).exists) typedEitherWay(call, pt, locked) else super.typed(call, pt, locked)
        finally if (!typing) { call.removeAttachment(Scala2NumbersTyper.Typing); () }
      case _ => super.typed(tree, pt, locked)
    }
    if (tree.getAttachment(Scala2NumbersTyper.Kept).isDefined) result.putAttachment(Scala2NumbersTyper.Kept, ())
    result
  }

  // Whether the type variable stands for a type parameter that the expected type of the call fixes.
  private def isFixed(pt: Type, tree: untpd.Tree)(using Context): Boolean = (pt, tree.getAttachment(
      Scala2NumbersTyper.Outer)) match {
    case (variable: TypeVar, Some((outer, list))) => fromResult(variable, outer, list).exists((_, variance) => variance == 0)
    case _ => false
  }

  // A call around another one types it once for each of its own tries, so an error inside calls that are nested
  // would take twice as long to report for every further level. A call that could be typed neither way is
  // noted, and is typed once where it is typed with the same again. What makes it differ is in the note, as the
  // error that it was may have come from around it, as the type of a parameter that an overloaded method gives.
  private def typedEitherWay(call: untpd.Apply, pt: Type, locked: SimpleIdentitySet[TypeVar])(using Context): tpd.Tree = {
    def alone(using Context): tpd.Tree = {
      forget(call)
      call.putAttachment(Scala2NumbersTyper.Alone, ())
      try super.typed(call, pt, locked)
      finally { call.removeAttachment(Scala2NumbersTyper.Alone); () }
    }
    // Taking the note costs with everything that is defined around the call, so it is taken only where it is needed.
    def notes = call.getAttachment(Scala2NumbersTyper.Failed)
    def eitherWay: tpd.Tree = tryEither(super.typed(call, pt, locked)) { (_, _) =>
      tryEither(alone) { (result, state) =>
        val noted = notes.getOrElse(Set.empty) + typedWith(call, pt)
        call.removeAttachment(Scala2NumbersTyper.Failed)
        call.putAttachment(Scala2NumbersTyper.Failed, noted)
        state.commit()
        result
      }
    }
    if (notes.exists(_.contains(typedWith(call, pt)))) alone else eitherWay
  }

  // An argument is not typed by `typed`: it is typed first and adapted to its type afterwards, which is where an
  // implicit that is missing shows. Such a call is typed once more by itself, as Scala 2 did, and the arguments
  // beside it keep what they are expected to give.
  override def adapt(tree: tpd.Tree, pt: Type, locked: SimpleIdentitySet[TypeVar])(
      using Context): tpd.Tree =
    tree.removeAttachment(Scala2NumbersTyper.Call) match {
      case Some((call, typedFor)) =>
        tryEither(super.adapt(tree, pt, locked)) { (_, _) =>
          forget(call)
          call.putAttachment(Scala2NumbersTyper.Alone, ())
          try super.adapt(super.typedUnadapted(call, typedFor, locked), pt, locked)
          finally { call.removeAttachment(Scala2NumbersTyper.Alone); () }
        }
      case None => super.adapt(tree, pt, locked)
    }

  // What the typing of a call depends on, as far as the call itself does not say it: what it is expected to
  // give, what the compiler is doing, and the types of what is defined around it.
  private def typedWith(call: untpd.Apply, pt: Type)(using Context): String = {
    // Only what is typed already: a lambda around the call may still be in the middle of being typed.
    val around = ctx.outersIterator.takeWhile(!_.owner.isClass).flatMap(_.scope.toList)
      .filter(symbol => symbol.isTerm && symbol.isCompleted).map(symbol => (symbol.name.toString, symbol.info.show))
      .toList.distinct
    List(pt.show, call.getAttachment(Scala2NumbersTyper.Expected).map(_.show),
      call.getAttachment(Scala2NumbersTyper.Outer).map((tp, list) => (tp.show, list)),
      call.getAttachment(Scala2NumbersTyper.Body).map(_.show), ctx.mode, around).mkString(" ")
  }

  // Removes what the first try has noted on the parts of a call.
  private def forget(call: untpd.Apply)(using Context): Unit = {
    val parts = new untpd.UntypedTreeTraverser {
      def traverse(tree: untpd.Tree)(using Context): Unit = {
        tree.removeAttachment(Scala2NumbersTyper.Expected)
        tree.removeAttachment(Scala2NumbersTyper.Outer)
        tree.removeAttachment(Scala2NumbersTyper.Body)
        tree.removeAttachment(Scala2NumbersTyper.Kept)
        traverseChildren(tree)
      }
    }
    parts.traverse(call.fun)
    call.args.foreach(parts.traverse)
  }

  // What a call is expected to give, where that is passed on to its arguments, and otherwise no type.
  private def passedOn(call: untpd.Apply, pt: Type)(using Context): Type =
    if (pt.isInstanceOf[ProtoType] || isRightAssociative(call) ||
      call.getAttachment(Scala2NumbersTyper.Alone).isDefined) NoType
    else {
      val expected = expectedOf(call, pt)
      if (expected.exists && involvesAny(expected)) expected else NoType
    }

  override def typedTuple(tree: untpd.Tuple, pt: Type)(using Context): tpd.Tree = {
    if (!ctx.isAfterTyper && !ctx.mode.is(Mode.Pattern))
      tree.trees.lazyZip(expectedOf(tree, pt).argInfos).foreach((value, expected) => expect(value, expected))
    super.typedTuple(tree, pt)
  }

  // Scala 2 typed the arguments of a method against the types that its result type gives the type parameters
  // when matched with the expected type: with `def f[T](a: T): List[T]` and a `List[Any]` expected, `a` is
  // expected to be an `Any`. Scala 3 leaves a type variable there. It is replaced where Scala 2 had an `Any`.
  private def asScala2Expected(pt: Type, outer: Type, list: Int)(using Context): Type = pt match {
    case variable: TypeVar if !variable.isInstantiated =>
      fromResult(variable, outer, list).map((expected, _) => expected).filter(involvesAny).map(valueType)
        .getOrElse(variable)
    case applied @ AppliedType(constructor, args) if !defn.isFunctionType(applied) =>
      val replaced = args.map(asScala2Expected(_, outer, list))
      if (replaced.lazyZip(args).forall(_ eq _)) applied else constructor.appliedTo(replaced)
    case _ => pt
  }

  private def isLambda(tree: untpd.Tree): Boolean = tree match {
    case _: untpd.Function => true
    case untpd.Match(selector, _) => selector.isEmpty
    case untpd.Parens(inner) => isLambda(inner)
    case untpd.Block(Nil, result) => isLambda(result)
    case _ => false
  }

  // A lambda that is declared to give an `Any` would make that the type parameter, and `Numeric[Any]` would be
  // looked for. Scala 2 typed its body against the expected type and took the type of the lambda from the body.
  private def noteBody(lambda: untpd.Tree, pt: Type, outer: Type, list: Int)(using Context): Unit = {
    val result = pt match {
      case applied @ AppliedType(_, args)
          if defn.isFunctionType(applied) || applied.derivesFrom(defn.PartialFunctionClass) => args.lastOption
      case _ => None
    }
    result.foreach { wanted =>
      val expected = asScala2Expected(wanted, outer, list)
      if (!(expected eq wanted))
        bodies(lambda).foreach(_.putAttachment(Scala2NumbersTyper.Body, wildApprox(expected)))
    }
  }

  private def bodies(lambda: untpd.Tree): List[untpd.Tree] = lambda match {
    case untpd.Function(_, body) => List(body)
    case untpd.Match(_, cases) => cases.map(_.body)
    case untpd.Parens(inner) => bodies(inner)
    case untpd.Block(Nil, inner) => bodies(inner)
    case _ => Nil
  }

  private def involvesAny(tp: Type)(using Context): Boolean =
    isAny(tp) || valueType(tp).dealias.argInfos.exists(involvesAny)

  // The type that the expected type of a call gives the type parameter of a type variable. Scala 2 passed an
  // `Any` on only where the parameter is covariant in the values that the call takes, or where the expected type
  // fixes it, as `Set[Any]` does: with `def f[T](s: Set[T]): T` an expected `Any` says nothing of `T`.
  private def fromResult(variable: TypeVar, outer: Type, list: Int)(using Context): Option[(Type, Int)] = {
    val parameter = variable.origin
    // Not where an earlier argument has said what it may be, as `Array[Double]` does for `T`.
    // The type parameters of Java have `Object` as their bound.
    val bound = TypeComparer.fullBounds(parameter).hi
    // Or where the expected type of the call is what bounds it, as in `Option[(Any, Int)]`.
    if (!isAny(bound) && !bound.isFromJavaObject && !involvesAny(bound)) None
    else parameter.binder match {
      case method: PolyType =>
        // The type, and how the type parameter varies in the result: 1, 0 or -1.
        def matched(result: Type, expected: Type, variance: Int): Option[(Type, Int)] = result match {
          case ref: TypeParamRef if (ref.binder eq method) && ref.paramNum == parameter.paramNum =>
            Some((expected, variance))
          case _ =>
            val wanted = valueType(expected).dealias
            val symbol = wanted.typeSymbol
            if (wanted.argInfos.isEmpty || !symbol.isClass) None
            else result.baseType(symbol).argInfos.lazyZip(wanted.argInfos).lazyZip(symbol.typeParams)
              .toList.view.flatMap((part, other, declared) =>
                matched(part, other, variance * declared.paramVarianceSign)).headOption
        }
        matched(method.resultType.finalResultType, outer, 1).collect {
          case (expected, variance) if variance == 0 || variance > 0 && (!valueType(expected).isRef(defn.AnyClass) ||
            isCovariantIn(takenBy(method.resultType, list), method, parameter.paramNum)) => (expected, variance)
        }
      case _ => None
    }
  }

  // The parameters of the argument list that is typed, counting from the first.
  private def takenBy(tp: Type, list: Int)(using Context): List[Type] = tp match {
    case method: MethodType => if (list == 0) method.paramInfos else takenBy(method.resType, list - 1)
    case _ => Nil
  }

  private def isCovariantIn(formals: List[Type], method: PolyType, number: Int)(using Context): Boolean = {
    val covariant = new TypeAccumulator[Boolean] {
      def apply(all: Boolean, tp: Type): Boolean = tp match {
        case ref: TypeParamRef if (ref.binder eq method) && ref.paramNum == number => all && variance > 0
        case _ => foldOver(all, tp)
      }
    }
    formals.forall(covariant(true, _))
  }

  // Notes on the arguments of a call what the call is expected to give, where that says anything of an `Any`.
  private def noteOuter(tree: untpd.Apply, pt: Type)(using Context): Unit = {
    val outer = passedOn(tree, pt)
    // Which argument list of the method these are.
    def listsBefore(fun: untpd.Tree): Int = fun match {
      case untpd.Apply(inner, _) => 1 + listsBefore(inner)
      case untpd.TypeApply(inner, _) => listsBefore(inner)
      case _ => 0
    }
    tree.args.foreach { arg =>
      val value = arg match {
        case untpd.NamedArg(_, named) => named
        case other => other
      }
      // The same call may be typed again with another expected type.
      value.removeAttachment(Scala2NumbersTyper.Outer)
      if (isLambda(value)) bodies(value).foreach(_.removeAttachment(Scala2NumbersTyper.Body))
      if (outer.exists)
        value.putAttachment(Scala2NumbersTyper.Outer, (outer, listsBefore(tree.fun)))
    }
  }

  // Whether a call is written as `a :: xs`, whose left side Scala 2 typed on its own before the call.
  private def isRightAssociative(tree: untpd.Apply)(using Context): Boolean = (tree.fun, tree.args) match {
    case (untpd.Select(qualifier, name), arg :: Nil) =>
      name.toString.endsWith(":") && arg.span.exists && qualifier.span.exists &&
        arg.span.start < qualifier.span.start
    case _ => false
  }

  // What is known of an expected type. Where it is still a type variable, as for the inner call of
  // `Some(Map(..))`, that is what the variable has to be a subtype of.
  private def known(pt: Type)(using Context): Type = pt match {
    case variable: TypeVar if !variable.isInstantiated => TypeComparer.fullBounds(variable.origin).hi.dealias
    case _ => pt.dealias
  }

  private def expectedOf(tree: untpd.Tree, pt: Type)(using Context): Type = {
    val expected = known(pt)
    if (expected.argInfos.nonEmpty) expected
    else tree.getAttachment(Scala2NumbersTyper.Expected).fold(expected)(_.dealias)
  }

  // `List[_]` expects of a value what `List[Any]` does.
  private def valueType(tp: Type)(using Context): Type = tp match {
    case bounds: TypeBounds => bounds.hi
    case _ => tp
  }

  private def isAny(tp: Type)(using Context): Boolean =
    valueType(tp).isRef(defn.AnyClass) || valueType(tp).isRef(defn.AnyValClass)

  // Notes on a value what Scala 2 expected of it.
  private def expect(value: untpd.Tree, expected: Type)(using Context): Unit = value match {
    case _: untpd.If | _: untpd.Match | _: untpd.ParsedTry =>
      if (isAny(expected)) note(value, valueType(expected))
    case _: untpd.Apply | _: untpd.Tuple =>
      if (valueType(expected).dealias.argInfos.nonEmpty) note(value, valueType(expected))
    case untpd.Parens(inner) => expect(inner, expected)
    case untpd.Block(_, result) => expect(result, expected)
    case _ =>
  }

  private def note(value: untpd.Tree, expected: Type)(using Context): Unit =
    if (value.getAttachment(Scala2NumbersTyper.Expected).isEmpty)
      value.putAttachment(Scala2NumbersTyper.Expected, expected)

  // The keys and values of `Map(k -> v)`.
  private def expectEntries(entries: List[untpd.Tree], key: Type, value: Type)(using Context): Unit =
    entries.foreach {
      case untpd.InfixOp(left, operator, right) if operator.name.toString == "->" =>
        expect(left, key)
        expect(right, value)
      case untpd.Tuple(List(left, right)) =>
        expect(left, key)
        expect(right, value)
      case _ =>
    }

  private val invariantCollections = Set("Set", "Array", "ListBuffer", "ArrayBuffer")
  private val collections =
    invariantCollections ++ Set("List", "Seq", "Vector", "Iterable", "Some", "Option")

  private val libraryPackages = Set("scala", "collection", "mutable", "immutable")

  private def isLibraryPackage(qualifier: untpd.Tree): Boolean = qualifier match {
    case untpd.Ident(name) => libraryPackages(name.toString)
    case untpd.Select(outer, name) => libraryPackages(name.toString) && isLibraryPackage(outer)
    case _ => false
  }

  // The name of what is called, as in `Map(..)`, `collection.mutable.Set(..)` or `new Box(..)`.
  private def calledName(fun: untpd.Tree): String = fun match {
    case untpd.Ident(name) => name.toString
    case untpd.Select(untpd.New(untpd.Ident(name)), nme.CONSTRUCTOR) => name.toString
    case untpd.Select(qualifier, name) if isLibraryPackage(qualifier) => name.toString
    case _ => ""
  }

  // Notes on the arguments of a call what Scala 2 expected of them, and returns the call to type.
  private def expectedByScala2(tree: untpd.Apply, pt: Type)(using Context): untpd.Apply = tree.fun match {
    case untpd.Select(_, name) if name.toString == "->" || name.toString == "$minus$greater" =>
      expectedOf(tree, pt).argInfos match {
        case List(_, value) => tree.args.foreach(expect(_, value))
        case _ =>
      }
      tree
    // `Map[String, Any](..)`: the types are written, but the values of `->` still do not see them.
    case untpd.TypeApply(fun, List(key, value)) if calledName(fun) == "Map" =>
      def written(tpt: untpd.Tree): Type = tpt match {
        case untpd.Ident(typeName) if typeName.toString == "Any" || typeName.toString == "AnyVal" => defn.AnyType
        case _ => defn.NothingType
      }
      expectEntries(tree.args, written(key), written(value))
      tree
    case fun =>
      val name = calledName(fun)
      val expected = expectedOf(tree, pt)
      lazy val typeName = expected.typeSymbol.name.toString
      expected.argInfos match {
        case List(element) if name.nonEmpty && (collections(name) || name == typeName) =>
          // For a `Set` or an `Array` the numbers written as arguments stay too. The expected type says what
          // their `T` is, so the call is typed as if the code had written it. Not where it is `Set[_]`.
          val says = element match {
            case _: TypeBounds => false
            case _ => isAny(element)
          }
          // A constructor takes no list of values, as `new Array(2)` shows.
          val constructs = fun match {
            case untpd.Select(_: untpd.New, _) => true
            case _ => false
          }
          if (says && !constructs && invariantCollections(name) && name == typeName)
            untpd.cpy.Apply(tree)(untpd.TypeApply(fun, List(untpd.TypedSplice(tpd.TypeTree(element))))
              .withSpan(fun.span), tree.args)
          else {
            tree.args.foreach(expect(_, element))
            tree
          }
        case List(key, value) if name == "Map" =>
          expectEntries(tree.args, key, value)
          tree
        case List(left, right) if name == "Left" || name == "Right" =>
          tree.args.foreach(expect(_, if (name == "Left") left else right))
          tree
        case _ => tree
      }
  }

  override def typedApply(original: untpd.Apply, pt: Type)(using Context): tpd.Tree = {
    // A pattern such as `case Array(a, b)` is typed here too, and is not a call.
    val tree = if (ctx.isAfterTyper || ctx.mode.is(Mode.Pattern)) original else {
      noteOuter(original, pt)
      expectedByScala2(original, pt)
    }
    val typed = asSelected(tree, pt, typedWithLargest(tree, pt))
    // Scala 2 said what the type parameters of an argument list are before it typed the next one.
    if (!ctx.isAfterTyper && !ctx.mode.is(Mode.Pattern) && pt.isInstanceOf[FunProto]) solveList(typed)
    tree.fun match {
      // Where the types are written, as in `f[Any](n, 2.5)`, they stay.
      case _: untpd.TypeApply => withoutArrow(typed)
      case _ if ctx.isAfterTyper => typed
      case _ => withoutArrow(widenArguments(typed, pt))
    }
  }

  // Scala 2 made `T` a `Double` in `f(n, 2.5, (x: Double) => x)` with `def f[T](a: T, b: T, g: T => T)`. For Scala 3
  // `T` has to hold an `Int` too, and it refuses the function. Such a call is typed once more with the numbers
  // converted. It takes a number, a larger one and an argument that is refused to get there.
  private def typedWithLargest(tree: untpd.Apply, pt: Type)(using Context): tpd.Tree =
    if (ctx.isAfterTyper || ctx.mode.is(Mode.Pattern) || tree.args.sizeIs < 3 ||
        tree.fun.isInstanceOf[untpd.TypeApply] || tree.args.exists(_.isInstanceOf[untpd.NamedArg])) super.typedApply(tree, pt)
    else tryEither(super.typedApply(tree, pt)) { (refused, state) =>
      def asRefused = { state.commit(); refused }
      withLargest(tree, refused).fold(asRefused) { again =>
        tryEither(super.typedApply(again, pt))((_, _) => asRefused)
      }
    }

  private def withLargest(tree: untpd.Apply, refused: tpd.Tree)(using Context): Option[untpd.Apply] = refused match {
    case tpd.Apply(tpd.TypeApply(function, _), typedArgs) =>
      val args = typedArgs.flatMap {
        case tpd.Typed(sequence: tpd.SeqLiteral, _) => sequence.elems
        case arg => List(arg)
      }
      function.tpe.widen match {
        case poly: PolyType if args.sizeCompare(tree.args) == 0 =>
          val formals = poly.resultType match {
            case method: MethodType => method.paramInfos
            case _ => Nil
          }
          val repeated = formals.lastOption.filter(_.isRepeatedParam).toList.flatMap(_.argInfos)
          val all = if (repeated.isEmpty) formals else formals.init ++ List.fill(args.length - formals.length + 1)(repeated.head)
          val takenAs = all.map {
            case ref: TypeParamRef if ref.binder eq poly => Some(ref.paramNum)
            case _ => None
          }
          val numbers = takenAs.flatten.distinct.flatMap { parameter =>
            largestNumber(args.zip(takenAs).collect { case (arg, Some(`parameter`)) => arg }).map(parameter -> _)
          }.toMap
          if (numbers.isEmpty || all.sizeCompare(args) != 0) None
          else Some(untpd.cpy.Apply(tree)(tree.fun, tree.args.lazyZip(args).lazyZip(takenAs).toList.map {
            case (written, arg, taken) => taken.flatMap(numbers.get)
              .filter(number => arg.tpe.widen.classSymbol != number && !arg.tpe.widen.isRef(defn.NothingClass))
              .fold(written)(number => untpd.Select(written, termName("to" + number.name.toString)).withSpan(written.span))
          }))
        case _ => None
      }
    case _ => None
  }

  // Scala 2 had `Any` or `AnyVal` for what a value of one of several types is, as an `Int` or a `String`, and a
  // ClassTag says so. Scala 3 has the union of the types, which has a ClassTag of `Object`.
  override def inferImplicitArg(formal: Type, span: Span)(using Context): tpd.Tree = {
    val isTypeTag = !ctx.isAfterTyper && Scala2TypeTags.isWanted(formal)
    // The `T` of `name[T: TypeTag](x: T)` is what the values gave before the tag for it is made, as for a ClassTag.
    if (isTypeTag) Inferencing.isFullyDefined(formal, ForceDegree.failBottom)
    if (!ctx.isAfterTyper && formal.isRef(defn.ClassTagClass)) takeObjectWhereUnknown(formal)
    val found = super.inferImplicitArg(formal, span)
    if (isTypeTag && found.tpe.isError && Inferencing.isFullyDefined(formal, ForceDegree.all))
      Scala2TypeTags.make(formal, span) { parameter =>
        val tag = inferImplicitArg(formal.dealias.typeConstructor.appliedTo(parameter), span)
        Option.when(!tag.tpe.isError)(tag)
      }.getOrElse(found)
    else asScala2ClassTag(formal, span, found)
  }

  // `Array()` and `Array(null)` have no value that says what their elements are. Scala 2 had a ClassTag for them, and
  // Scala 3 has none. As an array of `Object` they have one, and what is made with it has the class that it needs.
  private def takeObjectWhereUnknown(formal: Type)(using Context): Unit = formal.argInfos match {
    case List(element: TypeVar) if !element.isInstantiated =>
      val least = TypeComparer.bounds(element.origin).lo
      if (least.isRef(defn.NothingClass) || least.isRef(defn.NullClass)) element =:= defn.ObjectType
    case _ =>
  }

  private def asScala2ClassTag(formal: Type, span: Span, found: tpd.Tree)(using Context): tpd.Tree = {
    // What the branches gave, or what Scala 3 already made of it: all that their types have in common.
    def parts(tp: Type): List[Type] = tp.widen.dealias match {
      case OrType(left, right) => parts(left) ++ parts(right)
      case single => List(single)
    }
    // The tag of Scala 2 and its class.
    def tagFor(types: List[Type]): Option[(tpd.Tree, Symbol)] = {
      val values = types.count(_.derivesFrom(defn.AnyValClass))
      def known(name: String) = (tpd.ref(defn.ClassTagModule).select(termName(name)), defn.ObjectClass)
      if (values == types.length) Some(known("AnyVal"))
      else if (values > 0) Some(known("Any"))
      else sharedTrait(types).map {
        case None => known("Object")
        case Some(shared) =>
          val tpe = if (shared.typeParams.isEmpty) shared.typeRef else shared.typeRef.appliedTo(shared.typeParams.map(_ => TypeBounds.empty))
          (tpd.ref(defn.ClassTagModule).select(termName("apply")).appliedToType(tpe).appliedTo(tpd.clsOf(shared.typeRef)), shared)
      }
    }
    // An array that is made with the tag is cast to an array of what its element type erases to. That fails for an
    // `Object[]` where the type erases to `Serializable`, so there the tag of Scala 3 stays.
    def holds(element: Type, tagged: Symbol): Boolean = {
      val erased = TypeErasure.erasure(element).classSymbol
      erased == defn.ObjectClass || (erased.exists && tagged.derivesFrom(erased))
    }
    if (ctx.isAfterTyper || !formal.isRef(defn.ClassTagClass) || found.tpe.isError) found
    else {
      val tag = formal.argInfos.map(arg => (arg.dealias, parts(arg))) match {
        case List((element, types)) if types.sizeIs > 1 || element.isInstanceOf[AndType] =>
          tagFor(types).collect { case (tag, tagged) if holds(element, tagged) => tag }
        case _ => None
      }
      tag.fold(found)(_.asInstance(formal).withSpan(span))
    }
  }

  // Scala 3 makes an `immutable.Map[String, Int]` of a `Map[String, Int]` as soon as it reads it, and does so or not
  // depending on what it has read before. A `TypeTag` says what the code has, so there the alias is kept.
  override def typedAppliedTypeTree(tree: untpd.AppliedTypeTree)(using Context): tpd.Tree =
    super.typedAppliedTypeTree(tree) match {
      case applied @ tpd.AppliedTypeTree(alias, args)
          if !ctx.isAfterTyper && !applied.tpe.isError && alias.symbol.isAliasType && Scala2TypeTags.areUsed =>
        applied.withType(AppliedType(alias.tpe, args.map(_.tpe)))
      case typed => typed
    }

  // The trait that Scala 2 named for what all of these classes are: the one that extends the most, and none where
  // they share only what almost every class is. No answer where they share a class, or where several traits extend
  // as much: Scala 3 names the same one then.
  private def sharedTrait(types: List[Type])(using Context): Option[Option[Symbol]] = {
    val general = Set("java.io.Serializable", "scala.Product", "scala.Equals", "java.lang.Comparable")
    val everywhere = Set[Symbol](defn.AnyClass, defn.ObjectClass, defn.MatchableClass)
    val shared = types.head.baseClasses.filter(base => !everywhere(base) && types.forall(_.derivesFrom(base)))
    val closest = shared.filterNot(base => shared.exists(other => other != base && other.derivesFrom(base)))
    if (closest.isEmpty || closest.exists(!_.is(Flags.Trait))) None
    else if (closest.forall(base => general(base.fullName.toString))) Some(None)
    else {
      def extended(base: Symbol) = base.asClass.baseClasses.count(!everywhere(_))
      val most = closest.map(extended).max
      closest.filter(extended(_) == most) match {
        case List(one) => Some(Some(one))
        case _ => None
      }
    }
  }

  // Only these take a smaller number that is written in a later list, as `fold(2.5)` takes an `Int`.
  private def isWideNumber(tp: Type)(using Context): Boolean = tp.existsPart { part =>
    val symbol = part.classSymbol
    symbol == defn.DoubleClass || symbol == defn.FloatClass || symbol == defn.LongClass
  }

  private def solveList(typed: tpd.Tree)(using Context): Unit = typed match {
    case tpd.Apply(function, _) =>
      function.tpe.widen match {
        case method: MethodType =>
          method.paramInfos.foreach { formal =>
            formal.foreachPart {
              case variable: TypeVar if !variable.isInstantiated &&
                  isWideNumber(TypeComparer.fullBounds(variable.origin).lo) =>
                variable.instantiate(fromBelow = true)
              case _ =>
            }
          }
        case _ =>
      }
    case _ =>
  }

  // Whether Scala 2 took one of the methods of an overloaded name into account for a call: it must take as many
  // arguments, a function where one is written, and give what can be what the call is expected to give. Where
  // only one method was left, Scala 2 typed the arguments with the types of its parameters.
  private def takesByScala2(info: Type, method: Symbol, call: untpd.Apply, pt: Type)(using Context): Boolean =
    info.stripPoly match {
      case first: MethodType =>
        val parameters = first.paramInfos
        val repeated = parameters.lastOption.exists(_.isRepeatedParam)
        val arguments = call.args.length
        val counts = arguments == parameters.length || repeated && arguments >= parameters.length - 1 ||
          arguments < parameters.length && method.hasDefaultParams
        // A function that is written takes as many values as the parameter it is given for.
        def shaped = call.args.lazyZip(parameters).forall { (argument, parameter) =>
          val values = argument match {
            case untpd.Function(values, _) => Some(values.length)
            case untpd.Match(untpd.EmptyTree, _) => Some(1)
            case _ => None
          }
          values.forall { count =>
            val wanted = parameter.widenExpr.dealias
            wanted.isInstanceOf[TypeParamRef] || wanted.isRef(defn.AnyClass) ||
              defn.isFunctionType(wanted) && wanted.argInfos.length == count + 1 ||
              count == 1 && wanted.derivesFrom(defn.PartialFunctionClass)
          }
        }
        counts && shaped && gives(first.resultType, pt)
      case _ => false
    }

  private def gives(result: Type, pt: Type)(using Context): Boolean = result match {
    case implicitList: MethodType if implicitList.isImplicitMethod => gives(implicitList.resultType, pt)
    // A method that has a further argument list does not give a value yet.
    case _: MethodType => false
    case _: TypeParamRef => true
    case _ =>
      val wanted = pt.classSymbol
      !wanted.exists || result.derivesFrom(wanted) ||
        inContext(ctx.fresh.setExploreTyperState())(viewExists(wildApprox(result), wildApprox(pt)))
  }

  // The arguments of an overloaded method are typed before one of the methods is chosen, and so without what the
  // call is expected to give. Where that gave a number a larger type, the call is typed again with the method
  // that was chosen, as Scala 2 typed the arguments of it.
  private def asSelected(tree: untpd.Apply, pt: Type, typed: tpd.Tree)(using Context): tpd.Tree = typed match {
    case tpd.Apply(function, args)
        if !ctx.isAfterTyper && !ctx.mode.is(Mode.Pattern) && passedOn(tree, pt).exists &&
          // A call with an error in it is not typed again: every call around it would double the time.
          !ctx.reporter.hasErrors && !args.exists(_.existsSubTree(_.tpe.isError)) &&
          args.exists(_.existsSubTree(_.getAttachment(Scala2NumbersTyper.Widened).isDefined)) =>
      val method = function match {
        case tpd.TypeApply(method, _) => method
        case method => method
      }
      val passedByScala2 = method.tpe match {
        case ref: TermRef =>
          val alternatives = ref.prefix.member(ref.name).alternatives
          alternatives.lengthCompare(1) > 0 &&
            alternatives.count(alternative => takesByScala2(alternative.info, alternative.symbol, tree, passedOn(tree, pt))) == 1
        case _ => false
      }
      if (!passedByScala2) typed
      else {
        val again = untpd.cpy.Apply(tree)(untpd.TypedSplice(method), tree.args)
        noteOuter(again, pt)
        tryEither(super.typedApply(again, pt))((_, _) => typed)
      }
    case _ => typed
  }

  // Scala 2 knew what the type parameters of the object are before it looked up `copy` on it: in
  // `P(1, 2).copy(w = 2.5)` the `P(1, 2)` is a `P[Int]`.
  override def typedSelect(tree: untpd.Select, pt: Type)(using Context): tpd.Tree = {
    def makes(qualifier: untpd.Tree): Boolean = qualifier match {
      case _: untpd.Apply => true
      case untpd.Parens(inner) => makes(inner)
      case _ => false
    }
    if (ctx.isAfterTyper || ctx.mode.is(Mode.Pattern) || tree.name.toString != "copy" || !makes(tree.qualifier))
      super.typedSelect(tree, pt)
    else {
      val qualifier = typedExpr(tree.qualifier)
      Inferencing.isFullyDefined(qualifier.tpe.widen, ForceDegree.all)
      super.typedSelect(untpd.cpy.Select(tree)(untpd.TypedSplice(qualifier), tree.name), pt)
    }
  }

  private def isKept(value: tpd.Tree)(using Context): Boolean = value match {
    case tpd.TypeApply(tpd.Select(_, name), _) => name.toString.startsWith("copy$default$")
    case _ => false
  }

  // The value that `copy` keeps, with the type that it has in the object that is copied.
  private def asKept(value: tpd.Tree)(using Context): tpd.Tree = value match {
    case tpd.TypeApply(getter @ tpd.Select(copied, name), targs) if name.toString.startsWith("copy$default$") =>
      val types = copied.tpe.widen.argInfos
      if (types.length == targs.length) tpd.TypeApply(getter, types.map(tpd.TypeTree(_))).withSpan(value.span)
      else value
    case _ => value
  }

  // Makes the tuple of `a -> b` itself. The call that Scala 3 makes for it keeps the key in a local of its own,
  // and a long body of entries for a `Map` then does not fit into a method, where it did on Scala 2.
  private def withoutArrow(typed: tpd.Tree)(using Context): tpd.Tree = typed match {
    case tpd.Apply(tpd.TypeApply(tpd.Select(tpd.Apply(tpd.TypeApply(conversion, List(left)), List(key)), name),
          List(right)), List(value))
        if name.toString == "->" && conversion.symbol.name.toString == "ArrowAssoc" &&
          conversion.symbol.owner == defn.ScalaPredefModuleClass && !ctx.isAfterTyper =>
      tpd.New(defn.TupleType(2).nn.appliedTo(left.tpe, right.tpe), List(key, value)).withSpan(typed.span)
    case _ => typed
  }

  // The value that a call takes from a default, which is not one that was written. Those of `copy` are.
  private def isDefaultValue(value: tpd.Tree)(using Context): Boolean =
    value.symbol.exists && value.symbol.name.is(NameKinds.DefaultGetterName) &&
      !value.symbol.name.toString.startsWith("copy$default$")

  // Whether a default value is of a number type, or of the type parameter itself, as `null.asInstanceOf[T]` is.
  private def isOf(default: tpd.Tree, number: Symbol)(using Context): Boolean =
    default.symbol.info.finalResultType.widenExpr.stripped match {
      case _: TypeParamRef => true
      case result => result.classSymbol == number
    }

  private def boundTo(arg: tpd.Tree, bound: Map[Symbol, tpd.Tree])(using Context): tpd.Tree =
    if (arg.symbol.exists) bound.getOrElse(arg.symbol, arg) else arg

  // The lists of arguments of a call of a generic method, the first of them first.
  private def argumentLists(call: tpd.Tree)(using Context): Option[(tpd.Tree, List[tpd.Tree], List[List[tpd.Tree]])] =
    call match {
      case tpd.Apply(tpd.TypeApply(fun, targs), args) => Some((fun, targs, List(args)))
      case tpd.Apply(inner: tpd.Apply, args) =>
        argumentLists(inner).map((fun, targs, lists) => (fun, targs, lists :+ args))
      case _ => None
    }

  // Gives the arguments that share a type parameter of the method the largest of their number types, and the
  // type parameter that type. Scala 3 keeps some arguments in a `val` before the call, as it does for `new C().f`
  // where a default value is taken, and `bound` has what those are.
  private def widenArguments(typed: tpd.Tree, pt: Type, bound: Map[Symbol, tpd.Tree] = Map.empty)(
      using Context): tpd.Tree = typed match {
    case tpd.Block(stats, call: tpd.Apply) if stats.forall(_.isInstanceOf[tpd.ValDef]) =>
      val values = stats.collect { case value: tpd.ValDef @unchecked => value.symbol -> value.rhs }.toMap
      val widened = widenArguments(call, pt, values)
      if (widened eq call) typed else tpd.Block(stats, widened).withSpan(typed.span)
    case apply: tpd.Apply =>
      argumentLists(apply) match {
        case Some((fun, targs, lists)) => fun.tpe.widen match {
          case poly: PolyType =>
            // The parameters of each list that is written.
            val methods = List.unfold((poly.resultType, lists.length)) {
              case (method: MethodType, left) if left > 0 => Some((method, (method.resType, left - 1)))
              case _ => None
            }
            if (methods.length != lists.length || methods.last.paramInfos.sizeCompare(lists.last) != 0) apply
            else widenLast(apply, poly, methods.init, methods.last, fun, targs, lists, pt, bound)
          case _ => apply
        }
        case None => apply
      }
    case _ => typed
  }

  // Widens the arguments of the last list of a call. The type parameters that an earlier list has are as they were
  // widened there.
  private def widenLast(apply: tpd.Apply, poly: PolyType, before: List[MethodType], method: MethodType,
      fun: tpd.Tree, targs: List[tpd.Tree], lists: List[List[tpd.Tree]], pt: Type,
      bound: Map[Symbol, tpd.Tree])(using Context): tpd.Tree = {
    val args = lists.last
    // Scala 2 knew what a type parameter was after the first list that has it.
    def isOfEarlierList(parameter: Int): Boolean = before.exists(_.paramInfos.exists(_.existsPart {
      case ref: TypeParamRef => (ref.binder eq poly) && ref.paramNum == parameter
      case _ => false
    }))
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
    val defaults: Map[Int, List[tpd.Tree]] = args.lazyZip(takenAs).toList.collect {
      case (arg, Some(parameter)) if isDefaultValue(boundTo(arg, bound)) => parameter -> boundTo(arg, bound)
    }.groupMap(_._1)(_._2)
    val numbers: Map[Int, Symbol] = takenAs.flatten.distinct.filterNot(isOfEarlierList).flatMap { parameter =>
      val values = args.map(asKept).lazyZip(method.paramInfos).lazyZip(takenAs).toList.flatMap {
        // The number is the largest of those that are written.
    case (arg, formal, Some(`parameter`)) if !isDefaultValue(boundTo(arg, bound)) => valuesOf(arg, formal)
        case _ => Nil
      }
      largestNumber(values).filter(number => poly.paramInfos(parameter).contains(number.typeRef))
        // Not where a default value is taken that is not of this type, as the `1` in `f(w = 2.5)` with
        // `def f[T](v: T = 1, w: T = 2)`: Scala 2 did not convert the numbers then.
        .filter(number => defaults.getOrElse(parameter, Nil).forall(isOf(_, number)))
        .map(parameter -> _)
    }.toMap

    if (numbers.isEmpty) apply
    else {
      val newArgs = args.lazyZip(method.paramInfos).lazyZip(takenAs).toList.map { (arg, formal, parameter) =>
        parameter.flatMap(numbers.get) match {
          case None => arg
          // A default value is of this type already.
          case Some(number) if isDefaultValue(boundTo(arg, bound)) => arg
          case Some(number) => arg match {
            case tpd.Typed(sequence: tpd.SeqLiteral, _) if formal.isRepeatedParam =>
              val elements = sequence.elems.map(toNumber(_, number))
              val literal = tpd.SeqLiteral(elements, tpd.TypeTree(number.typeRef)).withSpan(sequence.span)
              tpd.Typed(literal, tpd.TypeTree(defn.RepeatedParamType.appliedTo(number.typeRef))).withSpan(arg.span)
            case _ if formal.isRepeatedParam => arg
            case value => toNumber(asKept(value), number)
          }
        }
      }
      val newTargs = targs.zipWithIndex.map { (targ, i) =>
        numbers.get(i).fold(targ)(number => tpd.TypeTree(number.typeRef).withSpan(targ.span))
      }
      val widened = (fun match {
        // The type that `new` makes carries the type parameters too.
        case tpd.Select(made: tpd.New, _) if lists.length == 1 =>
          val classType = made.tpt.tpe.typeConstructor.appliedTo(newTargs.map(_.tpe))
          tpd.New(classType, fun.symbol.asTerm, newArgs)
        case tpd.Select(_: tpd.New, _) => apply
        case method => lists.init.foldLeft(method.appliedToTypeTrees(newTargs))(tpd.Apply(_, _))
          .appliedToTermArgs(newArgs)
      }).withSpan(apply.span)
      // Not where the expected type has already said what the type parameter is, as `Box[Any]` does.
      def fits = pt.isInstanceOf[ProtoType] ||
        inContext(ctx.fresh.setExploreTyperState())(widened.tpe.widen <:< pt)
      if (stillHolds(poly, method, numbers.keySet, args, newTargs.map(_.tpe)) && fits) widened else apply
    }
  }

  // Whether what was not widened still fits with the new type arguments: the arguments of a parameter that only
  // mentions a widened type parameter, as `l: List[T]` or `h: () => T`, and the bounds of every type parameter.
  private def stillHolds(poly: PolyType, method: MethodType, widened: Set[Int], args: List[tpd.Tree],
      types: List[Type])(using Context): Boolean = {
    def mentionsWidened(formal: Type): Boolean = formal.existsPart {
      case ref: TypeParamRef => (ref.binder eq poly) && widened(ref.paramNum)
      case _ => false
    }
    def isListOfValues(arg: tpd.Tree): Boolean = arg match {
      case tpd.Typed(_: tpd.SeqLiteral, _) => true
      case _ => false
    }
    def isTypeParameter(formal: Type): Boolean = formal match {
      case ref: TypeParamRef => ref.binder eq poly
      case _ => false
    }
    inContext(ctx.fresh.setExploreTyperState()) {
      val argumentsFit = args.lazyZip(method.paramInfos).forall { (arg, formal) =>
        val taken = if (formal.isRepeatedParam) formal.argInfos.head else formal.widenExpr
        // The values of a parameter that is a widened type parameter itself have been converted, but not those of
        // a list that is spread into it, as `xs: _*`.
        val converted = isTypeParameter(taken) && (!formal.isRepeatedParam || isListOfValues(arg))
        if (converted || !mentionsWidened(formal)) true
        else arg.tpe.widenTermRefExpr <:< formal.substParams(poly, types).widenExpr
      }
      argumentsFit && poly.paramInfos.lazyZip(types).forall((bounds, tpe) =>
        bounds.substParams(poly, types).asInstanceOf[TypeBounds].contains(tpe))
    }
  }

  override def harmonize(trees: List[tpd.Tree])(using Context): List[tpd.Tree] = {
    def kept(tree: tpd.Tree): Boolean = tree.getAttachment(Scala2NumbersTyper.Kept).isDefined || (tree match {
      case caseDef: tpd.CaseDef @unchecked => kept(caseDef.body)
      case _ => false
    })
    if (trees.exists(kept)) trees
    else largestNumber(trees) match {
      case Some(number) if !ctx.isAfterTyper => trees.map(toNumber(_, number))
      case _ => super.harmonize(trees)
    }
  }
}

/**
 * Writes where each class stands in the source, for `Scala2ClassNames`: Scala 2 numbered the classes of one
 * name in the order in which they are written, and the class files do not say what that order is.
 */
private[dynamiccompiler] class ClassPositions extends Phase {
  override def phaseName: String = "obpClassPositions"

  protected def run(using Context): Unit = {
    val found = scala.collection.mutable.ListBuffer.empty[(String, Span)]
    val traverser = new tpd.TreeTraverser {
      override def traverse(tree: tpd.Tree)(using Context): Unit = {
        tree match {
          case definition: tpd.TypeDef if definition.symbol.isClass =>
            found += definition.symbol.fullName.mangledString.replace('.', '/') -> definition.span
          case _ =>
        }
        traverseChildren(tree)
      }
    }
    traverser.traverse(ctx.compilationUnit.tpdTree)
    // A companion object that the code does not write starts where its class does. Scala 2 put it after the class.
    val (objects, classes) = found.toList.partition { case (name, _) => name.endsWith("$") }
    val ends = classes.map { case (_, span) => span.start -> (span.end - 1) }.toMap
    val positions = classes.map { case (name, span) => name -> span.start } ++
      objects.map { case (name, span) => name -> ends.getOrElse(span.start, span.start) }
    val output = new java.io.PrintWriter(
      ctx.settings.outputDir.value.fileNamed(Scala2ClassNames.PositionsFile).output, false, java.nio.charset.StandardCharsets.UTF_8)
    try positions.foreach { case (name, position) => output.println(s"$name $position") } finally output.close()
  }
}

/** A compiler that types with `Scala2NumbersTyper`. */
private[dynamiccompiler] class Scala2NumbersCompiler extends Compiler {

  // Before the class files are written: the classes have their final names then, and their places still.
  override def backendPhases: List[List[Phase]] = List(new ClassPositions) :: super.backendPhases

  override def newRun(using Context): Run = {
    reset()
    new Run(this, ctx) {
      override def rootContext(using Context): Context =
        // Of two implicits for a contravariant type class, such as `Show[Any]` and `Show[Int]`, Scala 2 took the
        // one with the more specific type, which is `Show[Any]`, and Scala 3 takes the other.
        super.rootContext.fresh.setTyper(new Scala2NumbersTyper(0)).addMode(Mode.OldOverloadingResolution)
    }
  }
}

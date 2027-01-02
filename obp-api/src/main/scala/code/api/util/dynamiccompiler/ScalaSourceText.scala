package code.api.util.dynamiccompiler

import scala.annotation.tailrec
import scala.util.matching.Regex

/** Reads stored code as text, to decide how to compile it. Comments and literals are never changed. */
private[dynamiccompiler] object ScalaSourceText {

  // A `*` on a group takes a level of the stack for each character that the group matches, so a long string ends in a
  // StackOverflowError. A `*+` takes none, and it gives nothing back.
  private val TextLiteral: String = "\"(?:\\\\.|[^\"\\\\\\n])*+\""

  // Block comments, line comments, triple-quoted and ordinary strings, character literals and
  // names already in backticks. Everything between two matches is code.
  private val NotCode: Regex =
    ("(?s)/\\*.*?\\*/|//[^\\n]*|\"\"\".*?\"\"\"|" + TextLiteral + "|'(?:\\\\.|[^'\\\\\\n])'|`[^`\\n]*`").r

  private def mapCode(source: String)(transform: String => String): String = {
    val result = new StringBuilder
    var from = 0
    NotCode.findAllMatchIn(source).foreach { literal =>
      result.append(transform(source.substring(from, literal.start))).append(literal.matched)
      from = literal.end
    }
    result.append(transform(source.substring(from))).toString
  }

  private def codeOnly(source: String): String = NotCode.replaceAllIn(source, " ")

  // A line ending in `then`, `do` or `:`, or an `end` marker, is how Scala 3 opens or closes a block
  // without braces. Code written for Scala 2 has no reason to use them.
  private val IndentationSyntax: Regex =
    "(?m)(?:\\bthen|\\bdo|:)[ \\t]*$|^[ \\t]*end[ \\t]+(?:if|for|while|match|try|def|val|class|object|trait|given|new)\\b".r

  def usesIndentationSyntax(source: String): Boolean = IndentationSyntax.findFirstIn(codeOnly(source)).isDefined

  private val EarlyInitializer: Regex = "\\b(?:new|extends)\\s*\\{[^{}]*\\}\\s*with\\b".r

  def hasEarlyInitializer(source: String): Boolean = EarlyInitializer.findFirstIn(codeOnly(source)).isDefined

  // What stored code could use on the Scala 2 build and no setting or rewrite brings back.
  private val Removed: List[(Regex, String)] = List(
    "\\breflect\\s*\\.\\s*runtime\\b".r ->
      "of scala.reflect.runtime only TypeTag, typeOf and the name, arguments and base types of a type are left: name the fields in the code",
    "\\bnet\\s*\\.\\s*liftweb\\s*\\.\\s*mapper\\b".r ->
      "Lift Mapper was removed: use the methods of the entity, or a connector method")

  def removedLibraryHints(source: String): List[String] = {
    val code = codeOnly(source)
    Removed.collect { case (use, hint) if use.findFirstIn(code).isDefined => hint }
  }

  // `scala2reflect.runtime` stands in for it: see there what it has.
  private val RuntimeReflection: Regex =
    "(?<![\\w.$])(?:_root_\\s*\\.\\s*)?(?:scala\\s*\\.\\s*)?reflect\\s*\\.\\s*runtime\\b".r
  private val NewKeywordName: Regex = "(?<![\\w.$])(then|export)(?![\\w$])".r
  // `inline` at the start of a line and before an operator is a name. Before a word it is the modifier.
  private val InlineName: Regex = "(?m)(^[ \\t]*)inline(?=[ \\t]+[^\\w\\s$`(\\[{])".r
  private val AnonymousClass: Regex = "\\bnew(\\s*)\\{".r
  private val Existential: Regex =
    "([\\w.]+)\\[\\s*(\\w+)\\s*\\]\\s*forSome\\s*\\{\\s*type\\s+\\2\\s*\\}".r

  private val New: Regex = "(?<![\\w.$`])new(?![\\w$`])".r
  private val TypeName: Regex = "\\s*[\\w$.`]+".r
  private val With: Regex = "\\s*\\bwith\\b".r

  // The same text with comments and literals blanked, so that their brackets are not counted.
  private def blanked(source: String): String =
    NotCode.replaceAllIn(source, found => Regex.quoteReplacement(found.matched.replaceAll("[^\n]", "_")))

  // The position after the bracket that closes the one at `from`.
  private def closing(code: String, from: Int): Option[Int] = {
    var depth = 0
    var index = from
    while (index < code.length) {
      code.charAt(index) match {
        case '(' | '[' => depth += 1
        case ')' | ']' => depth -= 1; if (depth == 0) return Some(index + 1)
        case _ =>
      }
      index += 1
    }
    None
  }

  private def after(code: String, pattern: Regex, from: Int): Option[Int] =
    pattern.findPrefixMatchOf(code.substring(from)).map(found => from + found.end)

  private def nextVisible(code: String, from: Int): Int = code.indexWhere(c => !c.isWhitespace, from)

  // The position after a type name and the brackets that follow it on the same line.
  private def afterType(code: String, from: Int): Option[Int] = after(code, TypeName, from).map { end =>
    var position = end
    var more = true
    while (more) {
      val open = code.indexWhere(c => c != ' ' && c != '\t', position)
      val closed = if (open >= 0 && "([".contains(code.charAt(open))) closing(code, open) else None
      closed.foreach(position = _)
      more = closed.isDefined
    }
    position
  }

  // The position after the brace that closes the one at `from`.
  private def closingBrace(code: String, from: Int): Option[Int] = {
    var depth = 0
    var index = from
    while (index < code.length) {
      code.charAt(index) match {
        case '{' => depth += 1
        case '}' => depth -= 1; if (depth == 0) return Some(index + 1)
        case _ =>
      }
      index += 1
    }
    None
  }

  private val EarlyStart: Regex = "(?<![\\w.$`])(new|extends)\\s*\\{".r
  private val Definition: Regex = ("(?<![\\w.$`])(?:(?:final|sealed|abstract|private|protected|implicit|lazy|case)\\s+)*" +
    "(?:class|object|trait)(?![\\w$`])").r
  private val ValueOfVal: Regex =
    "(?<![\\w.$`])(?:lazy[ \\t]+)?(?:val|var)[ \\t]+[\\w$]+[ \\t]*=[ \\t]*$".r
  private val This: Regex = "(?<![\\w.$`])this(?![\\w$`])".r

  // The position after the types that follow `with`, and after the body where there is one.
  private def endOfParents(code: String, from: Int): Option[Int] = afterType(code, from).flatMap { end =>
    after(code, With, end) match {
      case Some(next) => endOfParents(code, next)
      case None =>
        val brace = nextVisible(code, end)
        if (brace >= 0 && code.charAt(brace) == '{' && code.substring(end, brace).count(_ == '\n') <= 1)
          closingBrace(code, brace)
        else Some(end)
    }
  }

  private val ClassName: Regex = "\\s*[\\w$]+".r
  private val Parameter: Regex = ("\\s*(?:implicit\\s+)?(?:(?:private|protected|final|override)(?:\\[[\\w$]+\\])?\\s+)*" +
    "(?:(?:val|var)\\s+)?([\\w$]+)\\s*:((?:=>|[^=])+?)(?:=(?!>).*)?").r
  private val TypeParameter: Regex = "\\s*[+\\-]?\\s*([\\w$]+).*".r

  // The parts between the commas that stand between two of them, not inside the brackets of one.
  private def listed(source: String, code: String, from: Int, to: Int): List[String] = {
    val commas = (from until to).filter(index => code.charAt(index) == ',' && {
      val before = code.substring(from, index)
      before.count("([".contains(_)) == before.count(")]".contains(_))
    })
    ((from - 1) +: commas).zip(commas :+ to).toList.map((start, end) => source.substring(start + 1, end).trim)
  }

  /** The type parameters of a class, as written, their names, and its lists of parameters with their types. */
  private case class Constructor(types: String, typeNames: List[String], lists: List[(Boolean, List[(String, String)])]) {
    def names: List[String] = typeNames ++ lists.flatMap(_._2.map(_._1))

    // The variance stays: a class with a covariant parameter cannot extend one where it is invariant.
    def declaredLists: String = lists.map((isImplicit, parameters) =>
      parameters.map((name, declaredType) => name + ": " + declaredType)
        .mkString(if (isImplicit) "(implicit " else "(", ", ", ")")).mkString

    def declared: String = types + declaredLists

    def typeArguments: String = if (typeNames.isEmpty) "" else typeNames.mkString("[", ", ", "]")

    // Repeated parameters are passed on as `xs*`, as they were taken.
    def arguments: String = lists.map((_, parameters) => parameters.map((name, declaredType) =>
      if (declaredType.endsWith("*")) name + "*" else name).mkString("(", ", ", ")")).mkString

    def passed: String = typeArguments + arguments
  }

  // The constructor of the class whose name stands at `from` and whose parents start at `to`.
  private def constructorBetween(source: String, code: String, from: Int, to: Int): Option[Constructor] = {
    @tailrec
    def lists(position: Int, found: List[(Boolean, List[(String, String)])]): Option[List[(Boolean, List[(String, String)])]] =
      if (code.substring(position, to).trim.isEmpty) Some(found.reverse)
      else {
        val open = nextVisible(code, position)
        closing(code, open).filter(close => code.charAt(open) == '(' && close <= to) match {
          case None => None
          case Some(close) =>
            val written = if (code.substring(open + 1, close - 1).trim.isEmpty) Nil else listed(source, code, open + 1, close - 1)
            val parameters = written.map {
              case Parameter(name, declaredType) => Some(name -> declaredType.trim)
              case _ => None
            }
            if (parameters.exists(_.isEmpty)) None
            else lists(close, (written.headOption.exists(_.startsWith("implicit ")) -> parameters.flatten) :: found)
        }
      }

    after(code, ClassName, from).flatMap { named =>
      val open = nextVisible(code, named)
      val typed = if (open >= 0 && open < to && code.charAt(open) == '[') closing(code, open) else None
      val typeNames = typed.toList.flatMap(close => listed(source, code, open + 1, close - 1)).collect {
        case TypeParameter(name) => name
      }
      lists(typed.getOrElse(named), Nil)
        .map(Constructor(typed.fold("")(source.substring(open, _)), typeNames, _))
    }
  }

  private def mentions(code: String, name: String): Boolean =
    ("(?<![\\w.$`])" + Regex.quote(name) + "(?![\\w$`])").r.findFirstIn(code).isDefined

  private val Declaration: Regex = "(?<![\\w.$`])(?:val|var|type)(?![\\w$`])".r
  private val EarlyValue: Regex =
    "(?<![\\w.$`])(override\\s+)?(val|var)\\s+([\\w$]+)\\s*(?::((?:=>|[^=])*+))?=(?![=>])".r

  // The same text with what stands inside brackets blanked.
  private def outermost(code: String): String = {
    var depth = 0
    code.map { character =>
      if ("}])".contains(character)) depth -= 1
      val kept = if (depth > 0 && character != '\n') '_' else character
      if ("{[(".contains(character)) depth += 1
      kept
    }
  }

  // The position after the types that follow `with`.
  private def endOfTypes(code: String, from: Int): Option[Int] =
    afterType(code, from).flatMap(end => after(code, With, end).fold(Option(end))(endOfTypes(code, _)))

  private val PatternValue: Regex = "(?<![\\w.$`])val\\s*\\((_*)\\)\\s*=(?![=>])".r
  private val PatternName: Regex = "\\s*([a-z_$][\\w$]*)\\s*".r
  private val TypeMember: Regex = "(?<![\\w.$`])type\\s+[\\w$]+[^;\n}]*".r
  private val Access: Regex = "(?<![\\w.$`])(?:private|protected)(?:\\[[\\w$]+\\])?\\s+(?=(?:override\\s+)?(?:val|var)\\s)".r
  private val SelfType: Regex = "\\s*[\\w$]+\\s*(?::[^=\n{}]*)?=>".r

  // The type that a `var` takes from a literal.
  private val Literals: List[(Regex, String)] = List(
    "-?\\d+".r -> "Int", "-?\\d+[lL]".r -> "Long", "-?\\d*\\.\\d+(?:[eE][+-]?\\d+)?[dD]?".r -> "Double",
    "true|false".r -> "Boolean", TextLiteral.r -> "String")

  private def literalType(source: String, from: Int): Option[String] = {
    val written = source.substring(from).takeWhile(c => c != ';' && c != '\n' && c != '}').trim
    Literals.collectFirst { case (literal, name) if literal.matches(written) => name }
  }

  /** A value of an early block: its name, how its parameter is declared, and where its name stands. */
  private case class EarlyParameter(name: String, declaration: Option[String])

  /**
   * The values of an early block as the parameters of a class, which are set before the constructor of its
   * superclass runs, so that the parents can be a class and a value can override one that a trait sets.
   *
   * @param block      the early block without its `override`s, to be the body of what holds the values
   * @param names      the names of the values
   * @param parameters their parameter declarations
   * @param parents    the parents of the class that is defined, which become those of the class with the parameters
   * @param typesEnd   where the parents end
   * @param types      the type members of the early block, which the class that is defined has as well
   */
  private case class EarlyValues(block: String, names: List[String], parameters: List[String], parents: String,
                                 typesEnd: Int, types: List[String]) {
    def taken: String = parameters.mkString("(", ", ", ")")
    def readFrom(holder: String): String = names.map(value => s"$holder.$value").mkString("(", ", ", ")")
  }

  // `holder` names the object or the instance that holds the values, in the type of a value that has none.
  private def earlyValues(source: String, code: String, open: Int, close: Int, parents: Int,
                          holder: String): Option[EarlyValues] = {
    val inside = outermost(code.substring(open + 1, close - 1))
    val values = EarlyValue.findAllMatchIn(inside).toList
    val patterns = PatternValue.findAllMatchIn(inside).toList
    val types = TypeMember.findAllMatchIn(inside).toList
      .map(found => source.substring(open + 1 + found.start, open + 1 + found.end).trim)
    // A declaration that is not read here cannot become a parameter.
    if (values.isEmpty && patterns.isEmpty || Declaration.findAllIn(inside).size != values.size + patterns.size + types.size) None
    else endOfTypes(code, parents).flatMap { typesEnd =>
      def written(found: Regex.Match, group: Int): String =
        source.substring(open + 1 + found.start(group), open + 1 + found.end(group))
      def accessOf(position: Int): String = {
        val before = inside.substring(0, position).replaceAll("override\\s+$", "")
        Access.findAllMatchIn(inside).find(_.end == before.length).fold("")(_ => "protected ")
      }
      val simple = values.map { found =>
        val value = found.group(3)
        val declaredType = Option(found.group(4)).map(_ => written(found, 4).trim)
        val modifier = accessOf(found.start) + Option(found.group(1)).fold("")(_ => "override ") + found.group(2)
        // The type of a `var` cannot be the one of the value that it starts with.
        val typed = declaredType.orElse(
          if (found.group(2) == "var") literalType(source, open + 1 + found.end) else Some(s"$holder.$value.type"))
        EarlyParameter(value, typed.map(declared => s"$modifier $value: $declared"))
      }
      val taken = patterns.flatMap { found =>
        written(found, 1).split(",").toList.map {
          case PatternName(name) if name != "_" => EarlyParameter(name, Some(s"val $name: $holder.$name.type"))
          case other => EarlyParameter(other, None)
        }
      }
      val parameters = simple ++ taken
      if (parameters.exists(_.declaration.isEmpty)) None
      else {
        // What holds the values has no parent, so nothing there can be an override. The class with the
        // parameters, and the body of an anonymous one, read them from there, so nothing there is private.
        val removed = (values.filter(_.group(1) != null).map(found => found.start(1) -> found.end(1)) ++
          Access.findAllMatchIn(inside).map(found => found.start -> found.end)).sortBy(-_._1)
        val block = removed.foldLeft(source.substring(open, close)) { case (text, (start, end)) =>
          text.substring(0, 1 + start) + text.substring(1 + end)
        }
        Some(EarlyValues(block, parameters.map(_.name), parameters.flatMap(_.declaration),
          source.substring(parents, typesEnd), typesEnd, types))
      }
    }
  }

  // The type members as a trait, to be a parent of the class that is defined, with what that adds to its parents.
  private def typeMembers(early: EarlyValues, name: String): (String, String) =
    if (early.types.isEmpty) ("", "")
    else (s"trait ${name}Types { ${early.types.mkString("; ")} }; ", s" with ${name}Types")

  /**
   * An early block of a `new` or an `object`, written as an object that holds its values and a class that
   * takes them as parameters. The result is the two definitions, how an instance of the class is named, and
   * where the parents end.
   */
  private def valuesAsParameters(source: String, code: String, open: Int, close: Int, parents: Int,
                                 name: String, modifier: String = ""): Option[(String, String, Int)] =
    earlyValues(source, code, open, close, parents, name).map { early =>
      val (typesTrait, mixed) = typeMembers(early, name)
      (s"object $name ${early.block}; $typesTrait${modifier}class ${name}Of${early.taken} extends ${early.parents.trim}$mixed",
        s"${name}Of${early.readFrom(name)}", early.typesEnd)
    }

  /**
   * An early block of a class. The values are held by an instance of a class that has the constructor of the
   * class that is defined, as far as they or its parents use it. The class with the parameters is made from
   * that instance by a second constructor, and the result is as for `valuesAsParameters`.
   */
  private def classValuesAsParameters(source: String, code: String, open: Int, close: Int, parents: Int,
                                      name: String, constructor: Option[Constructor]): Option[(String, String, Int)] = {
    val holder = name + "Held"
    earlyValues(source, code, open, close, parents, holder).map { early =>
      val used = constructor.filter(_.names.exists(mentions(code.substring(open, early.typesEnd), _)))
      def of(text: Constructor => String): String = used.fold("")(text)
      val held = s"$holder: $name${of(_.typeArguments)}"
      val (typesTrait, mixed) = typeMembers(early, name)
      val own = s"class $name${of(_.declared)} ${early.block}; $typesTrait"
      val parentsOf = s"extends ${early.parents.trim}$mixed"
      // Nothing can follow an implicit list, so with one the values come first.
      if (used.exists(_.lists.exists(_._1)))
        (own + s"abstract class ${name}Of${of(_.types)}(val $held)${early.taken}${of(_.declaredLists)} $parentsOf { " +
          s"def this($held, ${holder}Mark: Unit)${of(_.declaredLists)} = " +
          s"this($holder)${early.readFrom(holder)}${of(_.arguments)} }",
          s"${name}Of${of(_.typeArguments)}(new $name${of(_.passed)}, ())${of(_.arguments)}", early.typesEnd)
      else
        (own + s"abstract class ${name}Of${of(_.declared)}(val $held)${early.taken} $parentsOf { " +
          s"def this${if (used.exists(_.lists.nonEmpty)) of(_.declaredLists) else ""}($held, ${holder}Mark: Unit) = " +
          s"this${of(_.arguments)}($holder)${early.readFrom(holder)} }",
          s"${name}Of${of(_.passed)}(new $name${of(_.passed)}, ())", early.typesEnd)
    }
  }

  /**
   * An early block of a trait, written as the start of its body. Scala 2 set the values of such a block with
   * the trait itself, after the traits that it extends, so that those read them as not yet set.
   */
  private def valuesInBody(source: String, code: String, start: Int, open: Int, close: Int, parents: Int): Option[String] =
    endOfTypes(code, parents).map { typesEnd =>
      val values = source.substring(open + 1, close - 1).trim
      val head = source.substring(0, start) + "extends " + source.substring(parents, typesEnd).trim
      val brace = nextVisible(code, typesEnd)
      if (brace >= 0 && code.charAt(brace) == '{' && code.substring(typesEnd, brace).count(_ == '\n') <= 1) {
        // A self type stays the first thing of the body.
        val insert = after(code, SelfType, brace + 1).getOrElse(brace + 1)
        head + source.substring(typesEnd, insert) + " " + values + "; " + source.substring(insert)
      }
      else head + " { " + values + " }" + source.substring(typesEnd)
    }

  // The first early initializer written as a class of its own, named `name`, if it can be written that way.
  private def liftEarlyInitializer(source: String, name: String, asParameters: Boolean): Option[String] = {
    val code = blanked(source)
    EarlyStart.findAllMatchIn(code).flatMap { found =>
      val open = found.end - 1
      // Where an instance is the value of a `val`, the definitions go in front of that, so that the type of
      // the `val` still has the members that no parent declares.
      def instance(definitions: String, made: String, end: Int): String =
        ValueOfVal.findFirstMatchIn(code.substring(0, found.start)) match {
          case Some(value) =>
            source.substring(0, value.start) + definitions + source.substring(value.start, found.start) + made +
              source.substring(end)
          case None => source.substring(0, found.start) + "{ " + definitions + made + " }" + source.substring(end)
        }
      def lastDefinition = Definition.findAllMatchIn(code.substring(0, found.start)).toList.lastOption

      for {
        close <- closingBrace(code, open)
        parents <- after(code, With, close)
        // `this` in an early initializer is the object around it, which it would not be in a class.
        if This.findFirstIn(Access.replaceAllIn(code.substring(open, close), "")).isEmpty
        lifted <- if (lastDefinition.exists(definition => found.group(1) == "extends" && definition.matched.endsWith("trait")))
          valuesInBody(source, code, found.start, open, close, parents)
        else if (found.group(1) == "new") endOfParents(code, parents).flatMap { end =>
          if (asParameters) valuesAsParameters(source, code, open, close, parents, name).map {
            case (definitions, made, typesEnd) =>
              val body = source.substring(typesEnd, end).trim
              instance(definitions + (if (body.isEmpty) "" else " " + body) + "; ", "new " + made, end)
          }
          else Some(instance("class " + name + " " + source.substring(open, close) + "; ",
            "new " + name + source.substring(close, end), end))
        }
        else lastDefinition.flatMap { definition =>
          def constructor = constructorBetween(source, code, definition.end, found.start)
          if (asParameters) {
            // The body of what is defined can have members that its parents declare, so the class under it is abstract.
            val written =
              if (definition.matched.endsWith("object"))
                valuesAsParameters(source, code, open, close, parents, name, "abstract ")
              else if (definition.matched.endsWith("class"))
                classValuesAsParameters(source, code, open, close, parents, name, constructor)
              else None
            written.map { case (definitions, made, typesEnd) =>
              source.substring(0, definition.start) + definitions + "; " +
                source.substring(definition.start, found.start) + "extends " + made + source.substring(typesEnd)
            }
          }
          else {
            // Values that use a parameter of the class get the same parameters.
            val used = constructor.filter(_.names.exists(mentions(code.substring(open, close), _)))
            Some(source.substring(0, definition.start) + "class " + name + used.fold("")(_.declared) + " " +
              source.substring(open, close) + "; " + source.substring(definition.start, found.start) +
              "extends " + name + used.fold("")(_.passed) + source.substring(close))
          }
        }
      } yield lifted
    }.nextOption()
  }

  /**
   * Writes `new { val a = 1 } with T` as `{ class E { val a = 1 }; new E with T }`, and the same after
   * `extends`. The class is constructed before the traits, so its values are set when a trait reads them,
   * as Scala 2 set them. Where the values use the parameters of the class that is defined, the class of
   * the values gets the same ones. Where a parent is a class, or a value overrides one of a trait, the
   * result does not compile; with `asParameters` the values are written as parameters instead.
   */
  @scala.annotation.tailrec
  private def liftEarlyInitializers(source: String, asParameters: Boolean, count: Int = 1): String =
    liftEarlyInitializer(source, "obpEarly" + count, asParameters) match {
      case Some(lifted) => liftEarlyInitializers(lifted, asParameters, count + 1)
      case None => source
    }

  private val Extraction: Regex = "\\b(extract|extractOpt|extractOrElse)\\b|\\bread\\s*\\[".r
  // Words after which a statement cannot end, so that the next line belongs to it.
  private val OpenWords: Set[String] = ("abstract case catch class def do else extends final finally for forSome if " +
    "implicit import lazy match new object override package private protected return sealed then throw trait " +
    "try type val var while with yield").split(' ').toSet

  /**
   * Puts a `;` where Scala 2 ended a statement and Scala 3 does not: before a line that starts with `+`, `-`,
   * `!` or `~` and a space, or with a name in backticks and a space. Scala 3 joins such a line to the one
   * before it, so that `val b = a` with `- 1` under it gives one less than on Scala 2.
   *
   * The `;` goes after the last code of the line before, so no line and no column of the code moves. Inside
   * `(` and `[` Scala 2 joined the lines as well, and nothing is changed there.
   */
  def separateStatementLines(source: String): String = {
    val literals = NotCode.findAllMatchIn(source).toList
    // Comments as spaces, and each literal or name in backticks as letters, so that it counts as a value.
    val code = {
      val result = new StringBuilder(source)
      literals.foreach { found =>
        val filler = if (found.matched.startsWith("/")) ' ' else 'a'
        (found.start until found.end).filter(source.charAt(_) != '\n').foreach(result.setCharAt(_, filler))
      }
      result.toString
    }
    val backticked = literals.filter(_.matched.startsWith("`")).map(found => found.start -> found.end).toMap

    def startsStatement(position: Int): Boolean = {
      def spaceAt(index: Int) = index < source.length && (source.charAt(index) == ' ' || source.charAt(index) == '\t')
      backticked.get(position) match {
        case Some(end) => spaceAt(end)
        case None => "+-!~".contains(code.charAt(position)) && spaceAt(position + 1)
      }
    }

    // Whether the `)` at `close` ends the condition of an `if`, `while` or `for`, whose body follows.
    def closesCondition(close: Int): Boolean = {
      var depth = 0
      var index = close
      while (index >= 0) {
        if (code.charAt(index) == ')') depth += 1
        else if (code.charAt(index) == '(') {
          depth -= 1
          if (depth == 0) return Set("if", "while", "for").contains(wordBefore(index))
        }
        index -= 1
      }
      false
    }

    def isNamePart(c: Char) = c.isLetterOrDigit || c == '_' || c == '$'

    def wordBefore(end: Int): String = {
      val word = code.substring(0, end).reverse.dropWhile(_.isWhitespace).takeWhile(isNamePart)
      word.reverse
    }

    def canEndStatement(last: Int): Boolean = {
      val c = code.charAt(last)
      if (c == ')') !closesCondition(last)
      else if (c == ']' || c == '}') true
      else isNamePart(c) && !OpenWords.contains(wordBefore(last + 1))
    }

    var open = List.empty[Char]
    var last = -1
    var lineStart = true
    val places = List.newBuilder[Int]
    code.indices.foreach { index =>
      val c = code.charAt(index)
      if (c == '\n') lineStart = true
      else if (!c.isWhitespace) {
        if (lineStart && last >= 0 && !open.headOption.exists(bracket => bracket == '(' || bracket == '[') &&
          startsStatement(index) && canEndStatement(last)) places += last + 1
        lineStart = false
        if (c == '(' || c == '[' || c == '{') open = c :: open
        else if (c == ')' || c == ']' || c == '}') open = open.drop(1)
        last = index
      }
    }
    places.result().reverse.foldLeft(source)((text, place) => text.substring(0, place) + ";" + text.substring(place))
  }

  // The parameter types for which Scala 2 wrote a missing `()` itself: Unit, Any, and a type parameter,
  // which is taken to be a capital letter such as `T` or `A1`.
  private val MissingUnit: Regex = ("missing argument for parameter \\S+ of method (\\S+)(?: in (?:object|class) ([^\\s:]+))?: " +
    "\\((?:implicit |using )?\\S+: (?:Unit|Any|AnyVal|[A-Z]\\d?)\\)").r
  private val MissingCompanionMember: Regex = "value (tupled|curried) is not a member of object (?:[\\w$]+\\.)*([\\w$]+)".r

  /**
   * Writes what Scala 3 refuses with `messages` the way it accepts: `f()` as `f(())`, and `P.tupled` as
   * `identity(P.apply _).tupled`, which cannot be read as part of the line before. The same code comes back
   * when there is nothing to write differently.
   */
  def repair(source: String, messages: String): String = {
    val calls = MissingUnit.findAllMatchIn(messages).flatMap { found =>
      // `Full()` calls `apply` of `Full`, and it is `Full` that stands in the code.
      found.group(1) :: (if (found.group(1) == "apply") Option(found.group(2)).toList else Nil)
    }.toList.distinct
    val withArguments = calls.foldLeft(source) { (text, name) =>
      val call = ("(?<![\\w$])(?<!def )(" + Regex.quote(name) +
        "(?:[ \\t]*\\[(?:[^\\[\\]]|\\[[^\\[\\]]*\\])*\\])?[ \\t]*)\\(\\s*\\)").r
      mapCode(text)(code => call.replaceAllIn(code, "$1(())"))
    }
    MissingCompanionMember.findAllMatchIn(messages).map(found => found.group(1) -> found.group(2)).toList.distinct
      .foldLeft(withArguments) { case (text, (member, name)) =>
        val selection = ("(?<![\\w$.])((?:[\\w$]+\\.)*" + Regex.quote(name) + ")\\." + member + "(?![\\w$])").r
        mapCode(text)(code => selection.replaceAllIn(code, "_root_.scala.Predef.identity($1.apply _)." + member))
      }
  }

  private val Import: Regex = "(?m)(^|[;{])[ \\t]*(import\\b(?:[^;\\n{}]|\\{[^{}]*\\})*+)".r
  private val TypeAlias: Regex =
    "(?m)(^|[;{])[ \\t]*(type[ \\t]+\\w+(?:\\[[^\\]\\n]*\\])?[ \\t]*=[^;\\n{}]+)".r
  private val CaseClassName: Regex = "^case[ \\t]+class[ \\t]+(\\w+)".r
  private val CaseClass: Regex = "(?m)(^|[;{])[ \\t]*(case[ \\t]+class[ \\t]+\\w+)".r

  /**
   * Code that reads JSON into a case class needs the generic signature of the class, such as the `Q` of a
   * `List[Q]`. Scala 3 writes none for a class that is defined inside a method, where the templates put
   * stored code. This gives the code with such classes moved to its start, where they are members of the
   * object that wraps the code.
   *
   * Only a case class that has nothing but its parameters is moved. What it names can come from the method,
   * so the first of the results also moves the type aliases and repeats in front the imports that apply
   * where a class stood. The second moves the classes alone, for when an import or alias needs a value of
   * the method. None of the results compiles when a class itself uses such a value.
   *
   * With the results come the names of the classes that they move.
   */
  def liftCaseClasses(source: String): (Set[String], List[String]) = {
    val code = blanked(source)
    if (Extraction.findFirstIn(code).isEmpty) (Set.empty, Nil)
    else {
      def insideBlock(position: Int): Boolean =
        code.substring(0, position).count(_ == '{') > code.substring(0, position).count(_ == '}')

      // The end of the parameter lists, if nothing but the end of the statement follows them.
      def endOfDefinition(from: Int): Option[Int] = {
        var position = from
        var parameters = false
        var open = code.indexWhere(c => c != ' ' && c != '\t', position)
        while (open >= 0 && (code.charAt(open) == '(' || code.charAt(open) == '[')) {
          parameters = parameters || code.charAt(open) == '('
          closing(code, open) match {
            case Some(end) => position = end
            case None => return None
          }
          open = code.indexWhere(c => c != ' ' && c != '\t', position)
        }
        val next = code.indexWhere(c => !c.isWhitespace, position)
        val rest = code.substring(position).takeWhile(_ != '\n').trim
        val goesOn = next >= 0 && (code.charAt(next) == '{' ||
          List("extends", "derives").exists(word => code.startsWith(word, next)))
        // A comment at the end of the line is blanked to underscores.
        if (parameters && !goesOn && (rest.isEmpty || rest.startsWith(";") || rest.startsWith("}") || rest.forall(c => c == '_' || c == ' ')))
          Some(position)
        else None
      }

      val classes = CaseClass.findAllMatchIn(code)
        .filter(found => insideBlock(found.start(2)))
        .flatMap(found => endOfDefinition(found.end).map(found.start(2) -> _))
        .toList

      // The classes and aliases, moved to the start, and in the source the empty lines they leave.
      def moved(definitions: List[(Int, Int)], imports: List[String]): String = {
        val lifted = definitions.map { case (start, end) => source.substring(start, end) }
        val rest = definitions.reverse.foldLeft(source) { case (text, (start, end)) =>
          text.substring(0, start) + text.substring(start, end).replaceAll("[^\n]", " ") + text.substring(end)
        }
        (imports ++ lifted).mkString("", "\n", "\n") + rest
      }

      // Whether the block that `from` stands in is still open at `to`.
      def appliesAt(from: Int, to: Int): Boolean = from < to &&
        code.substring(from, to).scanLeft(0)((depth, c) => depth + (if (c == '{') 1 else if (c == '}') -1 else 0))
          .forall(_ >= 0)

      if (classes.isEmpty) (Set.empty, Nil)
      else {
        val aliases = TypeAlias.findAllMatchIn(code)
          .filter(found => insideBlock(found.start(2)))
          .map(found => found.start(2) -> found.end(2))
          .toList
        val imports = Import.findAllMatchIn(code)
          .filter(found => classes.exists { case (start, _) => appliesAt(found.start(2), start) })
          // On one line, so that `wrap` sees the whole of it as an import.
          .map(found => source.substring(found.start(2), found.end(2)).replaceAll("\\s*\\n\\s*", " "))
          .toList
        val names = classes.map { case (start, end) => source.substring(start, end) }
          .flatMap(definition => CaseClassName.findFirstMatchIn(definition).map(_.group(1)))
        (names.toSet, List(moved((classes ++ aliases).sortBy(_._1), imports), moved(classes, Nil)).distinct)
      }
    }
  }

  /**
   * Gives `new T { ... }`, with or without type arguments, constructor arguments and more traits, the
   * same Selectable as `new { ... }`, so that a member the body adds can still be called.
   */
  private def makeSelectable(source: String): String = {
    val code = blanked(source)

    // Where the types end and where the body opens. Scala 2 took a body that opens on the next line too.
    def bodyAfterTypes(from: Int): Option[(Int, Int)] = afterType(code, from).flatMap { end =>
      after(code, With, end) match {
        case Some(next) => bodyAfterTypes(next)
        case None =>
          val brace = nextVisible(code, end)
          if (brace >= 0 && code.charAt(brace) == '{' && code.substring(end, brace).count(_ == '\n') <= 1) Some(end -> brace)
          else None
      }
    }

    val places = New.findAllMatchIn(code).flatMap(found => bodyAfterTypes(found.end)).toList.distinct
    // From the last place to the first, so that the earlier positions stay right.
    places.sortBy(-_._1).foldLeft(source) { case (text, (end, brace)) =>
      // Scala 3 reads a brace on the next line as a block of its own, so it moves up; the lines stay.
      val onTheNextLine = text.substring(end, brace).contains('\n')
      val rest =
        if (onTheNextLine) " {" + text.substring(end, brace) + " " + text.substring(brace + 1)
        else text.substring(end)
      text.substring(0, end) + " with scala.reflect.Selectable" + rest
    }
  }

  /** Names what stands in for `scala.reflect.runtime`, which Scala 3 does not have. */
  def withRuntimeReflection(source: String): String = {
    val hasOwn = OwnReflect.findFirstIn(codeOnly(source)).isDefined
    mapCode(source)(RuntimeReflection.replaceAllIn(_, found =>
      if (hasOwn && !found.matched.contains("scala")) Regex.quoteReplacement(found.matched)
      else "_root_.code.api.util.dynamiccompiler.scala2reflect.runtime"))
  }

  // Code that gives the name `reflect` to something of its own means that by it.
  private val OwnReflect: Regex = "(?<![\\w.$`])(?:object|val|var|def)\\s+reflect(?![\\w$])".r

  /**
   * Rewrites what Scala 2 accepted and no Scala 3 setting does, keeping the order of what it does:
   * an early initializer, `then` and `export` used as names, a member added to an anonymous class, and the
   * simple form of an existential type.
   */
  def rewriteRemovedSyntax(source: String, earlyValuesAsParameters: Boolean = false): String =
    mapCode(makeSelectable(liftEarlyInitializers(source, earlyValuesAsParameters))) { code =>
      val named = InlineName.replaceAllIn(NewKeywordName.replaceAllIn(code, "`$1`"), "$1`inline`")
      val members = AnonymousClass.replaceAllIn(named, "new scala.reflect.Selectable$1{")
      Existential.replaceAllIn(members, "$1[?]")
    }
}

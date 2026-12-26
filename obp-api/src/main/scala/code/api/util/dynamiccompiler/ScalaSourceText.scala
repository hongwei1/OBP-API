package code.api.util.dynamiccompiler

import scala.util.matching.Regex

/** Reads stored code as text, to decide how to compile it. Comments and literals are never changed. */
private[dynamiccompiler] object ScalaSourceText {

  // Block comments, line comments, triple-quoted and ordinary strings, character literals and
  // names already in backticks. Everything between two matches is code.
  private val NotCode: Regex =
    "(?s)/\\*.*?\\*/|//[^\\n]*|\"\"\".*?\"\"\"|\"(?:\\\\.|[^\"\\\\\\n])*\"|'(?:\\\\.|[^'\\\\\\n])'|`[^`\\n]*`".r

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

  private val NewKeywordName: Regex = "(?<![\\w.$])(then|export)(?![\\w$])".r
  private val AnonymousClass: Regex = "\\bnew(\\s*)\\{".r
  private val Existential: Regex =
    "([\\w.]+)\\[\\s*(\\w+)\\s*\\]\\s*forSome\\s*\\{\\s*type\\s+\\2\\s*\\}".r

  private val New: Regex = "(?<![\\w.$`])new(?![\\w$`])".r
  private val TypeName: Regex = "\\s*[\\w$.`]+".r
  private val With: Regex = "\\s*\\bwith\\b".r

  /**
   * Gives `new T { ... }`, with or without type arguments, constructor arguments and more traits, the
   * same Selectable as `new { ... }`, so that a member the body adds can still be called.
   */
  private def makeSelectable(source: String): String = {
    // The same text with comments and literals blanked, so that their brackets are not counted.
    val code = NotCode.replaceAllIn(source, found => Regex.quoteReplacement(found.matched.replaceAll("[^\n]", "_")))

    def after(pattern: Regex, from: Int): Option[Int] =
      pattern.findPrefixMatchOf(code.substring(from)).map(found => from + found.end)

    def nextVisible(from: Int): Int = code.indexWhere(c => !c.isWhitespace, from)

    // The position after the bracket that closes the one at `from`.
    def closing(from: Int): Option[Int] = {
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

    // The position after a type name and the brackets that follow it on the same line.
    def afterType(from: Int): Option[Int] = after(TypeName, from).map { end =>
      var position = end
      var more = true
      while (more) {
        val open = code.indexWhere(c => c != ' ' && c != '\t', position)
        val closed = if (open >= 0 && "([".contains(code.charAt(open))) closing(open) else None
        closed.foreach(position = _)
        more = closed.isDefined
      }
      position
    }

    // Where the types end and where the body opens. Scala 2 took a body that opens on the next line too.
    def bodyAfterTypes(from: Int): Option[(Int, Int)] = afterType(from).flatMap { end =>
      after(With, end) match {
        case Some(next) => bodyAfterTypes(next)
        case None =>
          val brace = nextVisible(end)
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

  /**
   * Rewrites what Scala 2 accepted and no Scala 3 setting does, keeping every line where it is:
   * `then` and `export` used as names, a member added to an anonymous class, and the simple form of
   * an existential type. An early initializer is left alone, because no rewrite keeps the order in
   * which its values are set.
   */
  def rewriteRemovedSyntax(source: String): String =
    if (hasEarlyInitializer(source)) source
    else mapCode(makeSelectable(source)) { code =>
      val named = NewKeywordName.replaceAllIn(code, "`$1`")
      val members = AnonymousClass.replaceAllIn(named, "new scala.reflect.Selectable$1{")
      Existential.replaceAllIn(members, "$1[?]")
    }
}

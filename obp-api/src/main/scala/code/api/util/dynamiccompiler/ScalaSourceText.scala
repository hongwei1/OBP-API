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

  /**
   * Rewrites what Scala 2 accepted and no Scala 3 setting does, keeping every line where it is:
   * `then` and `export` used as names, a member added to an anonymous class, and the simple form of
   * an existential type. An early initializer is left alone, because no rewrite keeps the order in
   * which its values are set.
   */
  def rewriteRemovedSyntax(source: String): String =
    if (hasEarlyInitializer(source)) source
    else mapCode(source) { code =>
      val named = NewKeywordName.replaceAllIn(code, "`$1`")
      val members = AnonymousClass.replaceAllIn(named, "new scala.reflect.Selectable$1{")
      Existential.replaceAllIn(members, "$1[?]")
    }
}

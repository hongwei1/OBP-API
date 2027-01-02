package code.api.util.dynamiccompiler

import code.api.util.DynamicUtil
import code.util.Helper.MdcLoggable

import scala.annotation.tailrec
import scala.collection.mutable
import java.io.{ByteArrayInputStream, InputStream}
import java.net.{URI, URL, URLConnection, URLStreamHandler}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import scala.jdk.CollectionConverters._
import scala.util.control.NonFatal

/** A class loader that can name the classes it defines, so that every one of them can be inspected. */
trait DefinesClasses extends ClassLoader {
  def definedClassNames: List[String]
}

/**
 * Scala 3 implementation of [[DynamicScalaCompiler]], driving the compiler directly
 * (the compilers of [[ScalaCompilerPool]]) rather than through a REPL-style API - Scala 3 has no
 * ToolBox, and `scala.quoted.staging` compiles quotes rather than arbitrary source text.
 *
 * The shape of a `dotc` invocation is the CLI's: source file(s) in, `-classpath`/`-d` as
 * flags, a `Reporter` back. So each distinct source is wrapped as the body of a synthetic
 * top-level object, written to a temp source file, compiled to a temp output directory, then
 * loaded from memory by a class loader whose parent is the current thread's context classloader (so
 * the snippet can resolve obp-api's own classes, exactly like the classes it was compiled
 * alongside). `evaluate` calls the module's `result` method exactly once - that IS the
 * "evaluate the snippet" step, and it happens inside the cache's `computeIfAbsent`, matching
 * the contract in [[DynamicScalaCompiler]].
 *
 * The wrapping hoists only the snippet's top-level type definitions (`case class`, `class`,
 * `object`, `trait`, `enum`) out to be direct siblings of `result`; everything else - imports,
 * `val`/`def` bindings, and the trailing expression whose value the caller wants - stays
 * together inside `result`'s own body, in original order:
 *
 * {{{
 *   package obpdyn<random>; object DynCompiled_<n> {
 *     <hoisted type definitions, verbatim>
 *     def result: Any = {
 *       <everything else, verbatim, trailing expression last>
 *     }
 *   }
 * }}}
 *
 * The hoist (see `hoistTypeDefinitions`) exists because `json4s`'s `Reflector` refuses to
 * extract into a "case class defined in function bodies": a case class produced by
 * `JsonUtils.toCaseClasses` and consumed later in the same snippet (`DynamicUtil.toCaseObject`)
 * must be a genuine member of the wrapping object, not nested inside a block - a whole-snippet
 * `result: Any = { <code> }` wrap would put it exactly there. Everything else stays inside the
 * block deliberately: an `implicit val` with no explicit type (a very common shape here -
 * `implicit val formats = ...`) only type-checks without one when it is local, since Scala 3
 * requires an explicit result type on an implicit that is a class/object member.
 *
 * `result` is a `def`, not a `val`, so that a `return` inside a lambda the snippet defines
 * (a runtime-compiled dynamic-endpoint body legitimately does this - see
 * `code.api.dynamic.endpoint.helper.DynamicEndpointCodeGenerator`, and the non-local-return
 * recovery in `DynamicUtil.Sandbox.runInSandboxIO`) has a real enclosing method to target.
 * Wrapping in a `val` instead compiles to a *field* initializer with no enclosing method at
 * all, and such a `return` fails with "return outside method definition". Evaluating twice is
 * not a risk this creates: nothing here calls `result` more than the one time `evaluate` does.
 *
 * A snippet is compiled as Scala 3 first. If Scala 3 refuses it, it is compiled again with settings
 * that accept most Scala 2 syntax, because code stored in a database before OBP moved to Scala 3 has
 * to keep working. See [[DotcScalaCompiler.Scala2Compatible]].
 */
object DotcScalaCompiler extends DynamicScalaCompiler with MdcLoggable {

  // Keyed by source text: the same code always yields the same value, and dynamic endpoints
  // re-submit identical source on every request.
  private val compiled = new ConcurrentHashMap[String, Either[DynamicCompileFailure, Any]]()

  private val nextId = new AtomicLong(0)

  // The classpath this JVM was started with - the compiled snippet must resolve obp-api's
  // own classes (code.api.util.APIUtil, code.bankconnectors.Connector, ...), so it has to be
  // compiled against the same classpath obp-api itself is currently running with, not a
  // freshly-resolved one. Read once: it does not change for the lifetime of the JVM.
  private val runtimeClasspath: String = System.getProperty("java.class.path")

  // For each error the compiler searches the whole classpath for an import that would help. That takes
  // seconds, and much memory, for every run of a snippet that it refuses. The errors stay the same.
  private val NoImportSuggestions = "-Ximport-suggestion-timeout:0"

  /**
   * The settings a snippet is compiled with. `imports` are put in front of the code, and so are
   * `DynamicUtil.importStatements`, unless `builtIn` is false.
   */
  private case class Dialect(sourceVersion: String, imports: List[String] = Nil, indentation: Boolean = true,
                             builtIn: Boolean = true, scala2Numbers: Boolean = false, hoist: Boolean = true) {
    def options: List[String] = s"-source:$sourceVersion" :: (if (indentation) Nil else List("-no-indent"))
  }

  private val Scala3 = Dialect("3.3")

  // Scala 2 ignores indentation. Scala 3 reads an indented block without braces as one block, so
  // stored code can compile and give another result, for example two indented lines after an `if`.
  private val Scala3Braces = Dialect("3.3", indentation = false)

  // Accepts syntax that Scala 3 has dropped, such as `do ... while`, procedure syntax and symbol
  // literals. It is only for code that the Scala 3 settings refuse, because it refuses some Scala 3
  // syntax, such as `enum` and `given ... =`. Scala 2 also let any value be added to a String;
  // Scala 3 keeps that conversion but does not import it. The import names it next to everything else
  // in Predef, because an import of it alone would replace the usual import of Predef. It is a try of
  // its own, after the one without it.
  private val Scala2Compatible = List(
    Dialect("3.0-migration"),
    Dialect("3.0-migration", List("import scala.Predef.{any2stringadd, *}")))

  /** The command line of the compiler, without the output directory and the source file. */
  private def settings(dialect: Dialect): List[String] =
    List("-classpath", runtimeClasspath, "-deprecation", "-feature", NoImportSuggestions) ++ dialect.options

  /**
   * @param inPlace the same tries with the type definitions left where the code has them, for code in which
   *                one of them uses a `def` or `val` that stands beside it
   */
  private case class Attempts(groups: List[List[(String, Dialect)]], inPlace: List[List[(String, Dialect)]],
                              reported: (String, Dialect))

  /**
   * What to try, in order. The first one that compiles decides the meaning of the code, and each group is
   * tried as written and then with what `allowingScala2` adds, before the next group.
   *
   * The ABAC and endpoint templates of Scala 2 had none of `importStatements`, and what those bring can
   * change a result: with them `"abc"(1)` is a JSON lookup. So code that does not start with them is first
   * compiled without them, and only then with them, for code that was written on Scala 3 and uses them.
   * The messages for code that nothing accepts are those with them.
   */
  private def attempts(written: String): Attempts = {
    val code = ScalaSourceText.withRuntimeReflection(written)
    val scala3Layout = ScalaSourceText.usesIndentationSyntax(code)
    val startsWithThem = code.trim.startsWith(DynamicUtil.importStatements.trim)

    def groups(layout: Boolean): List[List[(String, Dialect)]] = {
      val dialects = (if (layout) List(Scala3) else List(Scala3Braces, Scala3)) ++ Scala2Compatible
      // Without layout, each text first with the lines that Scala 2 separated kept apart: it can compile
      // either way, with another result.
      val texts =
        if (layout) List(code)
        else List(code, ScalaSourceText.rewriteRemovedSyntax(code),
          ScalaSourceText.rewriteRemovedSyntax(code, earlyValuesAsParameters = true)).distinct
          .flatMap(text => List(ScalaSourceText.separateStatementLines(text), text)).distinct
      // Code with layout is Scala 3 code, so its numbers are typed as Scala 3 does.
      def tries(all: List[Dialect]) =
        texts.flatMap(text => all.map(dialect => text -> dialect.copy(scala2Numbers = !layout)))
      val without = if (startsWithThem) Nil else List(tries(dialects.map(_.copy(builtIn = false))))
      without :+ tries(dialects)
    }

    // Code can only look like Scala 3 layout, as with `then` used as a name at the end of a line, so it is
    // tried without the layout too when nothing accepts it with it.
    val all = if (scala3Layout) groups(layout = true) ++ groups(layout = false) else groups(layout = false)
    val reported = if (scala3Layout) Scala3 else Scala3Braces.copy(scala2Numbers = true)
    val inPlace =
      if (hoistTypeDefinitions(code)._1.isEmpty) Nil
      else all.map(_.map { case (text, dialect) => text -> dialect.copy(hoist = false) })
    Attempts(all, inPlace, code -> reported)
  }

  // Scala 2 let `==` and `!=` compare values of any two types. Scala 3 refuses some pairs, such as a
  // Char with a String in `name.exists(_ == "GET")`, and names them in its message. An instance of
  // CanEqual for such a pair allows the comparison again, with the result that Scala 2 gave.
  private val refusedComparison = """Values of types (\S+) and (\S+) cannot be compared""".r

  // Scala 2 also ran a call through a structural type, such as `x.size` with `x: { def size: Int }`. Scala 3
  // asks for an import, which is added where Scala 3 reads the code as Scala 2 did. The call goes through
  // `scala.reflect.Selectable`, which the allowlist refuses, as it refused Java reflection.
  private val refusedStructuralCall = "Required: Selectable | Dynamic"
  private val NotFound = "Not found:"
  private val StructuralCalls = "import scala.reflect.Selectable.reflectiveSelectable"

  /** The dialect with what allows what Scala 2 allowed and `messages` refuse, if there is such a thing. */
  private def allowingScala2(dialect: Dialect, messages: String): Option[Dialect] = {
    val pairs = refusedComparison.findAllMatchIn(messages).map(found => (found.group(1), found.group(2))).toList.distinct
    val instances = pairs.zipWithIndex.map { case ((left, right), index) =>
      s"implicit val obpComparison$index: scala.CanEqual[$left, $right] = scala.CanEqual.derived"
    }
    val readAsScala3 = dialect.sourceVersion == Scala3.sourceVersion && dialect.indentation
    val calls = if (!readAsScala3 && messages.contains(refusedStructuralCall)) List(StructuralCalls) else Nil
    val added = (calls ++ instances).filterNot(dialect.imports.contains)
    if (added.isEmpty) None else Some(dialect.copy(imports = dialect.imports ++ added))
  }

  /**
   * For a try that is refused: what the messages ask for is added or written differently, again as long as
   * that brings something new, and the first result that compiles is given. `tryIt` gives the messages of
   * a text that does not compile.
   */
  private def withAllowances[A](source: String, dialect: Dialect,
                                tryIt: (String, Dialect) => Either[String, A]): Option[(String, Dialect, A)] = {
    @tailrec
    def next(source: String, dialect: Dialect, messages: String, rounds: Int): Option[(String, Dialect, A)] = {
      val repaired = ScalaSourceText.repair(source, messages)
      val allowing = allowingScala2(dialect, messages).getOrElse(dialect)
      if (rounds == 0 || (repaired == source && allowing == dialect)) None
      else tryIt(repaired, allowing) match {
        case Right(result) => Some((repaired, allowing, result))
        case Left(further) => next(repaired, allowing, further, rounds - 1)
      }
    }
    tryIt(source, dialect).left.toOption.flatMap(next(source, dialect, _, 5))
  }

  /**
   * The tries ask about a text and dialect more than once: as written, then for what its messages ask to
   * be added, and last for the message to report. A run of the compiler gives the same result each time,
   * and takes seconds for code that is nested deeply, so what is refused is kept for the other askers.
   */
  private def keeping[A](run: (String, Dialect) => A)(refused: A => Boolean): (String, Dialect) => A = {
    val refusals = mutable.Map.empty[(String, Dialect), A]
    (text, dialect) => refusals.getOrElse(text -> dialect, {
      val result = run(text, dialect)
      if (refused(result)) refusals.update(text -> dialect, result)
      result
    })
  }

  // A refusal also says what the author of the code can do, where the messages of the compiler do not.
  private def withHint(code: String, message: String): String = {
    val earlyInitializer = Option.when(ScalaSourceText.hasEarlyInitializer(code))(
      "Scala 3 has no early initializer (`new { val x = ... } with T`): make `x` a parameter of the trait, or a lazy val")
    (message :: earlyInitializer.toList ++ ScalaSourceText.removedLibraryHints(code)).mkString("; ")
  }

  def cachedCount: Int = compiled.size()

  def compile(code: String): Either[DynamicCompileFailure, Any] = {
    logger.trace(s"DotcScalaCompiler cache size is ${compiled.size()}")
    compiled.computeIfAbsent(code, _ => compileAndEvaluate(code))
  }

  /**
   * Dry run: compile and report, evaluate nothing, cache nothing.
   *
   * It goes through the same wrapping/hoisting as `compileAndEvaluate` on purpose - the wrapper
   * object and the prepended imports change what compiles, so checking the bare snippet would
   * report errors the real compile never sees (and miss ones it does). The compiler positions
   * refer to the wrapped unit, so each reported line is moved back to the line of `code` it came
   * from, through the number each line carries as a trailing comment; a line that only exists in the wrapper is reported as 0.
   */
  def check(code: String): List[DynamicCompileDiagnostic] = {
    // The same tries as `compile`, so that both accept the same code.
    val Attempts(groups, inPlace, (source, dialect)) = attempts(code)
    val checkOnce = keeping(checkWith)(_.nonEmpty)
    def messages(source: String, dialect: Dialect): Either[String, Unit] = {
      val found = checkOnce(source, dialect)
      if (found.isEmpty) Right(()) else Left(found.map(_.message).mkString("; "))
    }
    def accepts(all: List[(String, Dialect)]) =
      all.exists { case (source, other) => checkOnce(source, other).isEmpty } ||
        all.exists { case (source, other) => withAllowances(source, other, messages).isDefined }
    def notFound = groups.flatten.exists { case (source, other) => checkOnce(source, other).exists(_.message.contains(NotFound)) }
    if (accepts(groups.flatten) || (notFound && accepts(inPlace.flatten))) Nil
    else checkOnce(source, dialect).map(diagnostic => diagnostic.copy(message = withHint(code, diagnostic.message)))
  }

  private def checkWith(code: String, dialect: Dialect): List[DynamicCompileDiagnostic] = {
    val wrapperName = s"DynCheck_${nextId.incrementAndGet()}"
    // Every line of the author's code carries its own number as a trailing comment, so a compiler
    // position can be traced back to the line it came from however the wrapper hoists and reorders.
    // The comment is at the end of the line, so no column moves. An empty line gets none: it ends an
    // expression, and with a comment on it the line would not be empty any more.
    val tagged = code.split("\n", -1).zipWithIndex.map { case (line, index) =>
      if (line.trim.isEmpty) line else s"$line //@L${index + 1}"
    }.mkString("\n")
    val packageName = newPackageName()
    val source = wrap(packageName, wrapperName, tagged, dialect)

    var workDir: Path = null
    try {
      workDir = Files.createTempDirectory("obp-dynamic-check")
      val srcDir = Files.createDirectory(workDir.resolve("src"))
      val outDir = Files.createDirectory(workDir.resolve("out"))
      val sourceFile = srcDir.resolve(s"$wrapperName.scala")
      Files.write(sourceFile, source.getBytes(StandardCharsets.UTF_8))

      val wrappedLines = source.split("\n", -1)
      val lineTag = """//@L(\d+)\s*$""".r.unanchored
      // The compiler's line numbers count from 0; the line reported is the 1-based line of `code`, or 0
      // for a line that belongs to the wrapper.
      def lineInCode(wrappedLine: Int): Int =
        if (wrappedLine < 0 || wrappedLine >= wrappedLines.length) 0
        else wrappedLines(wrappedLine) match {
          case lineTag(number) => number.toInt
          case _ => 0
        }

      ScalaCompilerPool.default.compile(settings(dialect), sourceFile, outDir, dialect.scala2Numbers).reverse.map { error =>
        val (line, column) = error.position.fold((0, 0)) { case (_, line, column) => (line, column + 1) }
        DynamicCompileDiagnostic(lineInCode(line), column, "ERROR", error.message.replace(s"$packageName.", ""))
      }
    } catch {
      case NonFatal(e) =>
        List(DynamicCompileDiagnostic(0, 0, "ERROR", Option(e.getMessage).getOrElse(e.toString)))
    } finally {
      if (workDir != null) deleteRecursively(workDir)
    }
  }

  private def compileAndEvaluate(code: String): Either[DynamicCompileFailure, Any] = {
    val Attempts(groups, inPlace, reported) = attempts(code)
    val (first, dialect) = groups.head.head
    val compileOnce = keeping(compileToClasses)(_.left.exists(_.cause.isEmpty))
    compileOnce(first, dialect) match {
      // A cause means that the compiler itself failed, which a second try would not change.
      case Left(refused) if refused.cause.isEmpty =>
        def asWritten(group: List[(String, Dialect)]) = group.iterator.filterNot(_ == (first -> dialect))
          .map { case (source, other) => (source, other, compileOnce(source, other)) }
          .collectFirst { case (source, other, Right(classes)) => (source, other, classes) }
        def allowed(group: List[(String, Dialect)]) = group.iterator.flatMap { case (source, other) =>
          withAllowances(source, other, (text, dialect) => compileOnce(text, dialect).left.map(_.message))
        }.nextOption()
        def notFound = groups.flatten.exists { case (source, other) =>
          compileOnce(source, other).left.exists(_.message.contains(NotFound))
        }
        // An iterator, so that a later try is compiled only when the ones before it refuse.
        (groups.iterator ++ (if (notFound) inPlace else Nil).iterator)
          .flatMap(group => asWritten(group).orElse(allowed(group))).nextOption() match {
          case Some((source, other, classes)) =>
            if (source != code || other.imports.nonEmpty || Scala2Compatible.exists(_.sourceVersion == other.sourceVersion))
              logger.warn(s"Stored code compiled only in Scala 2 compatibility mode; please rewrite it for Scala 3. " +
                s"Scala 3 says: ${refused.message}")
            evaluate(withExtractableClasses(source, other, classes))
          case None =>
            val failure = compileOnce(reported._1, reported._2).left.getOrElse(refused)
            Left(failure.copy(message = withHint(code, failure.message)))
        }
      case Left(failure) => Left(failure)
      case Right(classes) => evaluate(withExtractableClasses(first, dialect, classes))
    }
  }

  // Code that compiles can still fail when it runs: see `ScalaSourceText.liftCaseClasses`.
  private def withExtractableClasses(code: String, dialect: Dialect, classes: CompiledClasses): CompiledClasses = {
    // Where the type definitions are left in place, all of the code is one block.
    val (moved, sources) = ScalaSourceText.liftCaseClasses(if (dialect.hoist) code else s"locally {\n$code\n}")
    sources.iterator.flatMap(lifted => compileToClasses(lifted, dialect.copy(hoist = true)).toOption).nextOption()
      .fold(classes)(lifted => lifted.copy(moved = moved.map(name => s"${lifted.wrapperName.replace('.', '/')}$$$name")))
  }

  /** What the compiler wrote, by path relative to its output directory, e.g. `DynCompiled_1$.class`. */
  private case class CompiledClasses(wrapperName: String, files: Map[String, Array[Byte]],
                                     moved: Set[String] = Set.empty)

  private def readFiles(directory: Path): Map[String, Array[Byte]] = {
    val walk = Files.walk(directory)
    try {
      walk.filter(Files.isRegularFile(_)).iterator().asScala
        .map(file => directory.relativize(file).toString.replace(java.io.File.separatorChar, '/') -> Files.readAllBytes(file))
        .toMap
    } finally walk.close()
  }

  // Serves the compiled classes from memory, both to the JVM and to whatever reads them as resources
  // (json4s reflection, the dependency scan), so nothing has to stay on disk.
  private class CompiledClassLoader(files: Map[String, Array[Byte]], parent: ClassLoader)
    extends ClassLoader(parent) with DefinesClasses {

    override def definedClassNames: List[String] =
      files.keys.toList.filter(_.endsWith(".class")).map(_.stripSuffix(".class").replace('/', '.'))

    override protected def findClass(name: String): Class[_] =
      files.get(name.replace('.', '/') + ".class") match {
        case Some(bytes) => defineClass(name, bytes, 0, bytes.length)
        case None => throw new ClassNotFoundException(name)
      }

    override protected def findResource(name: String): URL =
      files.get(name).map { bytes =>
        URL.of(new URI("memory", null, s"/$name", null), new URLStreamHandler {
          override protected def openConnection(url: URL): URLConnection = new URLConnection(url) {
            override def connect(): Unit = ()
            override def getInputStream: InputStream = new ByteArrayInputStream(bytes)
            override def getContentLengthLong: Long = bytes.length.toLong
          }
        })
      }.orNull

    override protected def findResources(name: String): java.util.Enumeration[URL] =
      java.util.Collections.enumeration(Option(findResource(name)).toList.asJava)
  }

  // A compiler is used again for other code, and it keeps what an earlier run defined in a package. So
  // every run gets a package of its own, which also holds whatever code puts outside its wrapper object.
  // The name is random, so that other code cannot name it.
  private def newPackageName(): String = "obpdyn" + UUID.randomUUID().toString.replace("-", "")

  private def wrap(packageName: String, wrapperName: String, code: String, dialect: Dialect): String = {
    // Without `importStatements` there are still the json4s conversions of a JValue, such as
    // `jValue.extract[T]`: Scala 2 found them without an import, and Scala 3 does not.
    val imports =
      if (dialect.builtIn) DynamicUtil.importStatements
      else "import org.json4s.{jvalue2extractable, jvalue2monadic, jvalue2readerSyntax}"
    val (hoisted, kept) = if (dialect.hoist) parts(code) else (Nil, List(code))
    val (_, builtIn) = parts(imports)
    // A type of the code stands in the wrapper object, outside `result`. The imports that the code starts
    // with have to be outside that object: the type can then use them, and it hides an imported name, as
    // it did in Scala 2. Code that defines no type keeps every import in `result`.
    val (outer, inner) =
      if (hoisted.isEmpty) (Nil, builtIn ++ dialect.imports ++ kept)
      else {
        val (leading, rest) = kept.span(isImport)
        val (added, definitions) = dialect.imports.partition(_ == StructuralCalls)
        (builtIn ++ added ++ leading, definitions ++ rest)
      }
    // The package clause shares its line, so that it moves no line of the wrapped code.
    s"""package $packageName; ${outer.mkString("\n")}
       |object $wrapperName {
       |${hoisted.mkString("\n")}
       |  def result: Any = {
       |${inner.mkString("\n")}
       |  }
       |}
       |""".stripMargin
  }

  private def compileToClasses(code: String, dialect: Dialect): Either[DynamicCompileFailure, CompiledClasses] = {
    val wrapperName = s"DynCompiled_${nextId.incrementAndGet()}"
    val packageName = newPackageName()
    val source = wrap(packageName, wrapperName, code, dialect)

    var workDir: Path = null
    try {
      workDir = Files.createTempDirectory("obp-dynamic-compile")
      val srcDir = Files.createDirectory(workDir.resolve("src"))
      val outDir = Files.createDirectory(workDir.resolve("out"))
      val sourceFile = srcDir.resolve(s"$wrapperName.scala")
      Files.write(sourceFile, source.getBytes(StandardCharsets.UTF_8))

      val errors = ScalaCompilerPool.default.compile(settings(dialect), sourceFile, outDir, dialect.scala2Numbers)

      if (errors.nonEmpty) {
        Left(DynamicCompileFailure(formatErrors(errors).replace(s"$packageName.", ""), None))
      } else {
        Right(CompiledClasses(s"$packageName.$wrapperName", if (dialect.hoist) asWritten(readFiles(outDir), code, source, wrapperName) else readFiles(outDir)))
      }
    } catch {
      case NonFatal(e) => Left(DynamicCompileFailure(e.getMessage, Some(e)))
    } finally {
      if (workDir != null) deleteRecursively(workDir)
    }
  }

  // The texts of `hoistTypeDefinitions`, without where they stand.
  private def parts(code: String): (List[String], List[String]) = {
    val (hoisted, kept) = hoistTypeDefinitions(code)
    (hoisted.map(_._2), kept.map(_._2))
  }

  /**
   * The compiled files with the places of the classes as they are in `code`: the compiler saw `source`, in
   * which the type definitions of the code stand before its other statements.
   */
  private def asWritten(files: Map[String, Array[Byte]], code: String, source: String,
                        wrapperName: String): Map[String, Array[Byte]] =
    files.get(Scala2ClassNames.PositionsFile).fold(files) { written =>
      val (hoisted, kept) = hoistTypeDefinitions(code)
      // The type definitions are the first thing in the wrapper object, and the other statements the last.
      val definitions = hoisted.scanLeft((source.indexOf(s"object $wrapperName {"), 0, 0)) {
        case ((from, _, length), (start, text)) => (source.indexOf(text, from + length), start, text.length)
      }.tail
      val statements = kept.scanRight((source.length, 0, 0)) {
        case ((start, text), (before, _, _)) => (source.lastIndexOf(text, before - text.length), start, text.length)
      }.init
      val found = definitions ++ statements
      def inCode(position: Int): Int = found.collectFirst {
        case (at, start, length) if position >= at && position < at + length => start + position - at
      }.getOrElse(position)
      val moved = new String(written, StandardCharsets.UTF_8).linesIterator.map { line =>
        val Array(name, position) = line.split(' ')
        s"$name ${inCode(position.toInt)}"
      }.mkString("\n")
      files.updated(Scala2ClassNames.PositionsFile, moved.getBytes(StandardCharsets.UTF_8))
    }

  // Only these introduce a class file `json4s`'s `Reflector` (or ordinary reflection) might
  // need to see as a proper named member rather than a local class - a plain `val`/`def`/
  // `import`, or the trailing expression, has no such requirement and is left where a naive
  // whole-snippet wrap would have put it: inside `result`'s own block.
  private val typeDefKeywords = Set("case class", "case object", "class", "object", "trait", "enum", "type")

  private val modifierKeywords =
    Set("private", "protected", "implicit", "final", "sealed", "abstract", "lazy", "override")

  private def isTypeDefinition(statement: String): Boolean = {
    var rest = statement.trim
    var strippedAModifier = true
    while (strippedAModifier) {
      strippedAModifier = false
      val keyword = modifierKeywords.find(k => rest.startsWith(k) && rest.drop(k.length).headOption.exists(_.isWhitespace))
      keyword.foreach { k => rest = rest.drop(k.length).trim; strippedAModifier = true }
    }
    typeDefKeywords.exists(k => rest.startsWith(k) && rest.drop(k.length).headOption.forall(c => c.isWhitespace || c == '['))
  }

  private def isImport(statement: String): Boolean =
    statement.split(";").map(_.trim).forall(part => part.isEmpty || part.startsWith("//") || part.startsWith("import "))

  private val lineTag = """//@L\d+""".r

  /**
   * A line that starts with a type definition can go on with another statement after a `;`, such as
   * `case class Half(n: Int); Half(2).n`. Only the type definitions are to be hoisted, not what follows
   * them. `semicolons` are the positions in `code` of the semicolons outside all brackets, strings and
   * comments. Each part of a divided line keeps the number that `check` wrote at the end of the line.
   */
  private def divide(code: String, start: Int, end: Int, semicolons: List[Int]): (String, Option[String]) = {
    val cut = semicolons.filter(position => position >= start && position < end).find { position =>
      val rest = code.substring(position + 1, end).trim
      rest.nonEmpty && !rest.startsWith("//") && !rest.startsWith(";") && !isTypeDefinition(rest)
    }
    cut.fold((code.substring(start, end), Option.empty[String])) { position =>
      val rest = code.substring(position + 1, end)
      val tag = lineTag.findFirstIn(rest).fold("")(number => s" $number")
      (code.substring(start, position) + tag, Some(rest))
    }
  }

  /**
   * Splits `code` into the top-level type definitions it contains (hoisted out, so they end
   * up as siblings of `result` rather than nested inside its block) and everything else
   * (kept, in original relative order, to go inside `result`'s block).
   *
   * This is a lightweight scan, not a real parser: it tracks bracket/brace/paren depth and
   * string/comment state well enough for the shapes this compiler actually receives (import
   * lines, `case class`/`def`/`val` definitions each on their own line(s), and a trailing
   * expression or multi-line lambda) - not full Scala grammar. A line is only considered a
   * fresh top-level statement boundary when it starts at bracket depth 0 outside any string
   * or comment; a line starting with `.` is treated as a continuation of the previous
   * statement (a chained call split across lines), the one multi-line-expression shape these
   * snippets are known to use.
   */
  private def hoistTypeDefinitions(code: String): (List[(Int, String)], List[(Int, String)]) = {
    val n = code.length
    var i = 0
    var depth = 0
    var inLineComment = false
    var inBlockComment = false
    var blockCommentDepth = 0
    var inTripleQuote = false
    var inString = false
    var inChar = false
    val boundaries = scala.collection.mutable.ListBuffer(0)
    val semicolons = scala.collection.mutable.ListBuffer.empty[Int]

    while (i < n) {
      val c = code.charAt(i)
      if (c == '\n') {
        inLineComment = false
        if (depth == 0 && !inBlockComment && !inString && !inTripleQuote && !inChar) {
          val nextLineStart = i + 1
          var j = nextLineStart
          while (j < n && code.charAt(j) != '\n') j += 1
          val nextLine = code.substring(nextLineStart, j).trim
          if (nextLine.nonEmpty && !nextLine.startsWith("//") && !nextLine.startsWith("."))
            boundaries += nextLineStart
        }
        i += 1
      } else if (inLineComment) {
        i += 1
      } else if (inBlockComment) {
        if (c == '*' && i + 1 < n && code.charAt(i + 1) == '/') {
          blockCommentDepth -= 1
          if (blockCommentDepth == 0) inBlockComment = false
          i += 2
        } else if (c == '/' && i + 1 < n && code.charAt(i + 1) == '*') {
          blockCommentDepth += 1
          i += 2
        } else i += 1
      } else if (inTripleQuote) {
        if (code.startsWith("\"\"\"", i)) { inTripleQuote = false; i += 3 }
        else i += 1
      } else if (inString) {
        if (c == '\\') i += 2
        else if (c == '"') { inString = false; i += 1 }
        else i += 1
      } else if (inChar) {
        if (c == '\\') i += 2
        else if (c == '\'') { inChar = false; i += 1 }
        else i += 1
      } else if (c == '/' && i + 1 < n && code.charAt(i + 1) == '/') {
        inLineComment = true; i += 2
      } else if (c == '/' && i + 1 < n && code.charAt(i + 1) == '*') {
        inBlockComment = true; blockCommentDepth = 1; i += 2
      } else if (code.startsWith("\"\"\"", i)) {
        inTripleQuote = true; i += 3
      } else if (c == '"') {
        inString = true; i += 1
      } else if (c == '\'') {
        inChar = true; i += 1
      } else if (c == '{' || c == '(' || c == '[') {
        depth += 1; i += 1
      } else if (c == '}' || c == ')' || c == ']') {
        depth -= 1; i += 1
      } else {
        if (c == ';' && depth == 0) semicolons += i
        i += 1
      }
    }

    val offsets = boundaries.distinct.sorted.toList
    val statements = offsets.zip(offsets.drop(1) :+ n)

    // Each with the position in `code` at which it starts.
    val hoisted = scala.collection.mutable.ListBuffer.empty[(Int, String)]
    val kept = scala.collection.mutable.ListBuffer.empty[(Int, String)]
    statements.foreach { case (start, end) =>
      val statement = code.substring(start, end)
      if (statement.trim.nonEmpty) {
        if (isTypeDefinition(statement)) {
          val (definitions, rest) = divide(code, start, end, semicolons.toList)
          hoisted += start -> definitions
          rest.foreach(text => kept += (end - text.length) -> text)
        } else kept += start -> statement
      }
    }
    (hoisted.toList, kept.toList)
  }

  private def formatErrors(errors: List[ScalaCompilerError]): String =
    errors.map { error =>
      val prefix = error.position.fold("") { case (source, line, _) => s"$source:${line + 1}: " }
      prefix + error.message
    }.mkString("; ")

  // Loads the compiled module and calls its `result` method exactly once - that call is
  // where the wrapped snippet's body (including its trailing expression) actually executes,
  // so a `Throwable` from it is an evaluation-time failure of the snippet's own logic, not a
  // compile error, and must carry its cause. `InvocationTargetException` is the expected
  // shape (`result` is a `def`, invoked through reflection); `ExceptionInInitializerError` is
  // kept as a safety net in case merely loading/constructing the module itself ever fails.
  //
  // The returned value keeps the loader, and with it the class bytes, alive: a class referenced
  // only inside a closure's body may not be linked until long after this method returns. Both are
  // collected together with the value.
  private def evaluate(classes: CompiledClasses): Either[DynamicCompileFailure, Any] = {
    try {
      val parent = Thread.currentThread().getContextClassLoader
      val loader = new CompiledClassLoader(Scala2ClassNames(classes.files, classes.moved), parent)
      val moduleClass = Class.forName(s"${classes.wrapperName}$$", true, loader)
      val moduleInstance = moduleClass.getField("MODULE$").get(null)
      val resultMethod = moduleClass.getMethod("result")
      resultMethod.setAccessible(true)
      Right(resultMethod.invoke(moduleInstance))
    } catch {
      case e: ExceptionInInitializerError =>
        val cause = if (e.getCause != null) e.getCause else e
        Left(DynamicCompileFailure(cause.getMessage, Some(cause)))
      case e: java.lang.reflect.InvocationTargetException =>
        val cause = if (e.getCause != null) e.getCause else e
        Left(DynamicCompileFailure(cause.getMessage, Some(cause)))
      case NonFatal(e) =>
        Left(DynamicCompileFailure(e.getMessage, Some(e)))
    }
  }

  private def deleteRecursively(path: Path): Unit =
    try {
      val walk = Files.walk(path)
      try walk.sorted(java.util.Comparator.reverseOrder[Path]()).forEach(p => Files.deleteIfExists(p))
      finally walk.close()
    } catch {
      case NonFatal(e) => logger.warn(s"Could not delete the compiler output $path", e)
    }
}

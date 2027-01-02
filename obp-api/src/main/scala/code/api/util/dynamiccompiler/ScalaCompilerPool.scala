package code.api.util.dynamiccompiler

import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.{ConcurrentLinkedDeque, ExecutionException, Future, LinkedBlockingQueue, Semaphore, ThreadFactory, ThreadPoolExecutor, TimeUnit}
import scala.collection.mutable
import scala.concurrent.duration.{DurationInt, FiniteDuration}

import dotty.tools.dotc.{Compiler, Driver}
import dotty.tools.dotc.core.Contexts.Context
import dotty.tools.dotc.reporting.StoreReporter
import dotty.tools.io.{AbstractFile, Directory, PlainDirectory}

/** An error of the compiler: the source it is in with the line and column, both from 0, and its message. */
case class ScalaCompilerError(position: Option[(String, Int, Int)], message: String)

/**
 * Keeps Scala 3 compilers and uses them again, as the REPL does. A new compiler reads the classpath and
 * the symbols of everything a snippet imports before it can compile one line, which makes compiling
 * several times slower than with a compiler that has read them already.
 *
 * A compiler may only ever be used by the thread that made it, so there are `size` threads, each with
 * its own compilers, one for each list of settings and way of typing numbers. A caller waits for a free one. The thread that was
 * used last is used first, so that code compiled one snippet at a time needs one compiler only.
 *
 * A compiler keeps something of every run, so it is replaced after `runsPerCompiler` runs, and after a
 * run that threw. A thread that had nothing to do for `idleTime` ends, which frees its compilers.
 */
class ScalaCompilerPool(size: Int, runsPerCompiler: Int, idleTime: FiniteDuration) {

  private val created = new AtomicInteger(0)

  /** How many compilers have been made so far. */
  def compilersCreated: Int = created.get()

  private val compiled = new AtomicInteger(0)

  /** How many sources have been compiled so far. */
  def sourcesCompiled: Int = compiled.get()

  private class WarmCompiler(settings: List[String], scala2Numbers: Boolean) extends Driver {
    override protected def sourcesRequired: Boolean = false

    private val (base: Context, compiler: Compiler) = {
      val context = setup(settings.toArray, initCtx.fresh)
        .getOrElse(throw new IllegalArgumentException(s"The compiler refuses the settings $settings"))._2
      context.initialize()(using context)
      (context, if (scala2Numbers) new Scala2NumbersCompiler else newCompiler(using context))
    }
    var runs = 0

    def run(source: Path, outputDirectory: Path): List[ScalaCompilerError] = {
      val reporter = new StoreReporter(null)
      val context = base.fresh.setReporter(reporter)
      context.setSetting(context.settings.outputDir, new PlainDirectory(Directory(outputDirectory.toString)))
      doCompile(compiler, List(AbstractFile.getFile(source.toString)))(using context)
      // The messages are read here: reading one may use the compiler.
      reporter.allErrors.map { error =>
        // The Java-facing interfaces need no compiler context, unlike `Diagnostic.pos`.
        val diagnostic: dotty.tools.dotc.interfaces.Diagnostic = error
        val position = diagnostic.position()
        ScalaCompilerError(
          if (position.isPresent) Some((position.get().source().name(), position.get().line(), position.get().column()))
          else None,
          diagnostic.message())
      }
    }
  }

  // The compiler recurses deeply over deeply nested code, so its threads get a large stack.
  private val threadFactory: ThreadFactory = { (task: Runnable) =>
    val thread = new Thread(null, task, "obp-scala-compiler", 16L * 1024 * 1024, false)
    thread.setDaemon(true)
    thread.setContextClassLoader(classOf[ScalaCompilerPool].getClassLoader)
    thread
  }

  private class Worker {
    // Held by the thread, so that they are freed when the thread ends.
    private val compilers = new ThreadLocal[mutable.Map[(List[String], Boolean), WarmCompiler]] {
      override def initialValue(): mutable.Map[(List[String], Boolean), WarmCompiler] = mutable.Map.empty
    }

    private val thread = new ThreadPoolExecutor(1, 1, idleTime.toMillis, TimeUnit.MILLISECONDS,
      new LinkedBlockingQueue[Runnable](), threadFactory)
    thread.allowCoreThreadTimeOut(true)

    def compile(settings: List[String], source: Path, outputDirectory: Path,
                scala2Numbers: Boolean): Future[List[ScalaCompilerError]] =
      thread.submit { () =>
        val own = compilers.get()
        var succeeded = false
        try {
          val key = (settings, scala2Numbers)
          val compiler = own.getOrElseUpdate(key, { created.incrementAndGet(); new WarmCompiler(settings, scala2Numbers) })
          val errors = compiler.run(source, outputDirectory)
          compiler.runs += 1
          succeeded = compiler.runs < runsPerCompiler
          errors
        } finally if (!succeeded) { own.remove((settings, scala2Numbers)); () }
      }
  }

  private val free = new ConcurrentLinkedDeque[Worker]()
  (1 to size).foreach(_ => free.add(new Worker))
  private val permits = new Semaphore(size, true)

  /**
   * Compiles one source file into `outputDirectory` and returns the errors, newest first. `settings` are
   * the command line settings without `-d` and without source files. With `scala2Numbers`, numbers of
   * different types get the largest of them, see `Scala2NumbersTyper`.
   */
  def compile(settings: List[String], source: Path, outputDirectory: Path,
              scala2Numbers: Boolean = false): List[ScalaCompilerError] = {
    compiled.incrementAndGet()
    permits.acquireUninterruptibly()
    try {
      val worker = free.pollFirst()
      try await(worker.compile(settings, source, outputDirectory, scala2Numbers))
      finally free.addFirst(worker)
    } finally permits.release()
  }

  // Compiling is not stopped by an interrupt of the caller; the interrupt is kept for the caller to see.
  private def await[A](result: Future[A]): A = {
    var interrupted = false
    try {
      var value: Option[A] = None
      while (value.isEmpty)
        try value = Some(result.get())
        catch {
          case _: InterruptedException => interrupted = true
          case e: ExecutionException => throw e.getCause
        }
      value.get
    } finally if (interrupted) Thread.currentThread().interrupt()
  }
}

object ScalaCompilerPool {
  lazy val default = new ScalaCompilerPool(Runtime.getRuntime.availableProcessors, 100, 10.minutes)
}

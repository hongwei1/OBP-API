package code.api.util.dynamiccompiler

import java.util.concurrent.{ConcurrentHashMap, ConcurrentLinkedQueue, Semaphore}

import dotty.tools.dotc.{Compiler, Driver}
import dotty.tools.dotc.core.Contexts.Context
import dotty.tools.dotc.reporting.{Reporter, StoreReporter}
import dotty.tools.io.{AbstractFile, Directory, PlainDirectory}

/** Three ways to run the compiler, chosen by MODE. */
object CompilerRuns {
  private val mode = sys.env.getOrElse("MODE", "current")
  private val gate = new Semaphore(Runtime.getRuntime.availableProcessors, true)

  private class Warm(settings: Array[String]) extends Driver {
    override protected def sourcesRequired: Boolean = false
    private val compiler = new Compiler
    private val base: Context = {
      val ctx = setup(settings, initCtx.fresh).get._2
      ctx.initialize()(using ctx)
      ctx
    }
    def run(out: String, source: String): Reporter = {
      val reporter = new StoreReporter(null)
      val ctx = base.fresh.setReporter(reporter)
      ctx.setSetting(base.settings.outputDir, new PlainDirectory(Directory(out)))
      val run = compiler.newRun(using ctx)
      run.compile(List(AbstractFile.getFile(source)))
      reporter
    }
  }

  private val idle = new ConcurrentHashMap[String, ConcurrentLinkedQueue[Warm]]

  def process(args: Array[String]): Reporter = mode match {
    case "current" => new Driver().process(args)
    case other =>
      gate.acquire()
      try {
        if (other == "gate") new Driver().process(args)
        else {
          val d = args.indexOf("-d")
          val settings = args.patch(d, Nil, 2).dropRight(1)
          val queue = idle.computeIfAbsent(settings.mkString("\u0000"), _ => new ConcurrentLinkedQueue[Warm])
          val warm = Option(queue.poll()).getOrElse(new Warm(settings))
          val reporter = warm.run(args(d + 1), args.last)
          queue.add(warm)
          reporter
        }
      } finally gate.release()
  }
}

package code.api.util.dynamiccompiler

import java.util.concurrent.Semaphore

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

  // The compiler refuses a context that another thread has used, so every slot has a thread of its own.
  private class Slot(n: Int) {
    private var runs = 0
    private val warm = scala.collection.mutable.Map.empty[String, Warm]
    val thread = java.util.concurrent.Executors.newSingleThreadExecutor { (r: Runnable) =>
      val t = new Thread(null, r, s"obp-scala-compiler-$n", 16L * 1024 * 1024); t.setDaemon(true); t
    }
    def forget(): Unit = { thread.submit(new Runnable { def run(): Unit = warm.clear() }).get(); () }
    def run(settings: Array[String], out: String, source: String): Reporter = {
      runs += 1
      if (runs % sys.env.getOrElse("RENEW", "1000000").toInt == 0) warm.clear()
      warm.getOrElseUpdate(settings.mkString("\u0000"), new Warm(settings)).run(out, source)
    }
  }
  private val slots = {
    val q = new java.util.concurrent.ArrayBlockingQueue[Slot](Runtime.getRuntime.availableProcessors, true)
    (1 to Runtime.getRuntime.availableProcessors).foreach(n => q.add(new Slot(n)))
    q
  }

  def forget(): Unit = slots.forEach(_.forget())

  def process(given: Array[String]): Reporter = {
    val args = if (sys.env.get("SUGGEST").contains("no")) "-Ximport-suggestion-timeout:0" +: given else given
    processWith(args)
  }

  private def processWith(args: Array[String]): Reporter = mode match {
    case "current" => new Driver().process(args)
    case "gate" =>
      gate.acquire()
      try new Driver().process(args) finally gate.release()
    case _ =>
      val d = args.indexOf("-d")
      val settings = args.patch(d, Nil, 2).dropRight(1)
      val slot = slots.take()
      try slot.thread.submit(() => slot.run(settings, args(d + 1), args.last)).get()
      finally slots.put(slot)
  }
}

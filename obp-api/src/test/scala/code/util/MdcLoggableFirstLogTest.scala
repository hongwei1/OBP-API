package code.util

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.file.Files
import java.util.concurrent.TimeUnit

/** Logs from `initiate()`, as Boot does, before anything else of OBP has been used. */
object FirstLogOfAJvm {
  private object Probe extends Helper.MdcLoggable {
    override protected def initiate(): Unit = logger.warn("first log line of this JVM")
  }

  def main(args: Array[String]): Unit = {
    locally(Probe)
    sys.exit(0)
  }
}

/** Making the log pool reads props, and reading them logs: the first log line must not wait for itself. */
class MdcLoggableFirstLogTest extends AnyFlatSpec with Matchers {

  "The first log line of a JVM" should "not wait for itself while the log pool is made" in {
    // A JVM of its own: in this one the pool has been made long ago.
    val output = Files.createTempFile("first-log", ".txt")
    val process = new ProcessBuilder(
      s"${System.getProperty("java.home")}/bin/java",
      "--add-opens", "java.base/java.lang=ALL-UNNAMED", "--add-opens", "java.base/java.util=ALL-UNNAMED",
      "-Drun.mode=test", "-cp", System.getProperty("java.class.path"), "code.util.FirstLogOfAJvm")
      .redirectErrorStream(true).redirectOutput(output.toFile).start()
    try {
      val ended = process.waitFor(2, TimeUnit.MINUTES)
      withClue(Files.readString(output)) {
        ended shouldBe true
        process.exitValue() shouldBe 0
      }
    } finally {
      process.destroyForcibly()
      Files.delete(output)
    }
  }
}

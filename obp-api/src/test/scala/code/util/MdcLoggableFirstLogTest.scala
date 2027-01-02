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

  // A JVM of its own: in this one the pool has been made long ago. Gives its exit status and what it wrote.
  private def started(main: String, options: List[String], environment: (String, String)*): (Int, String) = {
    val output = Files.createTempFile("first-log", ".txt")
    val command = List(s"${System.getProperty("java.home")}/bin/java",
      "--add-opens", "java.base/java.lang=ALL-UNNAMED", "--add-opens", "java.base/java.util=ALL-UNNAMED",
      "-Drun.mode=test") ++ options ++ List("-cp", System.getProperty("java.class.path"), main)
    val builder = new ProcessBuilder(command*).redirectErrorStream(true).redirectOutput(output.toFile)
    environment.foreach((name, value) => builder.environment().put(name, value))
    val process = builder.start()
    try {
      val ended = process.waitFor(2, TimeUnit.MINUTES)
      val written = Files.readString(output)
      withClue(written)(ended shouldBe true)
      (process.exitValue(), written)
    } finally {
      process.destroyForcibly()
      Files.delete(output)
    }
  }

  private def firstLog(options: List[String], environment: (String, String)*): String = {
    val (status, written) = started("code.util.FirstLogOfAJvm", options, environment*)
    withClue(written)(status shouldBe 0)
    written
  }

  "The first log line of a JVM" should "not wait for itself while the log pool is made" in {
    firstLog(Nil) should include("first log line of this JVM")
  }

  it should "be written at DEBUG level with the size of the log pool set in the environment" in {
    // Reading such a prop logs at DEBUG level, while the pool whose size it is gets made.
    val debug = Files.createTempFile("logback-debug", ".xml")
    Files.writeString(debug,
      """<configuration><appender name="OUT" class="ch.qos.logback.core.ConsoleAppender">
        |<encoder><pattern>%-5level %logger - %msg%n</pattern></encoder></appender>
        |<root level="DEBUG"><appender-ref ref="OUT"/></root></configuration>""".stripMargin)
    try {
      val written = firstLog(List(s"-Dlogback.configurationFile=$debug"),
        "OBP_MDC_LOGGING_DISPATCH_THREAD_POOL_SIZE" -> "3")

      written should include("first log line of this JVM")
      written should include("System environment property value found for OBP_MDC_LOGGING_DISPATCH_THREAD_POOL_SIZE")
    } finally Files.delete(debug)
  }

  // A process that stays up without serving is not restarted by what runs it.
  "A start with a prop value that cannot be read" should "say which one and end the process" in {
    val (status, written) = started("bootstrap.http4s.Http4sServer", Nil,
      "OBP_EMAIL_DOMAIN_TO_SPACE_MAPPINGS" -> "nonsense")

    written should include("props [email_domain_to_space_mappings] value is invalid")
    status should not be 0
  }
}

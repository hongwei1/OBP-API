package code.api.util

import org.scalatest.{FlatSpec, Matchers}
import scala.util.control.NonFatal

/** Prints what every snippet of snippets.txt gives, so that two builds can be compared. */
class SnippetShapesTest extends FlatSpec with Matchers {
  "Snippets" should "be run" in {
    val source = scala.io.Source.fromFile(sys.env("SNIPPETS"), "UTF-8")
    val text = try source.mkString finally source.close()
    text.split("(?m)^### ").toList.filter(_.trim.nonEmpty).foreach { part =>
      val (name, rest) = part.span(_ != '\n')
      val code = rest.drop(1).stripSuffix("\n").replace("<CR>", "\r")
      val outcome =
        try DynamicUtil.compileScalaCode[Any](code) match {
          case net.liftweb.common.Full(v) => "value " + (v match { case f if f.getClass.getName.contains("Lambda") => "function"; case other => other.toString })
          case f: net.liftweb.common.Failure => "refused " + f.msg.replaceAll("\\s+", " ").take(140)
          case other => other.toString
        } catch { case e: Throwable => "threw " + e.toString.replaceAll("\\s+", " ").take(140) }
      println(s"SHAPE $name | $outcome")
    }
  }
}

package code.api.util

import org.scalatest.flatspec.AnyFlatSpec

/** Prints what every snippet of snippets.txt gives, so that two builds can be compared. */
class SnippetShapesTest extends AnyFlatSpec {
  // A server thread has the default stack of 1 MB, and the thread of the test runner may have more.
  "Snippets" should "be run" in {
    var failure: Throwable = null
    val thread = new Thread(null, () => try runAll() catch { case e: Throwable => failure = e }, "snippets", 1024L * 1024)
    thread.start()
    thread.join()
    if (failure != null) throw failure
  }

  private def runAll(): Unit = {
    val source = scala.io.Source.fromFile(sys.env("SNIPPETS"), "UTF-8")
    val text = try source.mkString finally source.close()
    text.split("(?m)^### ").toList.filter(_.trim.nonEmpty).foreach { part =>
      val (name, rest) = part.span(_ != '\n')
      val started = System.nanoTime
      val code = rest.drop(1).stripSuffix("\n").replace("<CR>", "\r")
      def outcomeOf(source: String)(run: Any => Any): String = {
        val checked = try { if (DynamicUtil.checkScalaCode(source).isEmpty) "check ok" else "check refuses" } catch { case e: Throwable => "check threw " + e.getClass.getName }
        checked + ", " + valueOf(source)(run)
      }
      def valueOf(source: String)(run: Any => Any): String =
        try DynamicUtil.compileScalaCode[Any](source) match {
          case net.liftweb.common.Full(f) =>
            val v = run(f)
            "value " + (if (v == null) "null" else if (v.getClass.getName.contains("Lambda")) "function" else v.toString.replaceAll("@[0-9a-f]+", "@").replaceAll("\\s+", " "))
          case f: net.liftweb.common.Failure => "refused " + String.valueOf(f.msg).replaceAll("\\s+", " ").take(170)
          case other => String.valueOf(other)
        } catch { case e: Throwable => "threw " + e.toString.replaceAll("\\s+", " ").take(140) }
      val imports = DynamicUtil.importStatements
      // As the product does: its templates end in stripMargin in these three places, and not for an endpoint.
      def asTemplate(source: String) = if (name.startsWith("mg-")) source.stripMargin else source
      if (!name.startsWith("top-only-")) {
      // The places where the four kinds of stored code stand.
      val connector = outcomeOf(asTemplate(s"$imports\n\nval fn = new ((Array[AnyRef], Option[String]) => Any) (){\n  override def apply(args: Array[AnyRef], callContext: Option[String]): Any = {\n    $code\n  }\n}\n\nfn\n"))(
        _.asInstanceOf[(Array[AnyRef], scala.Option[String]) => Any].apply(Array.empty[AnyRef], None))
      val internal = outcomeOf(asTemplate(s"$imports\n\ndef getThing (callContext: Option[String]): Any = {\n\n  val _$$result$$_ = {$code}\n   _$$result$$_\n}\n\ngetThing _\n"))(
        _.asInstanceOf[scala.Option[String] => Any].apply(None))
      val abac = outcomeOf(asTemplate(s"\nimport net.liftweb.common._\nimport code.api.util.CallContext\n\n// ABAC Rule Function\n(user: String, callContext: Option[CallContext]) => {\n  $code\n}\n"))(
        _.asInstanceOf[(String, scala.Option[Any]) => Any].apply("u", None))
      val endpoint = outcomeOf(s"\nimport scala.concurrent.Future\n\nimplicit val formats = code.api.util.CustomJsonFormats.formats\n\ncase class RequestRootJsonClass(name: String)\n\ncase class ResponseRootJsonClass(name: String)\n\nval endpoint: PartialFunction[Int, String => Any] = {\n  case request => { callContext =>\n    val Some(pathParams) = Option(request)\n    $code\n  }\n}\n\nendpoint\n\n")(
        _.asInstanceOf[PartialFunction[Int, String => Any]].apply(1).apply("c"))
      List("connector" -> connector, "internal" -> internal, "abac" -> abac, "endpoint" -> endpoint).foreach { case (place, outcome) =>
        println(s"SHAPE $place/$name | $outcome")
      }
      }
      // Code that is not put into a method or function, without and with the built-in imports before it.
      if (name.startsWith("top-")) {
        println(s"SHAPE raw/$name | " + outcomeOf(code)(identity))
        println(s"SHAPE rawimports/$name | " + outcomeOf(s"$imports\n$code")(identity))
      }
      println(s"TIME $name ${(System.nanoTime - started) / 1000000}")
    }
  }
}

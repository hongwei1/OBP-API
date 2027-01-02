package code.bankconnectors

import code.api.util.CustomJsonFormats
import net.liftweb.common.{Box, Empty, Failure, Full}
import org.json4s._
import org.json4s.native.JsonMethods
import org.scalatest.flatspec.AnyFlatSpec

import java.io.{File, PrintWriter}
import scala.reflect.ManifestFactory
import scala.util.Try

/** Writes every connector message, and reads many answers of an adapter, so that two builds can be compared. */
class ConnectorMessagesTest extends AnyFlatSpec {

  // The server and TestServer read a prop or a constant before they boot; on Scala 3 a Boot that logs first waits for itself.
  code.api.util.APIUtil.getPropsAsIntValue("tests.port", 8000)
  new bootstrap.liftweb.Boot().boot

  private val out = new PrintWriter(new File(sys.env("MESSAGES_OUT")), "UTF-8")
  private def line(text: String): Unit = { out.println(text.replace("\n", "\\n").replace("\r", "\\r")); out.flush() }

  private def dump(value: Any): String = value match {
    case null => "null"
    case text: String => "\"" + text + "\""
    case date: java.util.Date => "date " + date.getTime
    case Some(inner) => "Some(" + dump(inner) + ")"
    case None => "None"
    case list: Iterable[_] if !list.isInstanceOf[Map[_, _]] => list.map(dump).mkString("[", ", ", "]")
    case map: Map[_, _] => map.toList.map { case (k, v) => s"$k -> ${dump(v)}" }.sorted.mkString("{", ", ", "}")
    case json: JValue => "json " + json
    case product: Product if product.productArity > 0 =>
      product.productPrefix + product.productIterator.zipWithIndex.map { case (v, i) => product.productElementName(i) + "=" + dump(v) }.mkString("(", ", ", ")")
    case other => other.getClass.getSimpleName + " " + other.toString.replaceAll("@[0-9a-f]+", "@")
  }

  private val extract = Connector.getClass.getMethods.find(_.getName == "extractAdapterResponse").get
  private val writeOutBound = Connector.getClass.getMethods.find(_.getName == "writeOutBound")

  private def read(clazz: Class[_], json: String): String =
    try extract.invoke(Connector, json, Empty, clazz.getSimpleName, ManifestFactory.classType[AnyRef](clazz)).asInstanceOf[Box[AnyRef]] match {
      case Full(answer) => "read " + dump(answer)
      case f: Failure => "refused " + String.valueOf(f.msg).take(200)
      case other => "other " + other
    } catch { case e: Throwable => "threw " + Option(e.getCause).getOrElse(e) }

  private def json4sWrite(message: AnyRef): String = org.json4s.native.Serialization.write(message)(CustomJsonFormats.nullTolerateFormats)
  private def write(message: AnyRef): String =
    try writeOutBound.fold(json4sWrite(message))(_.invoke(Connector, message).asInstanceOf[String])
    catch { case e: Throwable => "threw " + Option(e.getCause).getOrElse(e) }

  // The message again, with every value that `change` knows replaced.
  private def rebuild(value: Any)(change: PartialFunction[Any, Any]): Any = value match {
    case v if change.isDefinedAt(v) => change(v)
    case Some(inner) => Some(rebuild(inner)(change))
    case list: List[_] => list.map(rebuild(_)(change))
    case product: Product if product.productArity > 0 && product.getClass.getName.startsWith("com.openbankproject.") =>
      val args = product.productIterator.map(rebuild(_)(change).asInstanceOf[AnyRef]).toArray
      val constructor = product.getClass.getConstructors.maxBy(_.getParameterCount)
      Try(constructor.newInstance(args: _*)).getOrElse(product)
    case other => other
  }

  private def at(year: Int, millis: Int): java.util.Date = {
    val calendar = new java.util.GregorianCalendar(java.util.TimeZone.getTimeZone("UTC")); calendar.clear()
    calendar.set(year, 1, 28, 23, 59, 58); calendar.set(java.util.Calendar.MILLISECOND, millis); calendar.getTime
  }
  private val tricky = "\u00e4\u201c\"\\ \n\t\u0001\u007f\u0085\u2028/</a>\ud83d\ude00'&"

  private val outChanges: List[(String, PartialFunction[Any, Any])] = List(
    "tricky text" -> { case _: String => tricky },
    "empty text" -> { case _: String => "" },
    "null text" -> { case _: String => null },
    "no options" -> { case Some(_) => None },
    "null options" -> { case Some(_) => null },
    "Some(null)" -> { case Some(_: String) => Some(null) },
    "empty lists" -> { case _: List[_] => Nil },
    "null lists" -> { case _: List[_] => null },
    "null in lists" -> { case l: List[_] if l.nonEmpty && l.head.isInstanceOf[AnyRef] => List(null) },
    "dates with millis" -> { case _: java.util.Date => at(2026, 789) },
    "old dates" -> { case _: java.util.Date => at(1500, 0) },
    "far dates" -> { case _: java.util.Date => at(12026, 0) },
    "sql dates" -> { case d: java.util.Date => new java.sql.Timestamp(d.getTime) },
    "null dates" -> { case _: java.util.Date => null },
    "decimals 1E+3" -> { case _: BigDecimal => BigDecimal("1E+3") },
    "decimals 0.10" -> { case _: BigDecimal => BigDecimal("0.10") },
    "decimals long" -> { case _: BigDecimal => BigDecimal("12345678901234567890.123456789012345678901234567890") },
    "null decimals" -> { case _: BigDecimal => null },
    "doubles" -> { case _: Double => 1.0E10 },
    "small doubles" -> { case _: Double => 1.0E-5 },
    "whole doubles" -> { case _: Double => 100.0 },
    "big longs" -> { case _: Long => Long.MaxValue }
  )

  private def wrong(value: JValue): List[(String, Option[JValue])] = List(
    "left out" -> None, "null" -> Some(JNull), "number" -> Some(JInt(42)), "decimal" -> Some(JDouble(12.5)),
    "number as text" -> Some(JString("42")), "empty text" -> Some(JString("")), "tricky text" -> Some(JString(tricky)),
    "true" -> Some(JBool(true)), "true as text" -> Some(JString("true")),
    "date with millis" -> Some(JString("2026-01-02T03:04:05.678Z")), "date only" -> Some(JString("2026-01-02")), "date" -> Some(JString("2026-01-02T03:04:05Z")),
    "date with zone" -> Some(JString("2026-01-02T03:04:05+02:00")), "empty object" -> Some(JObject(Nil)), "empty list" -> Some(JArray(Nil)),
    "list of it" -> Some(JArray(List(value))),
    "first of it" -> Some(value match { case JArray(first :: _) => first; case other => other }),
    "lower case" -> Some(value match { case JString(s) => JString(s.toLowerCase); case other => other }),
    "upper case" -> Some(value match { case JString(s) => JString(s.toUpperCase); case other => other }))

  private val seen = scala.collection.mutable.Map[String, Int]()

  // Each object and each field is changed in the first two places where it stands, and every place is searched.
  private def first2(key: String): Boolean = { seen(key) = seen.getOrElse(key, 0) + 1; seen(key) <= 2 }

  private def changes(value: JValue, path: String): List[(String, JValue)] = value match {
    case JObject(fields) =>
      // the fields of the message itself are the same in every message, so what data holds is part of the key
      val names = fields.map(_._1).mkString(",") + (if (path.isEmpty) fields.find(_._1 == "data").map(f => shape(f._2)).getOrElse("") else "")
      val here: List[(String, JValue)] = if (!first2(names)) Nil else List(
        s"$path/extra field" -> JObject(fields :+ JField("anUnknownField", JObject(List(JField("a", JArray(List(JInt(1), JNull))))))),
        s"$path/twice" -> JObject(fields ++ fields.take(1)), s"$path/other order" -> JObject(fields.reverse))
      here ::: fields.zipWithIndex.flatMap { case ((name, child), index) =>
        def replaced(c: JValue): JValue = JObject(fields.updated(index, JField(name, c)))
        val own = if (!first2(names + "." + name)) Nil else wrong(child).map { case (what, changed) =>
          s"$path.$name/$what" -> changed.fold(JObject(fields.patch(index, Nil, 1)): JValue)(replaced)
        }
        own ::: changes(child, s"$path.$name").map { case (what, c) => what -> replaced(c) }
      }
    case JArray(first :: rest) => changes(first, path + "[0]").map { case (what, c) => what -> (JArray(c :: rest): JValue) }
    case _ => Nil
  }
  private def shape(value: JValue): String = value match {
    case JObject(fields) => fields.map(_._1).mkString("{", ",", "}")
    case JArray(first :: _) => "[" + shape(first) + "]"
    case other => other.getClass.getSimpleName
  }

  "Messages" should "be written and read" in {
    val docs = List[() => Connector](
      () => rabbitmq.RabbitMQConnector_vOct2024, () => storedprocedure.StoredProcedureConnector_vDec2019,
      () => rest.RestConnector_vMar2019, () => grpc.GrpcConnector_vFeb2026).flatMap { connector =>
      try connector().messageDocs.toList catch { case e: Throwable => println("DOCS " + e); Nil }
    }
    val outBounds = docs.map(_.exampleOutboundMessage.asInstanceOf[AnyRef]).distinctBy(_.getClass)
    val inBounds = docs.map(_.exampleInboundMessage.asInstanceOf[AnyRef]).distinctBy(_.getClass)
    println(s"COUNT ${docs.size} docs, ${outBounds.size} out, ${inBounds.size} in")
    outBounds.foreach { message =>
      val name = message.getClass.getSimpleName
      val plain = write(message)
      line(s"OUT\t$name\texample\t$plain")
      outChanges.foreach { case (what, change) =>
        val changed = rebuild(message)(change).asInstanceOf[AnyRef]
        val text = write(changed)
        if (text != plain) line(s"OUT\t$name\t$what\t$text")
      }
    }
    var reads = 0
    val begun = System.nanoTime
    inBounds.foreach { message =>
      val clazz = message.getClass
      println(s"AT ${(System.nanoTime - begun) / 1000000} ms, $reads read, ${clazz.getSimpleName}")
      val json = json4sWrite(message)
      line(s"BASE\t${clazz.getSimpleName}\texample\t$json")
      val parsed = JsonMethods.parse(json)
      (("/example" -> parsed) :: ("/null" -> (JNull: JValue)) :: ("/list" -> (JArray(List(parsed)): JValue)) :: changes(parsed, "")).foreach { case (what, answer) =>
        reads += 1
        val text = JsonMethods.compact(JsonMethods.render(answer))
        val started = System.nanoTime
        val result = read(clazz, text)
        val millis = (System.nanoTime - started) / 1000000
        if (millis > 500) println(s"SLOW $millis ms ${clazz.getSimpleName} $what")
        line(s"IN\t${clazz.getSimpleName}\t$what\t$result")
      }
    }
    // The dynamic entity answer that the connectors read holds any JSON; its message doc shows another class.
    val dynamic = classOf[com.openbankproject.commons.dto.InBoundDynamicEntityProcess]
    val envelope = """{"inboundAdapterCallContext":{"correlationId":"c"},"status":{"errorCode":"ERR","backendMessages":[]}"""
    line(s"IN\t${dynamic.getSimpleName}\t.data/left out\t${read(dynamic, envelope + "}")}")
    List("null", "true", "false", "42", "12.5", "1E+3", "12345678901234567890", "\"\"", "\"a text\"", "\"2026-01-02\"", "[]", "[1,null]", "[{\"a\":1}]", "{}",
      "{\"a\":null,\"b\":1.10,\"b\":2}", " { \"a\" : [ true ] } ").foreach { data =>
      line(s"IN\t${dynamic.getSimpleName}\t.data/$data\t${read(dynamic, envelope + ",\"data\":" + data + "}")}")
      line(s"IN\t${dynamic.getSimpleName}\t.data first/$data\t${read(dynamic, "{\"data\":" + data + "," + envelope.drop(1) + "}")}")
    }
    out.close()
    println(s"COUNT $reads answers read")
  }
}

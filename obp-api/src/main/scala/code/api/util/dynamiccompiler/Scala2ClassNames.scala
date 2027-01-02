package code.api.util.dynamiccompiler

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, DataInputStream, DataOutputStream}
import java.lang.classfile.{Attributes, ClassBuilder, ClassElement, ClassFile, ClassModel, ClassTransform}
import java.lang.classfile.attribute.{InnerClassInfo, InnerClassesAttribute}
import java.util.Optional
import java.util.regex.{Matcher, Pattern}
import scala.jdk.CollectionConverters._
import scala.jdk.OptionConverters._

/**
 * Gives the classes and objects that stored code declares in a method the names that Scala 2 gave them,
 * in compiled class files. Their code is not changed.
 *
 * Both compilers number such a class, `P$1`. Scala 3 records `P` as its simple name, and it numbers the
 * method that gives a local object before the class of the object, so that the object is `O$2$` where
 * Scala 2 had `O$1$`. Scala 3 also moves a class out of a local or anonymous class whose method declares it,
 * where Scala 2 named it after that one: `W$1$V$1$`, and `$anon$1$V$1$`.
 */
private[dynamiccompiler] object Scala2ClassNames {

  /**
   * A class declared in a method, and the class of that method: its name, the last part of it here and on
   * Scala 2, and the simple name that Scala 2 recorded, which an anonymous class has none of.
   */
  private case class LocalClass(name: String, segment: String, scala2Segment: String, simpleName: Option[String],
                                enclosing: Option[String])

  def apply(files: Map[String, Array[Byte]]): Map[String, Array[Byte]] = {
    val locals = files.toList.flatMap {
      case (path, bytes) if path.endsWith(".class") => localClass(ClassFile.of().parse(bytes))
      case _ => None
    }
    if (locals.isEmpty) files
    else {
      val names = scala2Names(locals)
      // All at once, the longest first: the name of a class is also the start of the names of the classes
      // in it, and a new name can be the old one of another class.
      val old = Pattern.compile(names.keys.toList.sortBy(-_.length).map(Pattern.quote).mkString("|"))
      def rename(text: String): String =
        old.matcher(text).replaceAll(found => Matcher.quoteReplacement(names(found.group())))
      val simpleNames = locals.flatMap(local => local.simpleName.map(names(local.name) -> _)).toMap
      val renaming = names.exists(_ != _)

      files.map {
        case (path, bytes) if path.endsWith(".class") =>
          val renamedBytes = if (renaming) renameTexts(bytes, rename) else bytes
          rename(path) -> withSimpleNames(renamedBytes, simpleNames)
        case other => other
      }
    }
  }

  private def scala2Names(locals: List[LocalClass]): Map[String, String] = {
    val byName = locals.map(local => local.name -> local).toMap

    // The local class that a class is, or is a member of.
    def localAround(name: String): Option[LocalClass] = byName.get(name).orElse(
      locals.filter(local => name.startsWith(local.name.stripSuffix("$") + "$")).maxByOption(_.name.length))

    def renamed(name: String, seen: Set[String]): String = localAround(name) match {
      case Some(local) if local.name == name =>
        val enclosing = local.enclosing.filter(other => !seen(other) && localAround(other).isDefined)
        enclosing match {
          case Some(other) =>
            val outer = renamed(other, seen + name)
            outer + (if (outer.endsWith("$")) "" else "$") + local.scala2Segment
          case None => name.dropRight(local.segment.length) + local.scala2Segment
        }
      // A member of a local class: its name starts with the name of that class.
      case Some(local) =>
        val start = local.name.stripSuffix("$")
        renamed(local.name, seen).stripSuffix("$") + name.drop(start.length)
      case None => name
    }

    locals.map(local => local.name -> renamed(local.name, Set.empty)).toMap
  }

  private val Anonymous = Pattern.compile(".*\\$(\\$anon\\$\\d+)")

  // A class declared in a method is the one whose entry about itself names no enclosing class.
  private def localClass(model: ClassModel): Option[LocalClass] = {
    val name = model.thisClass().asInternalName()
    def enclosing = model.findAttribute(Attributes.enclosingMethod()).toScala.map(_.enclosingClass().asInternalName())

    innerClasses(model).find(entry => entry.innerClass().asInternalName() == name && entry.outerClass().isEmpty)
      .flatMap { entry =>
        entry.innerName().toScala.map(_.stringValue().stripSuffix("$")) match {
          case Some(simple) =>
            val numbered = Pattern.compile(".*\\$" + Pattern.quote(simple) + "\\$(\\d+)(\\$?)").matcher(name)
            Option.when(numbered.matches()) {
              val number = numbered.group(1).toInt
              val suffix = numbered.group(2)
              val scala2Segment = s"$simple$$${if (suffix == "$") number - 1 else number}$suffix"
              LocalClass(name, s"$simple$$$number$suffix", scala2Segment, Some(scala2Segment), enclosing)
            }
          case None =>
            val anonymous = Anonymous.matcher(name)
            Option.when(anonymous.matches())(
              LocalClass(name, anonymous.group(1), anonymous.group(1), None, enclosing))
        }
      }
  }

  private def innerClasses(model: ClassModel): List[InnerClassInfo] =
    model.elementList().asScala.collect { case attribute: InnerClassesAttribute => attribute }
      .flatMap(_.classes().asScala).toList

  // Names are texts of the constant pool, which everything else refers to by index, so a text can
  // become shorter or longer without anything else in the file changing.
  private def renameTexts(bytes: Array[Byte], rename: String => String): Array[Byte] = {
    val in = new DataInputStream(new ByteArrayInputStream(bytes))
    val result = new ByteArrayOutputStream(bytes.length)
    val out = new DataOutputStream(result)
    def copy(length: Int): Unit = out.write(in.readNBytes(length))

    copy(8) // magic number and version
    val count = in.readUnsignedShort()
    out.writeShort(count)
    var index = 1
    while (index < count) {
      val tag = in.readUnsignedByte()
      out.writeByte(tag)
      tag match {
        case 1 => out.writeUTF(rename(in.readUTF()))
        case 7 | 8 | 16 | 19 | 20 => copy(2)
        case 15 => copy(3)
        case 3 | 4 | 9 | 10 | 11 | 12 | 17 | 18 => copy(4)
        case 5 | 6 =>
          copy(8)
          index += 1 // a long or a double takes two entries
        case other => throw new IllegalStateException(s"Unknown constant pool tag $other")
      }
      index += 1
    }
    out.write(in.readAllBytes())
    result.toByteArray
  }

  private def withSimpleNames(bytes: Array[Byte], simpleNames: Map[String, String]): Array[Byte] = {
    val classFile = ClassFile.of()
    val model = classFile.parse(bytes)
    def scala2Name(entry: InnerClassInfo): Option[String] =
      simpleNames.get(entry.innerClass().asInternalName()).filter(_ => entry.outerClass().isEmpty)

    if (!innerClasses(model).exists(scala2Name(_).isDefined)) bytes
    else {
      val transform: ClassTransform = (builder: ClassBuilder, element: ClassElement) => element match {
        case attribute: InnerClassesAttribute =>
          builder.`with`(InnerClassesAttribute.of(attribute.classes().asScala.map { entry =>
            scala2Name(entry).fold(entry) { simpleName =>
              InnerClassInfo.of(entry.innerClass(), entry.outerClass(),
                Optional.of(builder.constantPool().utf8Entry(simpleName)), entry.flagsMask())
            }
          }.asJava))
          ()
        case other =>
          builder.`with`(other)
          ()
      }
      classFile.transformClass(model, transform)
    }
  }
}

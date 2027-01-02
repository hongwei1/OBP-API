package code.api.util.dynamiccompiler

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, DataInputStream, DataOutputStream}
import java.lang.classfile.{ClassBuilder, ClassElement, ClassFile, ClassModel, ClassTransform}
import java.lang.classfile.attribute.{InnerClassInfo, InnerClassesAttribute}
import java.util.Optional
import java.util.regex.Pattern
import scala.jdk.CollectionConverters._
import scala.jdk.OptionConverters._

/**
 * Gives the classes and objects that stored code declares in a method the names that Scala 2 gave them,
 * in compiled class files. Their code is not changed.
 *
 * Both compilers number such a class, `P$1` after the package and the enclosing classes. Scala 3 records
 * `P` as its simple name, and it numbers the method that gives a local object before the class of the
 * object, so that the object is `O$2$` where Scala 2 had `O$1$`.
 */
private[dynamiccompiler] object Scala2ClassNames {

  private case class LocalClass(name: String, simpleName: String, number: Int, isObject: Boolean) {
    private def suffix: String = if (isObject) "$" else ""
    private def scala2Number: Int = if (isObject) number - 1 else number

    val scala2Name: String = name.dropRight(s"$number$suffix".length) + s"$scala2Number$suffix"
    val scala2SimpleName: String = s"${simpleName.stripSuffix("$")}$$$scala2Number$suffix"
  }

  def apply(files: Map[String, Array[Byte]]): Map[String, Array[Byte]] = {
    val locals = files.toList.flatMap {
      case (path, bytes) if path.endsWith(".class") => localClass(ClassFile.of().parse(bytes))
      case _ => None
    }
    if (locals.isEmpty) files
    else {
      // The longest first: the name of an object is also the start of the names of the classes in it.
      val renamed = locals.filter(local => local.name != local.scala2Name).sortBy(-_.name.length)
      def rename(text: String): String =
        renamed.foldLeft(text)((result, local) => result.replace(local.name, local.scala2Name))
      val simpleNames = locals.map(local => rename(local.name) -> local.scala2SimpleName).toMap

      files.map {
        case (path, bytes) if path.endsWith(".class") =>
          val renamedBytes = if (renamed.isEmpty) bytes else renameTexts(bytes, rename)
          rename(path) -> withSimpleNames(renamedBytes, simpleNames)
        case other => other
      }
    }
  }

  // A class declared in a method is the one whose entry about itself names no enclosing class.
  private def localClass(model: ClassModel): Option[LocalClass] = {
    val name = model.thisClass().asInternalName()
    innerClasses(model).find(entry => entry.innerClass().asInternalName() == name && entry.outerClass().isEmpty)
      .flatMap(_.innerName().toScala).flatMap { simpleName =>
        val numbered = Pattern.compile(
          ".*\\$" + Pattern.quote(simpleName.stringValue().stripSuffix("$")) + "\\$(\\d+)(\\$?)")
        val found = numbered.matcher(name)
        Option.when(found.matches())(
          LocalClass(name, simpleName.stringValue(), found.group(1).toInt, found.group(2) == "$"))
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

package code.api.util.dynamiccompiler

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, DataInputStream, DataOutputStream}
import java.lang.classfile.{Attributes, ClassBuilder, ClassElement, ClassFile, ClassModel, ClassTransform}
import java.lang.classfile.attribute.{InnerClassInfo, InnerClassesAttribute}
import java.lang.classfile.instruction.{InvokeDynamicInstruction, InvokeInstruction}
import java.lang.constant.DirectMethodHandleDesc
import java.util.Optional
import java.util.regex.{Matcher, Pattern}
import scala.jdk.CollectionConverters._
import scala.jdk.OptionConverters._

/**
 * Gives the classes and objects that stored code declares in a method the names that Scala 2 gave them,
 * in compiled class files. Their code is not changed.
 *
 * Both compilers number such a class, `P$1`. Scala 3 records `P` as its simple name. A local object takes a
 * second number, for the method that gives it: Scala 3 takes it before the number of the class, so that the
 * object is `O$2$` where Scala 2 had `O$1$`, and Scala 2 took it after the numbers of what the object
 * declares. Scala 3 also moves a class out of a local or anonymous class whose method declares it,
 * where Scala 2 named it after that one: `W$1$V$1$`, and `$anon$1$V$1$`.
 *
 * A case class that was moved out of its method keeps the name of a member, and has the simple name `P$1`.
 */
private[dynamiccompiler] object Scala2ClassNames {

  /** The file in which `ClassPositions` writes, for each class, its internal name and where it starts. */
  val PositionsFile = "obp-class-positions"

  /**
   * A class declared in a method, and the class whose code declares it: its name, the last part of it, and
   * what that part says, which an anonymous class keeps as it is.
   */
  private case class LocalClass(name: String, segment: String, numbered: Option[Numbered], enclosing: Option[String],
                                isPartialFunction: Boolean = false)

  private case class Method(owner: String, name: String, descriptor: String)

  private case class Numbered(simpleName: String, number: Int, isObject: Boolean) {
    def segment(shownNumber: Int): String = s"$simpleName$$$shownNumber${if (isObject) "$" else ""}"
  }

  /**
   * @param files the class files, by path
   * @param moved the internal names of the case classes that were moved out of their method
   */
  def apply(files: Map[String, Array[Byte]], moved: Set[String] = Set.empty): Map[String, Array[Byte]] = {
    val classes = files.toList.collect { case (path, bytes) if path.endsWith(".class") => ClassFile.of().parse(bytes) }
    val declaredIn = declaringClasses(classes)
    val locals = classes.flatMap(localClass(_, declaredIn))
    if (locals.isEmpty && moved.isEmpty) files
    else {
      val positions = files.get(PositionsFile).fold(Map.empty[String, Int]) { written =>
        new String(written, java.nio.charset.StandardCharsets.UTF_8).linesIterator.map { line =>
          val Array(name, start) = line.split(' ')
          name -> start.toInt
        }.toMap
      }
      val (names, simpleNames) = scala2Names(locals, positions)
      // All at once, the longest first: the name of a class is also the start of the names of the classes
      // in it, and a new name can be the old one of another class.
      val old = Pattern.compile(names.keys.toList.sortBy(-_.length).map(Pattern.quote).mkString("|"))
      val renaming = names.exists(_ != _)
      def rename(text: String): String =
        if (renaming) old.matcher(text).replaceAll(found => Matcher.quoteReplacement(names(found.group()))) else text
      val movedSimpleNames = moved.map(name => name -> (name.substring(name.lastIndexOf('$') + 1) + "$1"))
      val allSimpleNames = simpleNames ++ movedSimpleNames

      files.map {
        case (path, bytes) if path.endsWith(".class") =>
          val renamedBytes = if (renaming) renameTexts(bytes, rename) else bytes
          rename(path) -> withSimpleNames(renamedBytes, allSimpleNames)
        case other => other
      }
    }
  }

  /** The Scala 2 name of every class, and the simple names that Scala 2 recorded under the new names. */
  private def scala2Names(locals: List[LocalClass],
                          positions: Map[String, Int]): (Map[String, String], Map[String, String]) = {
    val byName = locals.map(local => local.name -> local).toMap

    // The local class that a class is, or is a member of.
    def localAround(name: String): Option[LocalClass] = byName.get(name).orElse(
      locals.filter(local => name.startsWith(local.name.stripSuffix("$") + "$")).maxByOption(_.name.length))

    // The local classes that a class is declared in, from the nearest outwards.
    def around(local: LocalClass, seen: Set[String]): List[LocalClass] =
      local.enclosing.flatMap(localAround).filterNot(outer => seen(outer.name))
        .fold(List.empty[LocalClass])(outer => outer :: around(outer, seen + outer.name))

    // Scala 3 numbers the classes of a `val` or statement before those of a `def` or member object, Scala 2
    // numbered all of one name as they are written. So the numbers are given out again in that order.
    val inWrittenOrder: Map[String, Int] = locals.groupBy(local => local.numbered.fold(anonymousName(local))(_.simpleName))
      .values.filter(_.forall(local => positions.contains(local.name)))
      .flatMap(renumbered(_, positions)).toMap

    // The numbers that Scala 3 had given out and Scala 2 had not yet: the second number of an object
    // itself, and of every object of the same name that it is declared in.
    def segment(local: LocalClass): String = local.numbered.fold(
      inWrittenOrder.get(local.name).fold(local.segment)(number => anonymousName(local) + "$" + number)) { numbered =>
      val open = (local :: around(local, Set(local.name))).count(_.numbered.exists(other =>
        other.isObject && other.simpleName == numbered.simpleName))
      numbered.segment(inWrittenOrder.getOrElse(local.name, numbered.number) - open)
    }

    def renamed(name: String, seen: Set[String]): String = localAround(name) match {
      case Some(local) if local.name == name =>
        val enclosing = local.enclosing.filter(other => !seen(other) && localAround(other).isDefined)
        enclosing match {
          case Some(other) =>
            val outer = renamed(other, seen + name)
            outer + (if (outer.endsWith("$")) "" else "$") + segment(local)
          case None => name.dropRight(local.segment.length) + segment(local)
        }
      // A member of a local class: its name starts with the name of that class.
      case Some(local) =>
        val start = local.name.stripSuffix("$")
        renamed(local.name, seen).stripSuffix("$") + name.drop(start.length)
      case None => name
    }

    val names = locals.map(local => local.name -> renamed(local.name, Set.empty)).toMap
    val simpleNames = locals.filter(_.numbered.isDefined).map(local => names(local.name) -> segment(local)).toMap
    (names, simpleNames)
  }

  private val Anonymous = Pattern.compile(".*\\$(\\$anon\\$\\d+)")

  /** `{ case ... }` as a PartialFunction is an anonymous class to Scala 3, and has a name of its own in Scala 2. */
  private def anonymousName(local: LocalClass): String = if (local.isPartialFunction) "$anonfun" else "$anon"

  private def numberOf(local: LocalClass): Int =
    local.numbered.fold(local.segment.substring(local.segment.lastIndexOf('$') + 1).toInt)(_.number)

  /**
   * The numbers that Scala 3 would have given the classes of one name in the order in which they are written.
   * An object takes two, and shows the second.
   */
  private def renumbered(same: List[LocalClass], positions: Map[String, Int]): List[(String, Int)] = {
    def width(local: LocalClass): Int = if (local.numbered.exists(_.isObject)) 2 else 1
    val all = same.map(width).sum
    // The first number of an object is not always the one before its second: other classes can come between
    // them. Nothing else took a number of this name if the last one is the number of them all. Only
    // classes take the numbers of anonymous ones.
    val taken =
      if (same.forall(_.numbered.isEmpty) || same.map(numberOf).max == all) (1 to all).toList
      else same.flatMap(local => (numberOf(local) - width(local) + 1) to numberOf(local)).distinct.sorted
    // Where the numbers are not given out like this, they stay as they are.
    if (taken.size != all) Nil
    else {
      val ordered = same.sortBy(local => (positions(local.name), numberOf(local)))
      val ends = ordered.scanLeft(0)(_ + width(_)).tail
      ordered.zip(ends).map((local, end) => local.name -> taken(end - 1))
    }
  }

  // The name that Scala 3 gives a method that it moves out of the class that declares it.
  private val MovedOut = Pattern.compile("(.*?)\\$\\$_\\$.*")
  // A method of a local `def` or of a function literal.
  private val Lifted = Pattern.compile(".*\\$\\d+")
  // The method that gives a default argument of a method: it is not moved, though its name ends in a number.
  private val DefaultArgument = Pattern.compile(".*\\$default\\$\\d+")

  /**
   * The class whose code declares a class. Scala 3 moves the method of a local `def` or of a function literal
   * outwards, and records for a class declared in it the class that the method is then in, or the name of the
   * method that it was written in. The name of the method that has the code says where it came from, or else
   * the methods that call it do. An anonymous class is created where it is declared, so that is where to start.
   */
  private def declaringClasses(classes: List[ClassModel]): (ClassModel, Boolean) => Option[String] = {
    val byFlatName = classes.map(_.thisClass().asInternalName()).map(name => name.replace('/', '$') -> name).toMap
    lazy val callers = callersOf(classes)
    lazy val creators = callers.toList.collect {
      case (Method(owner, "<init>", _), methods) => methods.filterNot(_.owner == owner).map(owner -> _)
    }.flatten.groupMap(_._1)(_._2)

    // All the methods are written in one class, or in classes declared in it.
    def outermost(methods: List[Method], seen: Set[Method]): Option[String] =
      methods.filterNot(seen).map(declaringClass(_, seen)).minByOption(_.length)

    def declaringClass(method: Method, seen: Set[Method]): String = {
      val moved = MovedOut.matcher(method.name)
      if (moved.matches()) byFlatName.getOrElse(moved.group(1), method.owner)
      else if (!Lifted.matcher(method.name).matches() || DefaultArgument.matcher(method.name).matches()) method.owner
      else outermost(callers.getOrElse(method, Nil), seen + method).getOrElse(method.owner)
    }

    (model, anonymous) => {
      def created =
        if (anonymous) outermost(creators.getOrElse(model.thisClass().asInternalName(), Nil), Set.empty) else None
      def recorded = model.findAttribute(Attributes.enclosingMethod()).toScala.map { attribute =>
        val owner = attribute.enclosingClass().asInternalName()
        attribute.enclosingMethod().toScala.fold(owner)(method =>
          declaringClass(Method(owner, method.name().stringValue(), method.`type`().stringValue()), Set.empty))
      }
      created.orElse(recorded)
    }
  }

  /** The methods that call each method, or make a function of it. */
  private def callersOf(classes: List[ClassModel]): Map[Method, List[Method]] = {
    val calls = for {
      model <- classes
      // It refers to every serializable function literal of its class, wherever that is written.
      method <- model.methods().asScala if !method.methodName().equalsString("$deserializeLambda$")
      caller = Method(model.thisClass().asInternalName(), method.methodName().stringValue(),
        method.methodType().stringValue())
      code <- method.code().toScala.toList
      called <- code.elementList().asScala.flatMap {
        case call: InvokeInstruction =>
          List(Method(call.owner().asInternalName(), call.name().stringValue(), call.`type`().stringValue()))
        case call: InvokeDynamicInstruction => call.bootstrapArgs().asScala.collect {
          case handle: DirectMethodHandleDesc =>
            val owner = handle.owner().descriptorString().stripPrefix("L").stripSuffix(";")
            Method(owner, handle.methodName(), handle.lookupDescriptor())
        }
        case _ => Nil
      }
    } yield called -> caller
    calls.groupMap(_._1)(_._2)
  }

  // A class declared in a method is the one whose entry about itself names no enclosing class.
  private def localClass(model: ClassModel, declaredIn: (ClassModel, Boolean) => Option[String]): Option[LocalClass] = {
    val name = model.thisClass().asInternalName()

    innerClasses(model).find(entry => entry.innerClass().asInternalName() == name && entry.outerClass().isEmpty)
      .flatMap { entry =>
        entry.innerName().toScala.map(_.stringValue().stripSuffix("$")) match {
          case Some(simple) =>
            val numbered = Pattern.compile(".*\\$" + Pattern.quote(simple) + "\\$(\\d+)(\\$?)").matcher(name)
            Option.when(numbered.matches()) {
              val found = Numbered(simple, numbered.group(1).toInt, numbered.group(2) == "$")
              LocalClass(name, found.segment(found.number), Some(found), declaredIn(model, false))
            }
          case None =>
            val anonymous = Anonymous.matcher(name)
            Option.when(anonymous.matches())(
              LocalClass(name, anonymous.group(1), None, declaredIn(model, true),
                model.superclass().toScala.exists(_.asInternalName() == "scala/runtime/AbstractPartialFunction")))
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
    def scala2Name(entry: InnerClassInfo): Option[String] = simpleNames.get(entry.innerClass().asInternalName())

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

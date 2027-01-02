package code.api.util

import javassist.ClassPool

import scala.util.Try

/**
 * The calls the Scala 3 compiler makes where the Scala 2 compiler made none, or made another one,
 * read as the Scala 2 build read them. An allowlist written for that build then still covers the
 * same stored code.
 *
 * This is part of a security check, so a call is only read differently when it is on a case class
 * and the bytecode of the called method is exactly what the compiler writes for it.
 */
object CompilerMadeCalls {

  /**
   * @param shown      the call as a refusal names it
   * @param acceptedAs the calls of which one has to be in the allowlist
   */
  case class Checked(shown: (String, String), acceptedAs: List[(String, String)])

  private val DefaultOfConstructor = """\$lessinit\$greater\$default\$(\d+)""".r
  private val PositionalField = """_(\d+)""".r

  /** None where the Scala 2 build named no call at all. */
  def read(typeName: String, method: String, signature: String, pool: ClassPool): Option[Checked] = {
    val asItIs = Some(Checked(typeName -> method, List(typeName -> method)))
    caseClassOf(typeName) match {
      case None => asItIs
      case Some(caseClass) =>
        val name = caseClass.getName
        lazy val calls = Try(APIUtil.getDependentMethods(typeName, method, signature, true, pool)).toOption
        val onCompanion = typeName == name + "$"
        val ofTheClass = "L" + name.replace('.', '/') + ";"
        method match {
          // A call that only runs a constructor with the same parameters is `new`, which is not checked.
          case "apply" if onCompanion && signature.endsWith(")" + ofTheClass) &&
            calls.contains(List((name, "<init>", signature.stripSuffix(ofTheClass) + "V"))) => None

          // A pattern takes the value apart through an unapply that returns what it is given.
          case "unapply" if onCompanion && signature == s"($ofTheClass)$ofTheClass" && calls.contains(Nil) => None

          // Scala 2 named the default of a constructor parameter `apply$default$N` where the code used the
          // companion's apply. Scala 3 names the constructor's default there too.
          case DefaultOfConstructor(index) if onCompanion =>
            Some(Checked(typeName -> method,
              List(typeName -> method, typeName -> ("apply$default$" + index))))

          // A pattern reads the N-th field as `_N`.
          case PositionalField(index) if typeName == name =>
            fieldName(caseClass, index.toInt) match {
              case Some(field) if calls.exists(_.forall(c => c._1 == name && c._2 == field)) =>
                Some(Checked(name -> field, List(name -> field)))
              case _ => asItIs
            }

          case _ => asItIs
        }
    }
  }

  private def caseClassOf(typeName: String): Option[Class[_]] =
    Try(Class.forName(typeName.stripSuffix("$"), false, classOf[APIUtil.type].getClassLoader)).toOption
      .filter(classOf[scala.Product].isAssignableFrom)

  private def fieldName(caseClass: Class[_], position: Int): Option[String] =
    caseClass.getConstructors.sortBy(-_.getParameterCount).headOption
      .flatMap(_.getParameters.lift(position - 1))
      .filter(_.isNamePresent)
      .map(_.getName)
}

package code.api.util.dynamiccompiler.scala2reflect

sealed class Scala2WeakTypeTag[T](val tpe: Scala2Type) {
  protected def kind: String = "WeakTypeTag"
  override def equals(other: Any): Boolean = other match {
    case that: Scala2WeakTypeTag[_] => tpe == that.tpe
    case _ => false
  }
  override def hashCode: Int = tpe.hashCode
  override def toString: String = s"$kind[$tpe]"
}

/** What Scala 2 passed for `T: TypeTag`. `Scala2TypeTags` has the compiler make one where stored code needs it. */
final class Scala2TypeTag[T](tpe: Scala2Type) extends Scala2WeakTypeTag[T](tpe) {
  override protected def kind: String = "TypeTag"
}

object Scala2TypeTag {
  /** @param table the rows that `Scala2TypeTags` wrote, in parts
   *  @param tags  those of the type parameters that the type mentions */
  def of[T](table: Array[String], tags: Array[Scala2WeakTypeTag[_]]): Scala2TypeTag[T] =
    new Scala2TypeTag[T](Scala2Type.read(table.mkString, tags.toList.map(_.tpe)))
}

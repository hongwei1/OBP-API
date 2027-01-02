package code.api.util.dynamiccompiler.scala2reflect

/**
 * What stands in for `scala.reflect.runtime` in stored code that was written for Scala 2: `TypeTag`, `typeOf` and
 * what a type says of itself. `ScalaSourceText` puts its name into the code.
 *
 * It has the name of a type, its arguments, its base types, and `=:=` and `<:<`. It has neither the members of a
 * type nor mirrors. Code that uses those is refused, as it does not compile.
 */
object runtime {
  object universe {
    type Type = Scala2Type
    type Symbol = Scala2Symbol
    type ClassSymbol = Scala2Symbol
    type TypeSymbol = Scala2Symbol
    type TypeTag[T] = Scala2TypeTag[T]
    type WeakTypeTag[T] = Scala2WeakTypeTag[T]

    val NoType: Type = Scala2Type.NoType

    def typeTag[T](implicit tag: TypeTag[T]): TypeTag[T] = tag
    def typeOf[T](implicit tag: TypeTag[T]): Type = tag.tpe
    def weakTypeTag[T](implicit tag: WeakTypeTag[T]): WeakTypeTag[T] = tag
    def weakTypeOf[T](implicit tag: WeakTypeTag[T]): Type = tag.tpe
  }
}

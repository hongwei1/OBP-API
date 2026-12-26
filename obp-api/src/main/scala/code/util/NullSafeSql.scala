package code.util

import doobie._
import doobie.implicits.javasql._

/**
 * Doobie refuses to bind a null reference ("oops, null") and to read NULL into a type that is not an Option.
 * Lift Mapper did both: a null value was stored as NULL and came back as null. A request body may still carry
 * an explicit null, and a database upgraded from a build that used Mapper still holds those rows.
 *
 * Import this where SQL is written with doobie:
 * {{{
 * import code.util.NullSafeSql._
 * }}}
 * An imported instance is chosen before the one doobie derives, so a plain String, Timestamp, Date or
 * BigDecimal in an interpolated statement or in a row type then behaves as it did with Mapper. An Option of
 * those types is unchanged.
 */
object NullSafeSql {

  private def write[A](implicit put: Put[A]): Write[A] =
    Write.fromPutOption[A].contramap((value: A) => Option(value))

  private def read[A >: Null](implicit get: Get[A]): Read[A] =
    Read.fromGetOption[A].map(_.orNull)

  implicit val nullSafeStringWrite: Write[String] = write[String]
  implicit val nullSafeTimestampWrite: Write[java.sql.Timestamp] = write[java.sql.Timestamp]
  implicit val nullSafeSqlDateWrite: Write[java.sql.Date] = write[java.sql.Date]
  implicit val nullSafeBigDecimalWrite: Write[BigDecimal] = write[BigDecimal]

  // Some(null), as a value read the Mapper way may be, is bound as NULL too.
  implicit val nullSafeOptionStringWrite: Write[Option[String]] =
    nullSafeStringWrite.contramap((value: Option[String]) => value.orNull)

  implicit val nullSafeStringRead: Read[String] = read[String]
  implicit val nullSafeTimestampRead: Read[java.sql.Timestamp] = read[java.sql.Timestamp]
  implicit val nullSafeSqlDateRead: Read[java.sql.Date] = read[java.sql.Date]
  implicit val nullSafeBigDecimalRead: Read[BigDecimal] = read[BigDecimal]

  /** A java.util.Date as the Timestamp to bind, keeping a missing date missing. */
  def sqlTimestamp(date: java.util.Date): java.sql.Timestamp =
    if (date == null) null else new java.sql.Timestamp(date.getTime)
}

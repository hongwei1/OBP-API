package code.util

import code.util.NullSafeSql._
import doobie._
import doobie.implicits._

/**
 * The assignments of an UPDATE for the columns in which a row differs from the row as it was read.
 *
 * A row is read, copied with the new values and written back. Writing every column would undo what another request
 * changed since the read: a sign-in that only records who signed in would enable an application that an
 * administrator disabled meanwhile. Lift Mapper's `save` wrote only the fields whose value had changed.
 */
object ChangedColumns {

  final case class Column(value: Any, assignment: Fragment)

  def column[A: Write](name: String, value: A): Column = Column(value, Fragment.const(name) ++ fr"= $value")

  /** The assignments for `after`, then `always`; `None` when there is nothing to set. */
  def assignments[A](before: A, after: A, always: Fragment*)(columns: A => List[Column]): Option[Fragment] = {
    val changed = columns(before).zip(columns(after)).collect {
      case (read, now) if read.value != now.value => now.assignment
    }
    (changed ++ always).reduceOption(_ ++ fr"," ++ _)
  }
}

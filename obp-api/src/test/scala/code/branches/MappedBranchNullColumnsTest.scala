package code.branches

import code.api.util.DoobieUtil
import code.setup.ServerSetup
import doobie.implicits._

/**
 * A branch row may hold NULL in every column that a branch can do without.
 *
 * Builds that used Lift Mapper added columns to existing tables without filling them, and read such
 * a NULL as the field's default. One row of this kind must not stop the whole list of branches from
 * being read.
 */
class MappedBranchNullColumnsTest extends ServerSetup {

  Feature("a branch row holding NULL") {

    Scenario("is read with the defaults the older builds gave") {
      DoobieUtil.runUpdate(
        sql"INSERT INTO mappedbranch (mbankid, mbranchid) VALUES ('null-bank', 'null-branch')".update.run)
      try {
        val branch = MappedBranch.find("null-bank", "null-branch").openOrThrowException("the branch must be read")
        branch.location.latitude shouldBe 0.0
        branch.location.longitude shouldBe 0.0
        branch.isDeleted shouldBe Some(false)
      } finally {
        DoobieUtil.runUpdate(sql"DELETE FROM mappedbranch WHERE mbankid = 'null-bank'".update.run)
        ()
      }
    }
  }
}

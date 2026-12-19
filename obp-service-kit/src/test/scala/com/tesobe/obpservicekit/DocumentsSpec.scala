package com.tesobe.obpservicekit

import com.openbankproject.commons.util.JsonSerializers
import org.json4s.Formats
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.Date

case class Thing(id: String, owner: String, kind: String, amount: BigDecimal, at: Date, note: Option[String])

class DocumentsSpec extends AnyFlatSpec with Matchers {
  private implicit val formats: Formats = JsonSerializers.nullTolerateFormats
  private val things = DocumentTable("things", List("owner", "kind"))

  private def withDocuments(test: Documents => Unit): Unit = {
    val db = new Database(DbConfig(s"jdbc:h2:mem:docs_${System.nanoTime()};MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "", 2), "test", things.ddl)
    try { db.migrate(); db.migrate(); test(new Documents(db)) } finally db.close()
  }

  private def save(documents: Documents, thing: Thing): Unit =
    documents.put(things, thing.id, Map("owner" -> thing.owner, "kind" -> thing.kind), thing)

  "Documents" should "keep a record whole and give it back by id" in withDocuments { documents =>
    val thing = Thing("t1", "ann", "a", BigDecimal("12.50"), new Date(1765000000000L), Some("note"))
    save(documents, thing)
    documents.get[Thing](things, "t1") shouldBe Some(thing)
    documents.get[Thing](things, "t2") shouldBe None
  }

  it should "replace a record saved again under the same id" in withDocuments { documents =>
    save(documents, Thing("t1", "ann", "a", 1, new Date(0), None))
    save(documents, Thing("t1", "bob", "b", 2, new Date(0), None))
    documents.find[Thing](things).map(t => (t.owner, t.amount)) shouldBe List(("bob", BigDecimal(2)))
    documents.keysOf(things, "t1") shouldBe Some(Map("owner" -> "bob", "kind" -> "b"))
  }

  it should "find by the lookup columns, in the order of saving" in withDocuments { documents =>
    save(documents, Thing("t1", "ann", "a", 1, new Date(0), None))
    Thread.sleep(5)
    save(documents, Thing("t2", "ann", "b", 2, new Date(0), None))
    save(documents, Thing("t3", "bob", "a", 3, new Date(0), None))
    documents.find[Thing](things, "owner" -> "ann").map(_.id) shouldBe List("t1", "t2")
    documents.find[Thing](things, "owner" -> "ann", "kind" -> "b").map(_.id) shouldBe List("t2")
    an[IllegalArgumentException] should be thrownBy documents.find[Thing](things, "amount" -> "1")
  }

  it should "delete one record or all that match" in withDocuments { documents =>
    Seq("t1" -> "ann", "t2" -> "ann", "t3" -> "bob").foreach { case (id, owner) => save(documents, Thing(id, owner, "a", 1, new Date(0), None)) }
    documents.delete(things, "t3") shouldBe true
    documents.delete(things, "t3") shouldBe false
    documents.deleteWhere(things, "owner" -> "ann") shouldBe 2
    documents.find[Thing](things) shouldBe Nil
  }

  "A DocumentTable" should "refuse names that are not plain identifiers" in {
    an[IllegalArgumentException] should be thrownBy DocumentTable("things; drop", Nil)
    an[IllegalArgumentException] should be thrownBy DocumentTable("things", List("Owner"))
  }
}

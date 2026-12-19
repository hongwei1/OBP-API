package com.tesobe.obpservicekit

import org.json4s._
import org.json4s.native.JsonMethods.parse
import org.json4s.native.Serialization.write

import java.sql.Timestamp

/**
  * A table that keeps each record whole, as the JSON of its model class, next to the columns it is
  * looked up by. A service whose records are the model classes of the connector messages can store
  * them without mapping every field to a column; the lookup columns are the only ones it queries.
  */
final case class DocumentTable(name: String, keys: List[String]) {
  require(DocumentTable.valid(name) && keys.forall(DocumentTable.valid), s"Invalid table or column name in $name $keys")

  def ddl: Seq[String] = {
    val columns = keys.map(k => s"$k VARCHAR(255), ").mkString
    val create = s"CREATE TABLE IF NOT EXISTS $name (id VARCHAR(255) PRIMARY KEY, ${columns}body TEXT NOT NULL, updated_at TIMESTAMP NOT NULL)"
    create +: keys.map(k => s"CREATE INDEX IF NOT EXISTS ${name}_$k ON $name ($k)")
  }
}

object DocumentTable {
  private def valid(identifier: String): Boolean = identifier.matches("[a-z][a-z0-9_]*")
}

/** Reads and writes the records of DocumentTables. Records are listed in the order they were last saved. */
class Documents(db: Database)(implicit formats: Formats) {
  import Database.{query, update}

  private def where(table: DocumentTable, filter: Seq[(String, String)]): String = {
    filter.foreach { case (key, _) => require(table.keys.contains(key), s"${table.name} has no lookup column $key") }
    if (filter.isEmpty) "" else filter.map { case (key, _) => s"$key = ?" }.mkString(" WHERE ", " AND ", "")
  }

  /** Saves the record under its id, replacing what was saved there before. */
  def put(table: DocumentTable, id: String, keys: Map[String, String], value: AnyRef): Unit = db.inTransaction { conn =>
    keys.keys.foreach(key => require(table.keys.contains(key), s"${table.name} has no lookup column $key"))
    update(conn, s"DELETE FROM ${table.name} WHERE id = ?")(_.setString(1, id))
    val columns = "id" :: table.keys ::: List("body", "updated_at")
    update(conn, s"INSERT INTO ${table.name} (${columns.mkString(", ")}) VALUES (${columns.map(_ => "?").mkString(", ")})") { ps =>
      ps.setString(1, id)
      table.keys.zipWithIndex.foreach { case (key, i) => ps.setString(i + 2, keys.getOrElse(key, null)) }
      ps.setString(table.keys.size + 2, write(value))
      ps.setTimestamp(table.keys.size + 3, new Timestamp(System.currentTimeMillis()))
    }
  }

  def get[A: Manifest](table: DocumentTable, id: String): Option[A] = db.withConnection { conn =>
    query(conn, s"SELECT body FROM ${table.name} WHERE id = ?")(_.setString(1, id))(rs => parse(rs.getString(1)).extract[A]).headOption
  }

  def find[A: Manifest](table: DocumentTable, filter: (String, String)*): List[A] = db.withConnection { conn =>
    query(conn, s"SELECT body FROM ${table.name}${where(table, filter)} ORDER BY updated_at, id") { ps =>
      filter.zipWithIndex.foreach { case ((_, value), i) => ps.setString(i + 1, value) }
    }(rs => parse(rs.getString(1)).extract[A])
  }

  /** The lookup columns of the record saved under this id. */
  def keysOf(table: DocumentTable, id: String): Option[Map[String, String]] = db.withConnection { conn =>
    query(conn, s"SELECT ${("id" :: table.keys).mkString(", ")} FROM ${table.name} WHERE id = ?")(_.setString(1, id)) { rs =>
      table.keys.map(key => key -> rs.getString(key)).toMap
    }.headOption
  }

  def delete(table: DocumentTable, id: String): Boolean = db.inTransaction { conn =>
    update(conn, s"DELETE FROM ${table.name} WHERE id = ?")(_.setString(1, id)) > 0
  }

  def deleteWhere(table: DocumentTable, filter: (String, String)*): Int = db.inTransaction { conn =>
    update(conn, s"DELETE FROM ${table.name}${where(table, filter)}") { ps =>
      filter.zipWithIndex.foreach { case ((_, value), i) => ps.setString(i + 1, value) }
    }
  }
}

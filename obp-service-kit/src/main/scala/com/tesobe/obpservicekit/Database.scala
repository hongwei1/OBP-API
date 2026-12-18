package com.tesobe.obpservicekit

import com.zaxxer.hikari.{HikariConfig, HikariDataSource}

import java.sql.{Connection, PreparedStatement, ResultSet}

case class DbConfig(jdbcUrl: String, username: String, password: String, maxPoolSize: Int)

object DbConfig {
  /** Reads DB_JDBC_URL, DB_USERNAME, DB_PASSWORD and DB_MAX_POOL_SIZE. */
  def fromEnv(): DbConfig = DbConfig(
    jdbcUrl = Env.required("DB_JDBC_URL"),
    username = Env.required("DB_USERNAME"),
    password = Env.required("DB_PASSWORD"),
    maxPoolSize = Env.int("DB_MAX_POOL_SIZE", 10)
  )
}

/**
  * The database of one domain service. No other service connects to it.
  *
  * @param schema the statements that create the tables. Each one must be safe to run again,
  *               because the service runs them every time it starts.
  */
class Database(config: DbConfig, poolName: String, schema: Seq[String]) {
  private val dataSource: HikariDataSource = {
    val hikariConfig = new HikariConfig()
    hikariConfig.setJdbcUrl(config.jdbcUrl)
    hikariConfig.setUsername(config.username)
    hikariConfig.setPassword(config.password)
    hikariConfig.setMaximumPoolSize(config.maxPoolSize)
    hikariConfig.setPoolName(poolName)
    new HikariDataSource(hikariConfig)
  }

  def withConnection[A](f: Connection => A): A = {
    val conn = dataSource.getConnection()
    try f(conn)
    finally conn.close()
  }

  /** Runs the statements in one transaction. Rolls back when one of them fails. */
  def inTransaction[A](f: Connection => A): A = withConnection { conn =>
    conn.setAutoCommit(false)
    try {
      val result = f(conn)
      conn.commit()
      result
    } catch {
      case t: Throwable =>
        conn.rollback()
        throw t
    } finally conn.setAutoCommit(true)
  }

  def migrate(): Unit = withConnection { conn =>
    val stmt = conn.createStatement()
    try schema.foreach(stmt.execute)
    finally stmt.close()
  }

  def isHealthy: Boolean =
    try withConnection(_.isValid(2))
    catch { case _: Throwable => false }

  def close(): Unit = dataSource.close()
}

object Database {
  /** Runs a query and maps every row. Closes the statement and the result set. */
  def query[A](conn: Connection, sql: String)(bind: PreparedStatement => Unit)(row: ResultSet => A): List[A] = {
    val ps = conn.prepareStatement(sql)
    try {
      bind(ps)
      val rs = ps.executeQuery()
      try Iterator.continually(rs).takeWhile(_.next()).map(row).toList
      finally rs.close()
    } finally ps.close()
  }

  /** Runs an insert, update or delete. Returns the number of rows it changed. */
  def update(conn: Connection, sql: String)(bind: PreparedStatement => Unit): Int = {
    val ps = conn.prepareStatement(sql)
    try {
      bind(ps)
      ps.executeUpdate()
    } finally ps.close()
  }
}

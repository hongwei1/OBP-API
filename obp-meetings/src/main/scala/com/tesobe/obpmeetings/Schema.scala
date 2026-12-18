package com.tesobe.obpmeetings

/**
  * The tables of this service. A user is known here only by its USER_ID. The user itself
  * stays in OBP-API.
  */
object Schema {
  val all: Seq[String] = Seq(
    """
    |CREATE TABLE IF NOT EXISTS meetings (
    |  meeting_id VARCHAR(255) PRIMARY KEY,
    |  bank_id VARCHAR(255) NOT NULL,
    |  provider_id VARCHAR(64) NOT NULL DEFAULT '',
    |  purpose_id VARCHAR(64) NOT NULL DEFAULT '',
    |  staff_user_id VARCHAR(255) NOT NULL DEFAULT '',
    |  customer_user_id VARCHAR(255) NOT NULL DEFAULT '',
    |  meeting_when TIMESTAMP,
    |  session_id VARCHAR(255) NOT NULL DEFAULT '',
    |  customer_token VARCHAR(255) NOT NULL DEFAULT '',
    |  staff_token VARCHAR(255) NOT NULL DEFAULT '',
    |  creator_name VARCHAR(255) NOT NULL DEFAULT '',
    |  creator_phone VARCHAR(32) NOT NULL DEFAULT '',
    |  creator_email VARCHAR(100) NOT NULL DEFAULT ''
    |)
    """.stripMargin,
    "CREATE INDEX IF NOT EXISTS meetings_bank ON meetings (bank_id)",
    """
    |CREATE TABLE IF NOT EXISTS meeting_invitees (
    |  meeting_id VARCHAR(255) NOT NULL,
    |  position INT NOT NULL,
    |  name VARCHAR(255) NOT NULL DEFAULT '',
    |  phone VARCHAR(255) NOT NULL DEFAULT '',
    |  email VARCHAR(100) NOT NULL DEFAULT '',
    |  status VARCHAR(255) NOT NULL DEFAULT '',
    |  PRIMARY KEY (meeting_id, position)
    |)
    """.stripMargin
  )
}

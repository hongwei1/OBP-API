package com.tesobe.obpkyc

/**
  * The tables of this service. A customer is known here only by its CUSTOMER_ID. The customer
  * itself stays in OBP-API, which checks that it exists before it calls this service.
  */
object Schema {
  val all: Seq[String] = Seq(
    """
    |CREATE TABLE IF NOT EXISTS kyc_checks (
    |  id VARCHAR(255) PRIMARY KEY,
    |  bank_id VARCHAR(255) NOT NULL,
    |  customer_id VARCHAR(255) NOT NULL,
    |  customer_number VARCHAR(255) NOT NULL DEFAULT '',
    |  check_date TIMESTAMP,
    |  how VARCHAR(255) NOT NULL DEFAULT '',
    |  staff_user_id VARCHAR(255) NOT NULL DEFAULT '',
    |  staff_name VARCHAR(255) NOT NULL DEFAULT '',
    |  satisfied BOOLEAN NOT NULL DEFAULT FALSE,
    |  comments VARCHAR(2000) NOT NULL DEFAULT '',
    |  updated_at TIMESTAMP NOT NULL
    |)
    """.stripMargin,
    "CREATE INDEX IF NOT EXISTS kyc_checks_customer ON kyc_checks (customer_id)",
    """
    |CREATE TABLE IF NOT EXISTS kyc_documents (
    |  id VARCHAR(255) PRIMARY KEY,
    |  bank_id VARCHAR(255) NOT NULL,
    |  customer_id VARCHAR(255) NOT NULL,
    |  customer_number VARCHAR(255) NOT NULL DEFAULT '',
    |  document_type VARCHAR(255) NOT NULL DEFAULT '',
    |  document_number VARCHAR(255) NOT NULL DEFAULT '',
    |  issue_date TIMESTAMP,
    |  issue_place VARCHAR(255) NOT NULL DEFAULT '',
    |  expiry_date TIMESTAMP,
    |  updated_at TIMESTAMP NOT NULL
    |)
    """.stripMargin,
    "CREATE INDEX IF NOT EXISTS kyc_documents_customer ON kyc_documents (customer_id)",
    """
    |CREATE TABLE IF NOT EXISTS kyc_medias (
    |  id VARCHAR(255) PRIMARY KEY,
    |  bank_id VARCHAR(255) NOT NULL,
    |  customer_id VARCHAR(255) NOT NULL,
    |  customer_number VARCHAR(255) NOT NULL DEFAULT '',
    |  media_type VARCHAR(255) NOT NULL DEFAULT '',
    |  url VARCHAR(2000) NOT NULL DEFAULT '',
    |  media_date TIMESTAMP,
    |  relates_to_kyc_document_id VARCHAR(255) NOT NULL DEFAULT '',
    |  relates_to_kyc_check_id VARCHAR(255) NOT NULL DEFAULT '',
    |  updated_at TIMESTAMP NOT NULL
    |)
    """.stripMargin,
    "CREATE INDEX IF NOT EXISTS kyc_medias_customer ON kyc_medias (customer_id)",
    """
    |CREATE TABLE IF NOT EXISTS kyc_statuses (
    |  bank_id VARCHAR(255) NOT NULL,
    |  customer_id VARCHAR(255) NOT NULL,
    |  customer_number VARCHAR(255) NOT NULL DEFAULT '',
    |  ok BOOLEAN NOT NULL DEFAULT FALSE,
    |  status_date TIMESTAMP,
    |  updated_at TIMESTAMP NOT NULL,
    |  PRIMARY KEY (bank_id, customer_id)
    |)
    """.stripMargin,
    """
    |CREATE TABLE IF NOT EXISTS tax_residences (
    |  tax_residence_id VARCHAR(255) PRIMARY KEY,
    |  customer_id VARCHAR(255) NOT NULL,
    |  domain VARCHAR(255) NOT NULL,
    |  tax_number VARCHAR(255) NOT NULL,
    |  UNIQUE (customer_id, domain, tax_number)
    |)
    """.stripMargin
  )
}

package code.api.util.liquibase

import java.sql.{Connection, DriverManager}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * A database built by the last Scala 2 build has indexes under the names Schemifier gave them.
 * Where the changelog names an index differently, its precondition has to know the old name too.
 * Otherwise the changelog builds a second index on the same columns. Most databases accept that and
 * carry both. Oracle refuses it with ORA-01408, and the application does not start.
 */
class SchemifierIndexNamesUpgradeTest extends AnyFlatSpec with Matchers {

  private case class Index(table: String, columns: String, schemifierName: String, changelogName: String)

  private val changesets: List[(String, List[Index])] = List(
    "create-index-bankaccountrouting_bankid_accountroutingscheme_accountroutingad" -> List(
      Index("bankaccountrouting", "bankid, accountroutingscheme, accountroutingaddress",
        "bankaccountrouting_bankid_accountroutingscheme_accountroutingaddress",
        "bankaccountrouting_bankid_accountroutingscheme_accountroutingad")),
    "create-index-doubleentrybooktransaction_credittransactionbankid_credittransa" -> List(
      Index("doubleentrybooktransaction", "credittransactionbankid, credittransactionaccountid, credittransactionid",
        "doubleentrybooktransaction_credittransactionbankid_credittransactionaccountid_credittransactionid",
        "doubleentrybooktransaction_credittransactionbankid_credittransa")),
    "create-index-doubleentrybooktransaction_debittransactionbankid_debittransact" -> List(
      Index("doubleentrybooktransaction", "debittransactionbankid, debittransactionaccountid, debittransactionid",
        "doubleentrybooktransaction_debittransactionbankid_debittransactionaccountid_debittransactionid",
        "doubleentrybooktransaction_debittransactionbankid_debittransact")),
    "create-index-mapperaccountholders_user_c_accountbankpermalink_accountpermali" -> List(
      Index("mapperaccountholders", "user_c, accountbankpermalink, accountpermalink",
        "mapperaccountholders_user_c_accountbankpermalink_accountpermalink",
        "mapperaccountholders_user_c_accountbankpermalink_accountpermali")),
    "create-index-dynamicdataorganisationaccess_bankid_entityname_dynamicdataid_organisationid" -> List(
      Index("dynamicdataorganisationaccess", "bankid, entityname, dynamicdataid, organisationid",
        "dynamicdataorganisationaccess_bankid_entityname_dynamicdataid_organisationid",
        "dynamicdataorganisationaccess_bankid_entityname_dynamicdataid_o")),
    "add-activity-dashboard-index-metric" -> List(
      Index("metric", "userid, date_c", "metric_userid_date_c", "metric_userid_date_idx")),
    "add-activity-dashboard-index-resourceuser" -> List(
      Index("resourceuser", "createdbyconsentid",
        "resourceuser_createdbyconsentid", "resourceuser_createdbyconsentid_idx")),
    "create-indexes-dynamicchangerequest" -> List(
      Index("dynamicchangerequest", "dynamicchangerequestid",
        "dynamicchangerequest_dynamicchangerequestid", "dynamicchangerequest_id_idx"),
      Index("dynamicchangerequest", "targettype, targetid",
        "dynamicchangerequest_targettype_targetid", "dynamicchangerequest_target_idx"),
      Index("dynamicchangerequest", "requestoruserid",
        "dynamicchangerequest_requestoruserid", "dynamicchangerequest_requestor_idx"),
      Index("dynamicchangerequest", "status",
        "dynamicchangerequest_status", "dynamicchangerequest_status_idx")),
    "create-indexes-apiproductsubscription" -> List(
      Index("apiproductsubscription", "apiproductsubscriptionid",
        "apiproductsubscription_apiproductsubscriptionid", "apiproductsubscription_id_idx"),
      Index("apiproductsubscription", "consumerid",
        "apiproductsubscription_consumerid", "apiproductsubscription_consumer_idx"),
      Index("apiproductsubscription", "bankid, apiproductcode",
        "apiproductsubscription_bankid_apiproductcode", "apiproductsubscription_bank_product_idx")),
    "create-indexes-apiproductsubscriptionscope" -> List(
      Index("apiproductsubscriptionscope", "apiproductsubscriptionid",
        "apiproductsubscriptionscope_apiproductsubscriptionid", "apiproductsubscriptionscope_sub_idx")),
    "create-indexes-apiproductsubscriptionattribute" -> List(
      Index("apiproductsubscriptionattribute", "apiproductsubscriptionattributeid",
        "apiproductsubscriptionattribute_apiproductsubscriptionattributeid",
        "apiproductsubscriptionattribute_id_idx"),
      Index("apiproductsubscriptionattribute", "apiproductsubscriptionid",
        "apiproductsubscriptionattribute_apiproductsubscriptionid", "apiproductsubscriptionattribute_sub_idx")),
    "create-indexes-dynamicglossaryitem" -> List(
      Index("dynamicglossaryitem", "titlelowercase",
        "dynamicglossaryitem_titlelowercase", "dynamicglossaryitem_title_idx"),
      Index("dynamicglossaryitem", "lastupdate",
        "dynamicglossaryitem_lastupdate", "dynamicglossaryitem_lastupdate_idx"))
  )

  private val url =
    "jdbc:h2:mem:liquibase_schemifier_index_names;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE;NON_KEYWORDS=VALUE"

  private def dataSource = {
    val ds = new org.h2.jdbcx.JdbcDataSource()
    ds.setURL(url)
    ds.setUser("sa")
    ds.setPassword("")
    ds
  }

  private def withConnection[A](f: Connection => A): A = {
    val c = DriverManager.getConnection(url, "sa", "")
    try f(c) finally c.close()
  }

  private def execute(c: Connection, sql: String): Unit = {
    val st = c.createStatement()
    try st.execute(sql) finally st.close()
  }

  private def indexExists(c: Connection, name: String): Boolean = {
    val st = c.prepareStatement("SELECT COUNT(*) FROM information_schema.indexes WHERE UPPER(index_name) = UPPER(?)")
    try {
      st.setString(1, name)
      val rs = st.executeQuery()
      rs.next()
      rs.getLong(1) > 0
    } finally st.close()
  }

  "an index that Schemifier built under another name" should "not be built a second time" in {
    withConnection(execute(_, "DROP ALL OBJECTS"))
    try {
      LiquibaseSchemaSetup.bringUpToDate(dataSource)
      // The state of an upgraded database: the old names, and no record of the changesets.
      withConnection { c =>
        changesets.foreach { case (id, indexes) =>
          indexes.foreach { i =>
            withClue(s"the changelog must have built ${i.changelogName}: ") {
              indexExists(c, i.changelogName) shouldBe true
            }
            execute(c, s"DROP INDEX ${i.changelogName}")
            execute(c, s"CREATE INDEX ${i.schemifierName} ON ${i.table} (${i.columns})")
          }
          execute(c, s"DELETE FROM DATABASECHANGELOG WHERE ID = '$id'")
        }
      }

      LiquibaseSchemaSetup.bringUpToDate(dataSource)

      withConnection { c =>
        val builtAgain = changesets.flatMap(_._2).map(_.changelogName).filter(indexExists(c, _))
        builtAgain shouldBe empty
      }
    } finally withConnection(execute(_, "DROP ALL OBJECTS"))
  }
}

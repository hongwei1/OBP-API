package com.tesobe.obpproducts

import com.openbankproject.commons.dto._
import com.openbankproject.commons.model._
import com.openbankproject.commons.model.enums.ProductAttributeType
import com.openbankproject.commons.util.JsonSerializers
import com.tesobe.obpservicekit.{ApiError, Database, DbConfig, ObpIdentity, Request}
import org.json4s._
import org.json4s.native.JsonMethods.parse
import org.json4s.native.Serialization.write
import org.scalatest.BeforeAndAfterEach
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** Sends each connector call as OBP-API does and reads the answer as OBP-API does. */
class ProductHandlerSpec extends AnyFlatSpec with Matchers with BeforeAndAfterEach {
  private implicit val formats: Formats = JsonSerializers.nullTolerateFormats

  private var db: Database = _
  private var store: ProductStore = _
  private var handler: ProductHandler = _

  override def beforeEach(): Unit = {
    db = new Database(DbConfig(s"jdbc:h2:mem:products_${System.nanoTime()};MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "", 2), "test", ProductStore.schema)
    db.migrate()
    store = new ProductStore(db)
    handler = new ProductHandler(store)
  }

  override def afterEach(): Unit = db.close()

  private val cc = OutboundAdapterCallContext(correlationId = "corr-1")
  private def call(name: String, request: AnyRef): JValue = parse(handler.handle(name, write(request)))
  private def save(code: String, parent: Option[String], name: String = "A product", bank: String = "bank-1") =
    call("obp_create_or_update_product", OutBoundCreateOrUpdateProduct(cc, bank, code, parent, name, "cat", "fam", "super",
      "https://more", "https://terms", "details", "description", "lic-1", "CC-BY")).extract[InBoundCreateOrUpdateProduct]
  private def attribute(code: String, id: Option[String], name: String, value: String) =
    call("obp_create_or_update_product_attribute", OutBoundCreateOrUpdateProductAttribute(cc, BankId("bank-1"), ProductCode(code), id,
      name, ProductAttributeType.STRING, value, None))

  "The tables" should "be created again without an error, as on every start" in {
    db.migrate()
  }

  "A product" should "be stored, read back and updated" in {
    save("savings", None).data.meta shouldBe Meta(License("lic-1", "CC-BY"))
    val read = call("obp_get_product", OutBoundGetProduct(cc, BankId("bank-1"), ProductCode("savings"))).extract[InBoundGetProduct]
    read.inboundAdapterCallContext.correlationId shouldBe "corr-1"
    read.data.name shouldBe "A product"
    save("savings", None, name = "Renamed")
    call("obp_get_products", OutBoundGetProducts(cc, BankId("bank-1"), Nil)).extract[InBoundGetProducts].data.map(p => (p.code.value, p.name)) shouldBe
      List(("savings", "Renamed"))
  }

  it should "come back as null data, which OBP-API reads as not found, when unknown" in {
    (call("obp_get_product", OutBoundGetProduct(cc, BankId("bank-1"), ProductCode("none"))) \ "data") shouldBe JNull
  }

  it should "keep its parent when it is updated without one, and list the parents in its tree" in {
    save("base", None)
    save("child", Some("base"))
    save("grandchild", Some("child"))
    save("child", None, name = "Child again")
    call("obp_get_product_tree", OutBoundGetProductTree(cc, BankId("bank-1"), ProductCode("grandchild"))).extract[InBoundGetProductTree]
      .data.map(_.code.value) shouldBe List("grandchild", "child", "base")
  }

  it should "end its tree at a cycle" in {
    save("a", Some("b"))
    save("b", Some("a"))
    call("obp_get_product_tree", OutBoundGetProductTree(cc, BankId("bank-1"), ProductCode("a"))).extract[InBoundGetProductTree]
      .data.map(_.code.value) shouldBe List("a", "b")
  }

  "The products of a bank" should "be filtered by attribute values, as in OBP-API" in {
    save("p1", None); save("p2", None); save("p3", None); save("p1", None, bank = "bank-2")
    attribute("p1", None, "tier", "gold")
    attribute("p2", None, "tier", "silver")
    attribute("p3", None, "region", "eu")
    def codes(params: List[GetProductsParam]) =
      call("obp_get_products", OutBoundGetProducts(cc, BankId("bank-1"), params)).extract[InBoundGetProducts].data.map(_.code.value)
    codes(Nil) shouldBe List("p1", "p2", "p3")
    codes(List(GetProductsParam("tier", List("gold")))) shouldBe List("p1")
    codes(List(GetProductsParam("tier", List("gold", "silver")))) shouldBe List("p1", "p2")
    codes(List(GetProductsParam("tier", List("gold")), GetProductsParam("region", List("eu")))) shouldBe List("p1", "p3")
  }

  it should "refuse a tag filter with an OBP error, as the tags stay in OBP-API" in {
    val answer = call("obp_get_products", OutBoundGetProducts(cc, BankId("bank-1"), List(GetProductsParam("tag", List("x")))))
    (answer \ "code") shouldBe JInt(400)
    (answer \ "message").extract[String] should startWith("OBP-10010")
  }

  "A product attribute" should "be created with a new id, updated by its id, and deleted" in {
    save("p1", None)
    val created = attribute("p1", None, "tier", "gold").extract[InBoundCreateOrUpdateProductAttribute].data
    created.isActive shouldBe Some(true)
    attribute("p1", Some(created.productAttributeId), "tier", "platinum")
    call("obp_get_product_attribute_by_id", OutBoundGetProductAttributeById(cc, created.productAttributeId))
      .extract[InBoundGetProductAttributeById].data.value shouldBe "platinum"
    call("obp_get_product_attributes_by_bank_and_code", OutBoundGetProductAttributesByBankAndCode(cc, BankId("bank-1"), ProductCode("p1")))
      .extract[InBoundGetProductAttributesByBankAndCode].data.size shouldBe 1
    call("obp_delete_product_attribute", OutBoundDeleteProductAttribute(cc, created.productAttributeId)).extract[InBoundDeleteProductAttribute].data shouldBe true
    call("obp_delete_product_attribute", OutBoundDeleteProductAttribute(cc, created.productAttributeId)).extract[InBoundDeleteProductAttribute].data shouldBe false
  }

  it should "refuse an update of an unknown id with the OBP error" in {
    (attribute("p1", Some("missing"), "tier", "gold") \ "message").extract[String] should startWith("OBP-30154")
  }

  "A product fee" should "be created, listed, read, updated and deleted" in {
    def fee(id: Option[String], amount: BigDecimal, active: Boolean = true) =
      call("obp_create_or_update_product_fee", OutBoundCreateOrUpdateProductFee(cc, BankId("bank-1"), ProductCode("p1"), id, "Monthly",
        active, "info", "EUR", amount, "MONTHLY", "FEE")).extract[InBoundCreateOrUpdateProductFee].data
    val created = fee(None, BigDecimal("2.50"))
    fee(Some(created.productFeeId), BigDecimal("3.00"))
    call("obp_get_product_fee_by_id", OutBoundGetProductFeeById(cc, created.productFeeId)).extract[InBoundGetProductFeeById].data.amount shouldBe BigDecimal("3.00")
    call("obp_get_product_fees_from_provider", OutBoundGetProductFeesFromProvider(cc, BankId("bank-1"), ProductCode("p1")))
      .extract[InBoundGetProductFeesFromProvider].data.map(_.productFeeId) shouldBe List(created.productFeeId)
    call("obp_delete_product_fee", OutBoundDeleteProductFee(cc, created.productFeeId)).extract[InBoundDeleteProductFee].data shouldBe true
    val unknown = call("obp_create_or_update_product_fee", OutBoundCreateOrUpdateProductFee(cc, BankId("bank-1"), ProductCode("p1"),
      Some("missing"), "x", true, "", "EUR", 1, "", ""))
    (unknown \ "message").extract[String] should startWith("OBP-30117")
  }

  "A product collection" should "replace its members when saved again" in {
    call("obp_get_or_create_product_collection", OutBoundGetOrCreateProductCollection(cc, "c1", List("p1", "p2")))
    call("obp_get_or_create_product_collection", OutBoundGetOrCreateProductCollection(cc, "c1", List("p3")))
      .extract[InBoundGetOrCreateProductCollection].data shouldBe List(ProductCollectionCommons("c1", "p3"))
    call("obp_get_product_collection", OutBoundGetProductCollection(cc, "c1")).extract[InBoundGetProductCollection].data.map(_.productCode) shouldBe List("p3")
  }

  it should "list its items with their products and attributes" in {
    save("p1", None)
    attribute("p1", None, "tier", "gold")
    call("obp_get_or_create_product_collection_item", OutBoundGetOrCreateProductCollectionItem(cc, "c1", List("p1")))
    call("obp_get_product_collection_item", OutBoundGetProductCollectionItem(cc, "c1")).extract[InBoundGetProductCollectionItem]
      .data.map(_.memberProductCode) shouldBe List("p1")
    val tree = call("obp_get_product_collection_items_tree", OutBoundGetProductCollectionItemsTree(cc, "c1", "bank-1"))
      .extract[InBoundGetProductCollectionItemsTree].data
    tree.map(t => (t.product.code.value, t.attributes.map(_.value))) shouldBe List(("p1", List("gold")))
  }

  "The handler" should "answer every product call of the connector" in {
    handler.callNames.size shouldBe 17
  }

  // ---- the service's own endpoint

  private val identity = new ObpIdentity("http://unused", cacheSeconds = 0, fetch = Some { credentials =>
    credentials.getOrElse("authorization", "") match {
      case "DirectLogin token=plain" => (200, """{"user_id":"u-2","username":"plain","entitlements":{"list":[]}}""")
      case _ => (401, """{"code":401,"message":"OBP-20001: User not logged in. Authentication is required!"}""")
    }
  })

  private def feeSummary(code: String, authorization: String) = {
    val route = new ProductApi(store, identity).routes.head
    val path = s"/obp-products/v1/banks/bank-1/products/$code/fee-summary"
    val params = route.matches("GET", path.split("/").toList.filter(_.nonEmpty)).get
    route.handler(Request("GET", path, params, Map.empty, if (authorization.isEmpty) Map.empty else Map("authorization" -> authorization), ""))
  }

  "GET fee-summary" should "need a logged in user and a known product" in {
    intercept[ApiError](feeSummary("p1", "")).status shouldBe 401
    intercept[ApiError](feeSummary("p1", "DirectLogin token=plain")).status shouldBe 404
  }

  it should "add up the active fees per currency" in {
    save("base", None)
    save("p1", Some("base"))
    Seq(("EUR", "2.50", true), ("EUR", "1.25", true), ("USD", "4", true), ("EUR", "100", false)).foreach { case (currency, amount, active) =>
      call("obp_create_or_update_product_fee", OutBoundCreateOrUpdateProductFee(cc, BankId("bank-1"), ProductCode("p1"), None, "f",
        active, "", currency, BigDecimal(amount), "MONTHLY", "FEE"))
    }
    val response = feeSummary("p1", "DirectLogin token=plain")
    response.status shouldBe 200
    val body = response.json
    (body \ "parent_product_codes") shouldBe JArray(List(JString("base")))
    (body \ "active_fees") shouldBe JInt(3)
    (body \ "inactive_fees") shouldBe JInt(1)
    (body \ "totals").extract[List[FeeTotalJson]] shouldBe List(FeeTotalJson("EUR", "3.75"), FeeTotalJson("USD", "4"))
  }
}

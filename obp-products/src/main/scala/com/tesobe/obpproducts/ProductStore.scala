package com.tesobe.obpproducts

import com.openbankproject.commons.dto.{GetProductsParam, ProductCollectionItemsTree}
import com.openbankproject.commons.model._
import com.openbankproject.commons.model.enums.ProductAttributeType
import com.openbankproject.commons.util.JsonSerializers
import com.tesobe.obpservicekit.{Database, DocumentTable, Documents, Refused}
import org.json4s.Formats

import java.util.UUID

object ProductStore {
  val Products = DocumentTable("products", List("bank_id", "code"))
  val Attributes = DocumentTable("product_attributes", List("bank_id", "product_code"))
  val Fees = DocumentTable("product_fees", List("bank_id", "product_code"))
  val Collections = DocumentTable("product_collections", List("collection_code"))
  val CollectionItems = DocumentTable("product_collection_items", List("collection_code"))

  val schema: Seq[String] = List(Products, Attributes, Fees, Collections, CollectionItems).flatMap(_.ddl)

  val ProductNotFoundByProductCode = "OBP-30011: Product not found. Please specify a valid value for PRODUCT_CODE."
  val ProductAttributeNotFound = "OBP-30154: Product Attribute not found. Please specify a valid value for PRODUCT_ATTRIBUTE_ID for this BANK_ID and PRODUCT_CODE."
  val ProductFeeNotFoundById = "OBP-30117: Product Fee not found. Please specify a valid value for PRODUCT_FEE_ID."
  val TagFilterNotImplemented = "OBP-10010: Not Implemented obp-products cannot filter products by tag: the tags stay in OBP-API."
}

/** The products of the banks, with their attributes, fees and collections. */
class ProductStore(db: Database) {
  import ProductStore._
  private implicit val formats: Formats = JsonSerializers.nullTolerateFormats
  private val documents = new Documents(db)

  private def productId(bankId: String, code: String) = s"$bankId/$code"

  // ---- products

  def product(bankId: String, code: String): Option[ProductCommons] = documents.get[ProductCommons](Products, productId(bankId, code))

  def saveProduct(bankId: String, code: String, parentProductCode: Option[String], name: String, category: String, family: String,
                  superFamily: String, moreInfoUrl: String, termsAndConditionsUrl: String, details: String, description: String,
                  metaLicenceId: String, metaLicenceName: String): ProductCommons = {
    // As in OBP-API: an update keeps the parent product when none is given.
    val parent = parentProductCode.orElse(product(bankId, code).map(_.parentProductCode.value)).getOrElse("")
    val saved = ProductCommons(BankId(bankId), ProductCode(code), ProductCode(parent), name, category, family, superFamily, moreInfoUrl,
      termsAndConditionsUrl, details, description, Meta(License(metaLicenceId, metaLicenceName)))
    documents.put(Products, productId(bankId, code), Map("bank_id" -> bankId, "code" -> code), saved)
    saved
  }

  /**
    * The products of a bank. A product is listed when one of its attributes has one of the given
    * values of one of the named attributes, as in OBP-API.
    */
  def products(bankId: String, params: List[GetProductsParam]): List[ProductCommons] = {
    if (params.exists(_.name.equalsIgnoreCase("tag"))) throw new Refused(400, TagFilterNotImplemented)
    val all = documents.find[ProductCommons](Products, "bank_id" -> bankId)
    if (params.isEmpty) all
    else {
      val codes = documents.find[ProductAttributeCommons](Attributes, "bank_id" -> bankId)
        .filter(a => params.exists(p => p.name == a.name && p.value.contains(a.value))).map(_.productCode.value).toSet
      all.filter(p => codes.contains(p.code.value))
    }
  }

  /** The product followed by its parent, the parent's parent and so on. A cycle ends the list. */
  def productTree(bankId: String, code: String): List[ProductCommons] = {
    def walk(code: String, seen: Set[String]): List[ProductCommons] = product(bankId, code) match {
      case Some(p) if seen.contains(p.code.value) => Nil
      case Some(p) if p.parentProductCode.value.nonEmpty => p :: walk(p.parentProductCode.value, seen + p.code.value)
      case Some(p) => List(p)
      case None => Nil
    }
    walk(code, Set.empty)
  }

  // ---- attributes

  def attribute(id: String): Option[ProductAttributeCommons] = documents.get[ProductAttributeCommons](Attributes, id)

  def attributes(bankId: String, productCode: String): List[ProductAttributeCommons] =
    documents.find[ProductAttributeCommons](Attributes, "bank_id" -> bankId, "product_code" -> productCode)

  /** Creates an attribute when no id is given, and updates the attribute with the id otherwise. */
  def saveAttribute(bankId: String, productCode: String, id: Option[String], name: String, attributeType: ProductAttributeType.Value,
                    value: String, isActive: Option[Boolean]): ProductAttributeCommons = {
    if (id.exists(attribute(_).isEmpty)) throw new Refused(404, ProductAttributeNotFound)
    val saved = ProductAttributeCommons(BankId(bankId), ProductCode(productCode), id.getOrElse(UUID.randomUUID().toString), name,
      attributeType, value, Some(isActive.getOrElse(true)))
    documents.put(Attributes, saved.productAttributeId, Map("bank_id" -> bankId, "product_code" -> productCode), saved)
    saved
  }

  def deleteAttribute(id: String): Boolean = documents.delete(Attributes, id)

  // ---- fees

  def fee(id: String): Option[ProductFeeTraitCommons] = documents.get[ProductFeeTraitCommons](Fees, id)

  def fees(bankId: String, productCode: String): List[ProductFeeTraitCommons] =
    documents.find[ProductFeeTraitCommons](Fees, "bank_id" -> bankId, "product_code" -> productCode)

  def saveFee(bankId: String, productCode: String, id: Option[String], name: String, isActive: Boolean, moreInfo: String,
              currency: String, amount: BigDecimal, frequency: String, feeType: String): ProductFeeTraitCommons = {
    if (id.exists(fee(_).isEmpty)) throw new Refused(404, ProductFeeNotFoundById)
    val saved = ProductFeeTraitCommons(BankId(bankId), ProductCode(productCode), id.getOrElse(UUID.randomUUID().toString), name,
      isActive, moreInfo, currency, amount, frequency, feeType)
    documents.put(Fees, saved.productFeeId, Map("bank_id" -> bankId, "product_code" -> productCode), saved)
    saved
  }

  def deleteFee(id: String): Boolean = documents.delete(Fees, id)

  // ---- collections: saving a collection replaces its members

  def collection(code: String): List[ProductCollectionCommons] = documents.find[ProductCollectionCommons](Collections, "collection_code" -> code)

  def saveCollection(code: String, productCodes: List[String]): List[ProductCollectionCommons] = {
    documents.deleteWhere(Collections, "collection_code" -> code)
    productCodes.map { productCode =>
      val saved = ProductCollectionCommons(code, productCode)
      documents.put(Collections, s"$code/$productCode", Map("collection_code" -> code), saved)
      saved
    }
  }

  def collectionItems(code: String): List[ProductCollectionItemCommons] =
    documents.find[ProductCollectionItemCommons](CollectionItems, "collection_code" -> code)

  def saveCollectionItems(code: String, memberProductCodes: List[String]): List[ProductCollectionItemCommons] = {
    documents.deleteWhere(CollectionItems, "collection_code" -> code)
    memberProductCodes.map { productCode =>
      val saved = ProductCollectionItemCommons(code, productCode)
      documents.put(CollectionItems, s"$code/$productCode", Map("collection_code" -> code), saved)
      saved
    }
  }

  /** Each member of the collection with its product and the product's attributes. A member with no product fails, as in OBP-API. */
  def collectionItemsTree(code: String, bankId: String): List[ProductCollectionItemsTree] =
    collectionItems(code).map { item =>
      val member = product(bankId, item.memberProductCode).getOrElse(throw new IllegalStateException("There is no product"))
      ProductCollectionItemsTree(item, member, attributes(bankId, member.code.value))
    }
}

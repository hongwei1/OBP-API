package com.tesobe.obpproducts

import com.openbankproject.commons.dto._
import com.tesobe.obpservicekit.ConnectorHandler
import org.json4s._

/** Answers the product calls of OBP-API's RabbitMQ connector. */
class ProductHandler(store: ProductStore) extends ConnectorHandler("obp-products") {

  override protected val calls: Map[String, JValue => InBoundTrait[_]] = Map(
    "obp_get_products" -> { json =>
      val req = json.extract[OutBoundGetProducts]
      InBoundGetProducts(inbound(req.outboundAdapterCallContext), okStatus, store.products(req.bankId.value, req.params))
    },
    "obp_get_product" -> { json =>
      val req = json.extract[OutBoundGetProduct]
      InBoundGetProduct(inbound(req.outboundAdapterCallContext), okStatus, store.product(req.bankId.value, req.productCode.value).orNull)
    },
    "obp_get_product_tree" -> { json =>
      val req = json.extract[OutBoundGetProductTree]
      InBoundGetProductTree(inbound(req.outboundAdapterCallContext), okStatus, store.productTree(req.bankId.value, req.productCode.value))
    },
    "obp_create_or_update_product" -> { json =>
      val req = json.extract[OutBoundCreateOrUpdateProduct]
      InBoundCreateOrUpdateProduct(inbound(req.outboundAdapterCallContext), okStatus, store.saveProduct(req.bankId, req.code,
        req.parentProductCode, req.name, req.category, req.family, req.superFamily, req.moreInfoUrl, req.termsAndConditionsUrl,
        req.details, req.description, req.metaLicenceId, req.metaLicenceName))
    },
    "obp_create_or_update_product_attribute" -> { json =>
      val req = json.extract[OutBoundCreateOrUpdateProductAttribute]
      InBoundCreateOrUpdateProductAttribute(inbound(req.outboundAdapterCallContext), okStatus, store.saveAttribute(req.bankId.value,
        req.productCode.value, req.productAttributeId, req.name, req.productAttributeType, req.value, req.isActive))
    },
    "obp_get_product_attribute_by_id" -> { json =>
      val req = json.extract[OutBoundGetProductAttributeById]
      InBoundGetProductAttributeById(inbound(req.outboundAdapterCallContext), okStatus, store.attribute(req.productAttributeId).orNull)
    },
    "obp_get_product_attributes_by_bank_and_code" -> { json =>
      val req = json.extract[OutBoundGetProductAttributesByBankAndCode]
      InBoundGetProductAttributesByBankAndCode(inbound(req.outboundAdapterCallContext), okStatus,
        store.attributes(req.bank.value, req.productCode.value))
    },
    "obp_delete_product_attribute" -> { json =>
      val req = json.extract[OutBoundDeleteProductAttribute]
      InBoundDeleteProductAttribute(inbound(req.outboundAdapterCallContext), okStatus, store.deleteAttribute(req.productAttributeId))
    },
    "obp_create_or_update_product_fee" -> { json =>
      val req = json.extract[OutBoundCreateOrUpdateProductFee]
      InBoundCreateOrUpdateProductFee(inbound(req.outboundAdapterCallContext), okStatus, store.saveFee(req.bankId.value,
        req.productCode.value, req.productFeeId, req.name, req.isActive, req.moreInfo, req.currency, req.amount, req.frequency, req.`type`))
    },
    "obp_get_product_fees_from_provider" -> { json =>
      val req = json.extract[OutBoundGetProductFeesFromProvider]
      InBoundGetProductFeesFromProvider(inbound(req.outboundAdapterCallContext), okStatus, store.fees(req.bankId.value, req.productCode.value))
    },
    "obp_get_product_fee_by_id" -> { json =>
      val req = json.extract[OutBoundGetProductFeeById]
      InBoundGetProductFeeById(inbound(req.outboundAdapterCallContext), okStatus, store.fee(req.productFeeId).orNull)
    },
    "obp_delete_product_fee" -> { json =>
      val req = json.extract[OutBoundDeleteProductFee]
      InBoundDeleteProductFee(inbound(req.outboundAdapterCallContext), okStatus, store.deleteFee(req.productFeeId))
    },
    "obp_get_or_create_product_collection" -> { json =>
      val req = json.extract[OutBoundGetOrCreateProductCollection]
      InBoundGetOrCreateProductCollection(inbound(req.outboundAdapterCallContext), okStatus, store.saveCollection(req.collectionCode, req.productCodes))
    },
    "obp_get_product_collection" -> { json =>
      val req = json.extract[OutBoundGetProductCollection]
      InBoundGetProductCollection(inbound(req.outboundAdapterCallContext), okStatus, store.collection(req.collectionCode))
    },
    "obp_get_or_create_product_collection_item" -> { json =>
      val req = json.extract[OutBoundGetOrCreateProductCollectionItem]
      InBoundGetOrCreateProductCollectionItem(inbound(req.outboundAdapterCallContext), okStatus,
        store.saveCollectionItems(req.collectionCode, req.memberProductCodes))
    },
    "obp_get_product_collection_item" -> { json =>
      val req = json.extract[OutBoundGetProductCollectionItem]
      InBoundGetProductCollectionItem(inbound(req.outboundAdapterCallContext), okStatus, store.collectionItems(req.collectionCode))
    },
    "obp_get_product_collection_items_tree" -> { json =>
      val req = json.extract[OutBoundGetProductCollectionItemsTree]
      InBoundGetProductCollectionItemsTree(inbound(req.outboundAdapterCallContext), okStatus,
        store.collectionItemsTree(req.collectionCode, req.bankId))
    }
  )
}

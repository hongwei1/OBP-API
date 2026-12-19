package com.tesobe.obpproducts

import com.tesobe.obpservicekit.{ApiError, HttpApi, ObpIdentity, Response, Route}

case class FeeTotalJson(currency: String, amount: String)
case class FeeSummaryJson(bank_id: String, product_code: String, parent_product_codes: List[String], active_fees: Int,
                          inactive_fees: Int, totals: List[FeeTotalJson])

/**
  * The endpoints this service adds on top of the product endpoints of OBP-API. They are released
  * with this service, so adding one does not need a new OBP-API.
  */
class ProductApi(store: ProductStore, identity: ObpIdentity) {
  private val base = "/obp-products/v1"

  private val feeSummary = Route("GET", s"$base/banks/BANK_ID/products/PRODUCT_CODE/fee-summary",
    "The fees of a product added up per currency, with the codes of its parent products", "A logged in user", { request =>
      identity.caller(request)
      val bankId = request.param("BANK_ID")
      val code = request.param("PRODUCT_CODE")
      val tree = store.productTree(bankId, code)
      if (tree.isEmpty) throw new ApiError(404, ProductStore.ProductNotFoundByProductCode)
      val fees = store.fees(bankId, code)
      val active = fees.filter(_.isActive)
      Response(200, HttpApi.json(FeeSummaryJson(bankId, code, tree.drop(1).map(_.code.value), active.size, fees.size - active.size,
        active.groupBy(_.currency).toList.sortBy(_._1).map { case (currency, list) => FeeTotalJson(currency, list.map(_.amount).sum.toString) })))
    })

  val routes: List[Route] = List(feeSummary)
}

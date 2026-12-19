package com.tesobe.obpfx

import com.tesobe.obpservicekit.{ApiError, HttpApi, ObpIdentity, Response, Route}

import scala.util.Try

case class ConversionJson(bank_id: String, from_currency: String, to_currency: String, amount: String, converted_amount: String,
                          rate: String, effective_date: String)

/**
  * The endpoints this service adds on top of the FX endpoints of OBP-API. They are released with
  * this service, so adding one does not need a new OBP-API.
  */
class FxApi(store: FxStore, identity: ObpIdentity) {
  private val base = "/obp-fx/v1"
  val FxRateNotFound = "OBP-10004: ISO Currency code combination not supported for FX. Please modify the FROM_CURRENCY_CODE or TO_CURRENCY_CODE. "

  private val convert = Route("GET", s"$base/banks/BANK_ID/fx/FROM_CURRENCY_CODE/TO_CURRENCY_CODE/convert",
    "An amount converted at the bank's current rate. Give the amount as the query parameter amount", "A logged in user", { request =>
      identity.caller(request)
      val bankId = request.param("BANK_ID")
      val from = request.param("FROM_CURRENCY_CODE")
      val to = request.param("TO_CURRENCY_CODE")
      val amount = request.query.get("amount").flatMap(a => Try(BigDecimal(a)).toOption)
        .getOrElse(throw new ApiError(400, "OBP-10001: Incorrect json format. The query parameter amount must be a number."))
      val stored = store.rate(bankId, from, to).getOrElse(throw new ApiError(404, FxRateNotFound))
      // A rate stored for the opposite pair converts with its inverse value.
      val rate = if (stored.fromCurrencyCode == from) stored.conversionValue else stored.inverseConversionValue
      Response(200, HttpApi.json(ConversionJson(bankId, from, to, amount.toString, (amount * BigDecimal(rate)).setScale(2, BigDecimal.RoundingMode.HALF_EVEN).toString,
        BigDecimal(rate).toString, stored.effectiveDate.toInstant.toString)))
    })

  val routes: List[Route] = List(convert)
}

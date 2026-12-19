package com.tesobe.obpmandates

import com.tesobe.obpservicekit.{HttpApi, ObpIdentity, Response, Route}

case class MandateSummaryJson(
  bank_id: String,
  account_id: String,
  mandates: Int,
  active_mandates: Int,
  expired_mandates: Int,
  provisions: Int,
  signatory_panels: Int,
  standing_orders: Int,
  direct_debits: Int
)

/**
  * The endpoints this service adds on top of the mandate endpoints of OBP-API. They are released
  * with this service, so adding one does not need a new OBP-API.
  */
class MandateApi(store: MandateStore, identity: ObpIdentity) {
  private val base = "/obp-mandates/v1"
  private val summaryRoles = List("CanGetMandate")

  private val summary = Route("GET", s"$base/banks/BANK_ID/accounts/ACCOUNT_ID/mandates/summary",
    "The mandates of an account in one answer: how many there are, how many are active or past their end date, " +
      "and the number of provisions, signatory panels, standing orders and direct debits",
    summaryRoles.mkString(" or "), { request =>
      val bankId = request.param("BANK_ID")
      val accountId = request.param("ACCOUNT_ID")
      identity.requireOneOf(identity.caller(request), bankId, summaryRoles)
      val mandates = store.mandates(bankId, accountId)
      val now = System.currentTimeMillis()
      Response(200, HttpApi.json(MandateSummaryJson(
        bank_id = bankId,
        account_id = accountId,
        mandates = mandates.size,
        active_mandates = mandates.count(_.status == "ACTIVE"),
        expired_mandates = mandates.count(m => m.validTo != null && m.validTo.getTime < now),
        provisions = mandates.map(m => store.provisions(m.mandateId).size).sum,
        signatory_panels = mandates.map(m => store.panels(m.mandateId).size).sum,
        standing_orders = store.standingOrders(bankId, accountId).size,
        direct_debits = store.directDebits(bankId, accountId).size
      )))
    })

  val routes: List[Route] = List(summary)
}

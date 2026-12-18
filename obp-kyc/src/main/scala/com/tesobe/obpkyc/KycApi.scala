package com.tesobe.obpkyc

import com.tesobe.obpservicekit.{HttpApi, ObpIdentity, Response, Route}

case class KycSummaryJson(
  bank_id: String,
  customer_id: String,
  kyc_ok: Option[Boolean],
  checks: Int,
  satisfied_checks: Int,
  documents: Int,
  expired_documents: Int,
  media: Int,
  tax_residences: Int
)

/**
  * The endpoints this service adds on top of the KYC endpoints of OBP-API. They are released
  * with this service, so adding one does not need a new OBP-API.
  */
class KycApi(store: KycStore, identity: ObpIdentity) {
  private val base = "/obp-kyc/v1"
  private val summaryRoles = List("CanGetAnyKycChecks", "CanGetAnyKycDocuments", "CanGetAnyKycStatuses")

  private val summary = Route("GET", s"$base/banks/BANK_ID/customers/CUSTOMER_ID/kyc-summary",
    "The KYC state of a customer in one answer: the status and the number of checks, documents, media and tax residences",
    summaryRoles.mkString(" or "), { request =>
      val bankId = request.param("BANK_ID")
      val customerId = request.param("CUSTOMER_ID")
      identity.requireOneOf(identity.caller(request), bankId, summaryRoles)
      val checks = store.checks(customerId).filter(_.bankId == bankId)
      val documents = store.documents(customerId).filter(_.bankId == bankId)
      val now = System.currentTimeMillis()
      Response(200, HttpApi.json(KycSummaryJson(
        bank_id = bankId,
        customer_id = customerId,
        kyc_ok = store.statuses(customerId).find(_.bankId == bankId).map(_.ok),
        checks = checks.size,
        satisfied_checks = checks.count(_.satisfied),
        documents = documents.size,
        expired_documents = documents.count(d => d.expiryDate != null && d.expiryDate.getTime < now),
        media = store.medias(customerId).count(_.bankId == bankId),
        tax_residences = store.taxResidences(customerId).size
      )))
    })

  val routes: List[Route] = List(summary)
}

package com.tesobe.obpkyc

import com.openbankproject.commons.dto._
import com.openbankproject.commons.model._
import com.tesobe.obpservicekit.{ConnectorHandler, Refused}
import org.json4s._

/**
  * The connector calls about KYC and tax residences. Each key is the name that
  * RabbitMQConnector_vOct2024 in OBP-API sends for the Connector method.
  *
  * The store throws Refused for an id another customer already uses. The client then sees the
  * same error as with the local store of OBP-API.
  */
class KycHandler(store: KycStore) extends ConnectorHandler("obp-kyc") {

  override protected val calls: Map[String, JValue => InBoundTrait[_]] = Map(
    "obp_get_kyc_checks" -> { json =>
      val req = json.extract[OutBoundGetKycChecks]
      InBoundGetKycChecks(inbound(req.outboundAdapterCallContext), okStatus, store.checks(req.customerId))
    },
    "obp_get_kyc_documents" -> { json =>
      val req = json.extract[OutBoundGetKycDocuments]
      InBoundGetKycDocuments(inbound(req.outboundAdapterCallContext), okStatus, store.documents(req.customerId))
    },
    "obp_get_kyc_medias" -> { json =>
      val req = json.extract[OutBoundGetKycMedias]
      InBoundGetKycMedias(inbound(req.outboundAdapterCallContext), okStatus, store.medias(req.customerId))
    },
    "obp_get_kyc_statuses" -> { json =>
      val req = json.extract[OutBoundGetKycStatuses]
      InBoundGetKycStatuses(inbound(req.outboundAdapterCallContext), okStatus, store.statuses(req.customerId))
    },
    "obp_create_or_update_kyc_check" -> { json =>
      val req = json.extract[OutBoundCreateOrUpdateKycCheck]
      val saved = store.saveCheck(KycCheckCommons(req.bankId, req.customerId, req.id, req.customerNumber, req.date, req.how,
        req.staffUserId, req.mStaffName, req.mSatisfied, req.comments))
      InBoundCreateOrUpdateKycCheck(inbound(req.outboundAdapterCallContext), okStatus, saved)
    },
    "obp_create_or_update_kyc_document" -> { json =>
      val req = json.extract[OutBoundCreateOrUpdateKycDocument]
      InBoundCreateOrUpdateKycDocument(inbound(req.outboundAdapterCallContext), okStatus, store.saveDocument(KycDocumentCommons(
        req.bankId, req.customerId, req.id, req.customerNumber, req.`type`, req.number, req.issueDate, req.issuePlace, req.expiryDate)))
    },
    "obp_create_or_update_kyc_media" -> { json =>
      val req = json.extract[OutBoundCreateOrUpdateKycMedia]
      InBoundCreateOrUpdateKycMedia(inbound(req.outboundAdapterCallContext), okStatus, store.saveMedia(KycMediaCommons(
        req.bankId, req.customerId, req.id, req.customerNumber, req.`type`, req.url, req.date, req.relatesToKycDocumentId, req.relatesToKycCheckId)))
    },
    "obp_create_or_update_kyc_status" -> { json =>
      val req = json.extract[OutBoundCreateOrUpdateKycStatus]
      val saved = store.saveStatus(KycStatusCommons(req.bankId, req.customerId, req.customerNumber, req.ok, req.date))
      InBoundCreateOrUpdateKycStatus(inbound(req.outboundAdapterCallContext), okStatus, saved)
    },
    "obp_get_tax_residence" -> { json =>
      val req = json.extract[OutBoundGetTaxResidence]
      InBoundGetTaxResidence(inbound(req.outboundAdapterCallContext), okStatus, store.taxResidences(req.customerId))
    },
    "obp_create_tax_residence" -> { json =>
      val req = json.extract[OutBoundCreateTaxResidence]
      InBoundCreateTaxResidence(inbound(req.outboundAdapterCallContext), okStatus,
        store.createTaxResidence(req.customerId, req.domain, req.taxNumber))
    },
    "obp_delete_tax_residence" -> { json =>
      val req = json.extract[OutBoundDeleteTaxResidence]
      if (!store.deleteTaxResidence(req.taxResourceId)) throw new Refused(404, KycStore.TaxResidenceNotFound)
      InBoundDeleteTaxResidence(inbound(req.outboundAdapterCallContext), okStatus, true)
    }
  )
}

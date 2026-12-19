package com.tesobe.obpmandates

import com.openbankproject.commons.dto._
import com.tesobe.obpservicekit.ConnectorHandler
import org.json4s._

/**
  * Answers the mandate, standing order and direct debit calls of OBP-API's RabbitMQ connector.
  * An unknown id answers `data: null`, which OBP-API reads as not found. A delete answers false
  * when there was nothing to delete, which OBP-API reads as not found too.
  */
class MandateHandler(store: MandateStore) extends ConnectorHandler("obp-mandates") {

  override protected val calls: Map[String, JValue => InBoundTrait[_]] = Map(
    "obp_create_mandate" -> { json =>
      val r = json.extract[OutBoundCreateMandate]
      InBoundCreateMandate(inbound(r.outboundAdapterCallContext), okStatus, store.createMandate(MandateCommons("", r.bankId.value,
        r.accountId.value, r.customerId, r.mandateName, r.mandateReference, r.legalText, r.description, r.status, r.validFrom,
        r.validTo, r.createdByUserId, r.createdByUserId)))
    },
    "obp_get_mandate_by_id" -> { json =>
      val r = json.extract[OutBoundGetMandateById]
      InBoundGetMandateById(inbound(r.outboundAdapterCallContext), okStatus, store.mandate(r.mandateId).orNull)
    },
    "obp_update_mandate" -> { json =>
      val r = json.extract[OutBoundUpdateMandate]
      InBoundUpdateMandate(inbound(r.outboundAdapterCallContext), okStatus, store.mandate(r.mandateId).map(m => store.saveMandate(m.copy(
        mandateName = r.mandateName, mandateReference = r.mandateReference, legalText = r.legalText, description = r.description,
        status = r.status, validFrom = r.validFrom, validTo = r.validTo, updatedByUserId = r.updatedByUserId))).orNull)
    },
    "obp_delete_mandate" -> { json =>
      val r = json.extract[OutBoundDeleteMandate]
      InBoundDeleteMandate(inbound(r.outboundAdapterCallContext), okStatus, store.deleteMandate(r.mandateId))
    },
    "obp_get_mandates_by_bank_and_account" -> { json =>
      val r = json.extract[OutBoundGetMandatesByBankAndAccount]
      InBoundGetMandatesByBankAndAccount(inbound(r.outboundAdapterCallContext), okStatus, store.mandates(r.bankId.value, r.accountId.value))
    },
    "obp_get_active_mandates_by_bank_and_account" -> { json =>
      val r = json.extract[OutBoundGetActiveMandatesByBankAndAccount]
      InBoundGetActiveMandatesByBankAndAccount(inbound(r.outboundAdapterCallContext), okStatus,
        store.activeMandates(r.bankId.value, r.accountId.value))
    },
    "obp_create_mandate_provision" -> { json =>
      val r = json.extract[OutBoundCreateMandateProvision]
      InBoundCreateMandateProvision(inbound(r.outboundAdapterCallContext), okStatus, store.createProvision(MandateProvisionCommons("",
        r.mandateId, r.provisionName, r.provisionDescription, r.legalReference, r.provisionType, r.conditions, r.signatoryRequirements,
        r.linkedViewId, r.linkedAbacRuleId, r.linkedChallengeType, r.isActive, r.sortOrder)))
    },
    "obp_get_mandate_provision_by_id" -> { json =>
      val r = json.extract[OutBoundGetMandateProvisionById]
      InBoundGetMandateProvisionById(inbound(r.outboundAdapterCallContext), okStatus, store.provision(r.provisionId).orNull)
    },
    "obp_get_mandate_provisions_by_mandate_id" -> { json =>
      val r = json.extract[OutBoundGetMandateProvisionsByMandateId]
      InBoundGetMandateProvisionsByMandateId(inbound(r.outboundAdapterCallContext), okStatus, store.provisions(r.mandateId))
    },
    "obp_update_mandate_provision" -> { json =>
      val r = json.extract[OutBoundUpdateMandateProvision]
      InBoundUpdateMandateProvision(inbound(r.outboundAdapterCallContext), okStatus, store.provision(r.provisionId).map(p =>
        store.saveProvision(p.copy(provisionName = r.provisionName, provisionDescription = r.provisionDescription,
          legalReference = r.legalReference, provisionType = r.provisionType, conditions = r.conditions,
          signatoryRequirements = r.signatoryRequirements, linkedViewId = r.linkedViewId, linkedAbacRuleId = r.linkedAbacRuleId,
          linkedChallengeType = r.linkedChallengeType, isActive = r.isActive, sortOrder = r.sortOrder))).orNull)
    },
    "obp_delete_mandate_provision" -> { json =>
      val r = json.extract[OutBoundDeleteMandateProvision]
      InBoundDeleteMandateProvision(inbound(r.outboundAdapterCallContext), okStatus, store.deleteProvision(r.provisionId))
    },
    "obp_create_signatory_panel" -> { json =>
      val r = json.extract[OutBoundCreateSignatoryPanel]
      InBoundCreateSignatoryPanel(inbound(r.outboundAdapterCallContext), okStatus,
        store.createPanel(SignatoryPanelCommons("", r.mandateId, r.panelName, r.description, r.userIds)))
    },
    "obp_get_signatory_panel_by_id" -> { json =>
      val r = json.extract[OutBoundGetSignatoryPanelById]
      InBoundGetSignatoryPanelById(inbound(r.outboundAdapterCallContext), okStatus, store.panel(r.panelId).orNull)
    },
    "obp_get_signatory_panels_by_mandate_id" -> { json =>
      val r = json.extract[OutBoundGetSignatoryPanelsByMandateId]
      InBoundGetSignatoryPanelsByMandateId(inbound(r.outboundAdapterCallContext), okStatus, store.panels(r.mandateId))
    },
    "obp_update_signatory_panel" -> { json =>
      val r = json.extract[OutBoundUpdateSignatoryPanel]
      InBoundUpdateSignatoryPanel(inbound(r.outboundAdapterCallContext), okStatus, store.panel(r.panelId).map(p =>
        store.savePanel(p.copy(panelName = r.panelName, description = r.description, userIds = r.userIds))).orNull)
    },
    "obp_delete_signatory_panel" -> { json =>
      val r = json.extract[OutBoundDeleteSignatoryPanel]
      InBoundDeleteSignatoryPanel(inbound(r.outboundAdapterCallContext), okStatus, store.deletePanel(r.panelId))
    },
    "obp_create_standing_order" -> { json =>
      val r = json.extract[OutBoundCreateStandingOrder]
      InBoundCreateStandingOrder(inbound(r.outboundAdapterCallContext), okStatus, store.createStandingOrder(r.bankId, r.accountId,
        r.customerId, r.userId, r.counterpartyId, r.amountValue, r.amountCurrency, r.whenFrequency, r.whenDetail, r.dateSigned,
        r.dateStarts, r.dateExpires))
    },
    "obp_create_direct_debit" -> { json =>
      val r = json.extract[OutBoundCreateDirectDebit]
      InBoundCreateDirectDebit(inbound(r.outboundAdapterCallContext), okStatus, store.createDirectDebit(r.bankId, r.accountId,
        r.customerId, r.userId, r.counterpartyId, r.dateSigned, r.dateStarts, r.dateExpires))
    }
  )
}

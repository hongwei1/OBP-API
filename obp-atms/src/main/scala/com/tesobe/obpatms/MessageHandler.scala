package com.tesobe.obpatms

import com.openbankproject.commons.dto._
import com.tesobe.obpservicekit.ConnectorHandler
import org.json4s._

/**
  * The connector calls about ATMs and branches. Each key is the name that
  * RabbitMQConnector_vOct2024 in OBP-API sends for the Connector method.
  *
  * A lookup that finds nothing answers `data: null` without an error. OBP-API reads that as
  * "not found" and answers with its own message for the endpoint (for example OBP-30015).
  */
class MessageHandler(atms: AtmRepo, branches: BranchRepo) extends ConnectorHandler("obp-atms") {

  override protected val calls: Map[String, JValue => InBoundTrait[_]] = Map(
    "obp_get_atm" -> { json =>
      val req = json.extract[OutBoundGetAtm]
      InBoundGetAtm(inbound(req.outboundAdapterCallContext), okStatus, atms.findOne(req.bankId, req.atmId).orNull)
    },
    "obp_get_atms" -> { json =>
      val req = json.extract[OutBoundGetAtms]
      InBoundGetAtms(inbound(req.outboundAdapterCallContext), okStatus, atms.findByBank(req.bankId))
    },
    "obp_get_branch" -> { json =>
      val req = json.extract[OutBoundGetBranch]
      InBoundGetBranch(inbound(req.outboundAdapterCallContext), okStatus, branches.findOne(req.bankId, req.branchId).orNull)
    },
    "obp_get_branches" -> { json =>
      val req = json.extract[OutBoundGetBranches]
      InBoundGetBranches(inbound(req.outboundAdapterCallContext), okStatus, branches.findByBank(req.bankId))
    },
    "obp_create_or_update_atm" -> { json =>
      val req = json.extract[OutBoundCreateOrUpdateAtm]
      InBoundCreateOrUpdateAtm(inbound(req.outboundAdapterCallContext), okStatus, atms.upsert(req.atm))
    },
    "obp_create_or_update_branch" -> { json =>
      val req = json.extract[OutBoundCreateOrUpdateBranch]
      InBoundCreateOrUpdateBranch(inbound(req.outboundAdapterCallContext), okStatus, branches.upsert(req.branch))
    },
    "obp_delete_atm" -> { json =>
      val req = json.extract[OutBoundDeleteAtm]
      InBoundDeleteAtm(inbound(req.outboundAdapterCallContext), okStatus, atms.delete(req.atm.bankId, req.atm.atmId))
    },
    "obp_update_atm_accessibility_features" -> { json =>
      val req = json.extract[OutBoundUpdateAtmAccessibilityFeatures]
      InBoundUpdateAtmAccessibilityFeatures(inbound(req.outboundAdapterCallContext), okStatus,
        atms.updateAccessibilityFeatures(req.bankId, req.atmId, req.accessibilityFeatures).orNull)
    },
    "obp_update_atm_location_categories" -> { json =>
      val req = json.extract[OutBoundUpdateAtmLocationCategories]
      InBoundUpdateAtmLocationCategories(inbound(req.outboundAdapterCallContext), okStatus,
        atms.updateLocationCategories(req.bankId, req.atmId, req.locationCategories).orNull)
    },
    "obp_update_atm_notes" -> { json =>
      val req = json.extract[OutBoundUpdateAtmNotes]
      InBoundUpdateAtmNotes(inbound(req.outboundAdapterCallContext), okStatus,
        atms.updateNotes(req.bankId, req.atmId, req.notes).orNull)
    },
    // The request carries the list of services in a field named supportedCurrencies. That is how
    // OutBoundUpdateAtmServices is declared in obp-commons. See AtmRepo.updateServices.
    "obp_update_atm_services" -> { json =>
      val req = json.extract[OutBoundUpdateAtmServices]
      InBoundUpdateAtmServices(inbound(req.outboundAdapterCallContext), okStatus,
        atms.updateServices(req.bankId, req.atmId, req.supportedCurrencies).orNull)
    },
    "obp_update_atm_supported_currencies" -> { json =>
      val req = json.extract[OutBoundUpdateAtmSupportedCurrencies]
      InBoundUpdateAtmSupportedCurrencies(inbound(req.outboundAdapterCallContext), okStatus,
        atms.updateSupportedCurrencies(req.bankId, req.atmId, req.supportedCurrencies).orNull)
    },
    "obp_update_atm_supported_languages" -> { json =>
      val req = json.extract[OutBoundUpdateAtmSupportedLanguages]
      InBoundUpdateAtmSupportedLanguages(inbound(req.outboundAdapterCallContext), okStatus,
        atms.updateSupportedLanguages(req.bankId, req.atmId, req.supportedLanguages).orNull)
    }
  )
}

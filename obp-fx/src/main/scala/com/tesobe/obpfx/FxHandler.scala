package com.tesobe.obpfx

import com.openbankproject.commons.dto._
import com.tesobe.obpservicekit.ConnectorHandler
import org.json4s._

/** Answers the exchange rate calls of OBP-API's RabbitMQ connector. */
class FxHandler(store: FxStore) extends ConnectorHandler("obp-fx") {

  override protected val calls: Map[String, JValue => InBoundTrait[_]] = Map(
    "obp_get_current_fx_rate" -> { json =>
      val req = json.extract[OutBoundGetCurrentFxRate]
      InBoundGetCurrentFxRate(inbound(req.outboundAdapterCallContext), okStatus,
        store.rate(req.bankId.value, req.fromCurrencyCode, req.toCurrencyCode).orNull)
    },
    "obp_create_or_update_fx_rate" -> { json =>
      val req = json.extract[OutBoundCreateOrUpdateFXRate]
      InBoundCreateOrUpdateFXRate(inbound(req.outboundAdapterCallContext), okStatus, store.save(req.bankId, req.fromCurrencyCode,
        req.toCurrencyCode, req.conversionValue, req.inverseConversionValue, req.effectiveDate))
    },
    "obp_get_current_currencies" -> { json =>
      val req = json.extract[OutBoundGetCurrentCurrencies]
      InBoundGetCurrentCurrencies(inbound(req.outboundAdapterCallContext), okStatus, store.currencies(req.bankId.value))
    }
  )
}

package com.tesobe.obpcards

import com.openbankproject.commons.dto._
import com.openbankproject.commons.model._
import com.tesobe.obpservicekit.ConnectorHandler
import org.json4s._

/**
  * Answers the card calls of OBP-API's RabbitMQ connector. Every card is answered with an account
  * that carries its ids only; OBP-API fills in the rest.
  */
class CardHandler(store: CardStore) extends ConnectorHandler("obp-cards") {
  import CardStore.{toCard, toCardCommons}

  private def fields(bankCardNumber: String, nameOnCard: String, cardType: String, issueNumber: String, serialNumber: String,
                     validFrom: java.util.Date, expires: java.util.Date, enabled: Boolean, cancelled: Boolean, onHotList: Boolean,
                     technology: String, networks: List[String], allows: List[String], accountId: String, bankId: String,
                     replacement: Option[CardReplacementInfo], pinResets: List[PinResetInfo], collected: Option[CardCollectionInfo],
                     posted: Option[CardPostedInfo], customerId: String) =
    CardFields(bankCardNumber, nameOnCard, cardType, issueNumber, serialNumber, validFrom, expires, enabled, cancelled, onHotList,
      technology, Option(networks).getOrElse(Nil), Option(allows).getOrElse(Nil), accountId, bankId, replacement,
      Option(pinResets).getOrElse(Nil), collected, posted, customerId)

  override protected val calls: Map[String, JValue => InBoundTrait[_]] = Map(
    "obp_create_physical_card" -> { json =>
      val r = json.extract[OutBoundCreatePhysicalCard]
      InBoundCreatePhysicalCard(inbound(r.outboundAdapterCallContext), okStatus, toCard(store.create(fields(r.bankCardNumber, r.nameOnCard,
        r.cardType, r.issueNumber, r.serialNumber, r.validFrom, r.expires, r.enabled, r.cancelled, r.onHotList, r.technology, r.networks,
        r.allows, r.accountId, r.bankId, r.replacement, r.pinResets, r.collected, r.posted, r.customerId), r.cvv, r.brand)))
    },
    "obp_create_physical_card_legacy" -> { json =>
      val r = json.extract[OutBoundCreatePhysicalCardLegacy]
      InBoundCreatePhysicalCardLegacy(inbound(r.outboundAdapterCallContext), okStatus, toCard(store.create(fields(r.bankCardNumber,
        r.nameOnCard, r.cardType, r.issueNumber, r.serialNumber, r.validFrom, r.expires, r.enabled, r.cancelled, r.onHotList,
        r.technology, r.networks, r.allows, r.accountId, r.bankId, r.replacement, r.pinResets, r.collected, r.posted, r.customerId),
        r.cvv, r.brand)))
    },
    "obp_update_physical_card" -> { json =>
      val r = json.extract[OutBoundUpdatePhysicalCard]
      InBoundUpdatePhysicalCard(inbound(r.outboundAdapterCallContext), okStatus, toCard(store.update(r.cardId, fields(r.bankCardNumber,
        r.nameOnCard, r.cardType, r.issueNumber, r.serialNumber, r.validFrom, r.expires, r.enabled, r.cancelled, r.onHotList,
        r.technology, r.networks, r.allows, r.accountId, r.bankId, r.replacement, r.pinResets, r.collected, r.posted, r.customerId))))
    },
    "obp_get_physical_card_for_bank" -> { json =>
      val r = json.extract[OutBoundGetPhysicalCardForBank]
      InBoundGetPhysicalCardForBank(inbound(r.outboundAdapterCallContext), okStatus, store.card(r.bankId.value, r.cardId).map(toCard).orNull)
    },
    "obp_get_physical_card_by_card_number" -> { json =>
      val r = json.extract[OutBoundGetPhysicalCardByCardNumber]
      InBoundGetPhysicalCardByCardNumber(inbound(r.outboundAdapterCallContext), okStatus,
        store.cardByNumber(r.bankCardNumber).map(toCardCommons).orNull)
    },
    "obp_delete_physical_card_for_bank" -> { json =>
      val r = json.extract[OutBoundDeletePhysicalCardForBank]
      InBoundDeletePhysicalCardForBank(inbound(r.outboundAdapterCallContext), okStatus, store.delete(r.bankId.value, r.cardId))
    },
    "obp_get_physical_cards_at_bank" -> { json =>
      val r = json.extract[OutBoundGetPhysicalCardsAtBank]
      InBoundGetPhysicalCardsAtBank(inbound(r.outboundAdapterCallContext), okStatus,
        store.cardsAtBank(r.bankId.value, r.customerId, r.accountId).map(toCard))
    },
    "obp_get_physical_cards_for_accounts" -> { json =>
      val r = json.extract[OutBoundGetPhysicalCardsForAccounts]
      InBoundGetPhysicalCardsForAccounts(inbound(r.outboundAdapterCallContext), okStatus, store.cardsOfAccounts(r.accounts).map(toCard))
    },
    "obp_get_status_of_credit_card_order" -> { json =>
      val r = json.extract[OutBoundGetStatusOfCreditCardOrder]
      // OBP-API answers this call with the same fixed example.
      InBoundGetStatusOfCreditCardOrder(inbound(r.outboundAdapterCallContext), okStatus, List(CardObjectJson("5", "good", "3")))
    },
    "obp_create_or_update_card_attribute" -> { json =>
      val r = json.extract[OutBoundCreateOrUpdateCardAttribute]
      InBoundCreateOrUpdateCardAttribute(inbound(r.outboundAdapterCallContext), okStatus,
        store.saveAttribute(r.bankId, r.cardId, r.cardAttributeId, r.name, r.cardAttributeType, r.value))
    },
    "obp_get_card_attribute_by_id" -> { json =>
      val r = json.extract[OutBoundGetCardAttributeById]
      InBoundGetCardAttributeById(inbound(r.outboundAdapterCallContext), okStatus, store.attribute(r.cardAttributeId).orNull)
    },
    "obp_get_card_attributes_from_provider" -> { json =>
      val r = json.extract[OutBoundGetCardAttributesFromProvider]
      InBoundGetCardAttributesFromProvider(inbound(r.outboundAdapterCallContext), okStatus, store.attributes(r.cardId))
    },
    "obp_delete_card_attribute" -> { json =>
      val r = json.extract[OutBoundDeleteCardAttribute]
      InBoundDeleteCardAttribute(inbound(r.outboundAdapterCallContext), okStatus, store.deleteAttribute(r.cardAttributeId))
    }
  )
}

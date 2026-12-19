package com.tesobe.obpcards

import com.tesobe.obpservicekit.{ApiError, HttpApi, ObpIdentity, Response, Route}

import scala.util.Try

case class ExpiringCardJson(card_id: String, account_id: String, customer_id: String, name_on_card: String, expires: String, days_left: Long)
case class ExpiringCardsJson(bank_id: String, days: Int, cards: List[ExpiringCardJson])

/**
  * The endpoints this service adds on top of the card endpoints of OBP-API. They are released with
  * this service, so adding one does not need a new OBP-API.
  */
class CardApi(store: CardStore, identity: ObpIdentity, now: () => Long = () => System.currentTimeMillis()) {
  private val base = "/obp-cards/v1"
  private val roles = List("CanGetCardsForBank")

  private val expiring = Route("GET", s"$base/banks/BANK_ID/cards/expiring",
    "The cards of a bank that are not cancelled and expire within the given number of days (query parameter days, 30 when left out)",
    roles.mkString(" or "), { request =>
      val bankId = request.param("BANK_ID")
      identity.requireOneOf(identity.caller(request), bankId, roles)
      val days = request.query.get("days").map(d => Try(d.toInt).toOption.filter(n => n > 0 && n <= 3650)
        .getOrElse(throw new ApiError(400, "OBP-10001: Incorrect json format. The query parameter days must be a number from 1 to 3650.")))
        .getOrElse(30)
      val today = now()
      val until = today + days * 86400000L
      val cards = store.cardsAtBank(bankId, None, None)
        .filter(c => !c.cancelled && c.expires != null && c.expires.getTime >= today && c.expires.getTime <= until)
        .sortBy(_.expires.getTime)
        .map(c => ExpiringCardJson(c.cardId, c.accountId, c.customerId, c.nameOnCard, c.expires.toInstant.toString,
          (c.expires.getTime - today) / 86400000L))
      Response(200, HttpApi.json(ExpiringCardsJson(bankId, days, cards)))
    })

  val routes: List[Route] = List(expiring)
}

package com.tesobe.obpatms

import com.openbankproject.commons.model._
import com.openbankproject.commons.util.JsonSerializers
import com.tesobe.obpservicekit.{ApiError, HttpApi, ObpIdentity, Request, Response, Route}
import org.json4s._
import org.json4s.native.JsonMethods.parse

case class NearestAtmJson(atm_id: String, bank_id: String, name: String, city: String, latitude: Double, longitude: Double, distance_km: Double)
case class NearestAtmsJson(atms: List[NearestAtmJson])
case class AtmIdsJson(bank_id: String, atm_ids: List[String])
case class AtmStatisticsJson(bank_id: String, atms: Int, cities: Int, with_deposit: Int)

/**
  * The endpoints this service adds on top of the ATM endpoints of OBP-API. They are released
  * with this service, so adding one does not need a new OBP-API.
  */
class AtmApi(atms: AtmRepo, identity: ObpIdentity) {
  private implicit val formats: Formats = JsonSerializers.nullTolerateFormats
  private val base = "/obp-atms/v1"

  private def number(request: Request, name: String): Double =
    request.query.get(name).flatMap(_.toDoubleOption)
      .getOrElse(throw new ApiError(400, s"The query parameter $name is missing or is not a number."))

  private val nearest = Route("GET", s"$base/banks/BANK_ID/atms/nearest",
    "The ATMs of a bank nearest to a point, with the distance to each", "Anyone", { request =>
      val latitude = number(request, "latitude")
      val longitude = number(request, "longitude")
      val limit = request.query.get("limit").flatMap(_.toIntOption).filter(_ > 0).getOrElse(5).min(100)
      val found = atms.findByBank(BankId(request.param("BANK_ID")))
        .map(atm => atm -> AtmApi.distanceKm(latitude, longitude, atm.location.latitude, atm.location.longitude))
        .sortBy(_._2).take(limit)
        .map { case (atm, km) =>
          NearestAtmJson(atm.atmId.value, atm.bankId.value, atm.name, atm.address.city,
            atm.location.latitude, atm.location.longitude, math.round(km * 1000) / 1000.0)
        }
      Response(200, HttpApi.json(NearestAtmsJson(found)))
    })

  private val createRoles = List("CanCreateAtm", "CanCreateAtmAtAnyBank")

  private val createMany = Route("POST", s"$base/banks/BANK_ID/atms/bulk",
    "Create or update many ATMs of a bank in one request", createRoles.mkString(" or "), { request =>
      val bankId = request.param("BANK_ID")
      identity.requireOneOf(identity.caller(request), bankId, createRoles)
      val posted =
        try (parse(request.body) \ "atms").extract[List[AtmTCommons]]
        catch { case _: Throwable => throw new ApiError(400, "OBP-10001: Incorrect json format. The body should be {\"atms\": [...]}, each ATM as in the connector message.") }
      if (posted.exists(_.bankId.value != bankId))
        throw new ApiError(400, s"Every ATM in the body must have the bank_id $bankId.")
      Response(201, HttpApi.json(AtmIdsJson(bankId, posted.map(atms.upsert(_).atmId.value))))
    })

  private val statistics = Route("GET", s"$base/banks/BANK_ID/atms/statistics",
    "How many ATMs a bank has, in how many cities, and how many of them take deposits", "A logged in user", { request =>
      identity.caller(request)
      val bankId = request.param("BANK_ID")
      val found = atms.findByBank(BankId(bankId))
      Response(200, HttpApi.json(AtmStatisticsJson(bankId, found.size, found.map(_.address.city).distinct.size,
        found.count(_.hasDepositCapability.contains(true)))))
    })

  val routes: List[Route] = List(nearest, createMany, statistics)
}

object AtmApi {
  /** The distance between two points on the Earth in kilometres (haversine formula). */
  def distanceKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double = {
    val earthRadiusKm = 6371.0088
    val dLat = math.toRadians(lat2 - lat1)
    val dLon = math.toRadians(lon2 - lon1)
    val a = math.pow(math.sin(dLat / 2), 2) +
      math.cos(math.toRadians(lat1)) * math.cos(math.toRadians(lat2)) * math.pow(math.sin(dLon / 2), 2)
    2 * earthRadiusKm * math.asin(math.sqrt(a))
  }
}

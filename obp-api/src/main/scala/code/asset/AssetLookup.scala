/**
Open Bank Project - API
Copyright (C) 2011-2026, TESOBE GmbH.

This program is free software: you can redistribute it and/or modify
it under the terms of the GNU Affero General Public License as published by
the Free Software Foundation, either version 3 of the License, or
(at your option) any later version.

This program is distributed in the hope that it will be useful,
but WITHOUT ANY WARRANTY; without even the implied warranty of
MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
GNU Affero General Public License for more details.

You should have received a copy of the GNU Affero General Public License
along with this program.  If not, see <http://www.gnu.org/licenses/>.

Email: contact@tesobe.com
TESOBE GmbH.
Osloer Strasse 16/17
Berlin 13359, Germany

This product includes software developed at
TESOBE (http://www.tesobe.com/)

  */
package code.asset

import code.api.util.APIUtil
import code.util.Helper
import code.util.Helper.MdcLoggable
import net.liftweb.common.Full
import net.liftweb.util.Helpers.tryo

/**
 * This object answers the two questions OBP asks about a currency code on almost every request
 * that carries an amount: is the code known, and how many decimal places does it have. It answers
 * them from the asset registry ([[Assets]]), so that `APIUtil.isValidCurrencyISOCode` and
 * `Helper.currencyDecimalPlaces` no longer depend on a list built into the code.
 *
 * Codes are matched ignoring letter case, so `eur` is EUR and gets EUR's decimal places
 * ([[CurrencyCodes]]). Otherwise the answers are the ones OBP gave before the registry existed:
 *
 * - The status of an asset is not checked yet: a suspended or retired code is still known. That
 *   comes later, when `isValidCurrencyISOCode` becomes `isUsableAsset` (section 4).
 * - `lovelace` and `wei`, the smallest units of ADA and ETH, are not registry codes but stay known,
 *   with the built-in decimal places, until amounts in those units are converted (section 7, Part C).
 * - A code the registry does not hold gets the built-in decimal places, as it did before.
 *
 * The registry is kept in memory and read again after any write through [[Assets]]. Another process
 * that uses the same database sees that write within [[MaxAgeMillis]], when its own copy is too old.
 * If the registry cannot be read (no database, as in pure unit tests) or is still empty (before the
 * boot seed has run), the last copy is used, or the built-in answers when there is none. The next
 * call then tries the registry again.
 * Until the precisions are corrected (section 7, Part B) the built-in answers and the registry's
 * agree for every code, because the seed copies them.
 */
object AssetLookup extends MdcLoggable {

  /** The codes the built-in list accepts that the registry does not hold, upper case. */
  val LegacySpellings: Set[String] = Set("LOVELACE", "WEI")

  /** What is kept in memory about a registered asset. */
  private case class Registered(decimalPlaces: Int, assetType: String)

  /** How long the copy in memory is used before the registry is read again. */
  private[asset] val MaxAgeMillis: Long = 10000L

  /** Every registered asset, keyed by its code exactly as stored, and when it was read. */
  private case class Copy(assetsByCode: Map[String, Registered], readAtMillis: Long)
  @volatile private var copy: Option[Copy] = None

  /** Forgets what was read, so the next lookup reads the registry again. Called after every write. */
  def invalidate(): Unit = copy = None

  private def registeredAssets: Option[Map[String, Registered]] = registeredAssetsAt(System.currentTimeMillis())

  private def registeredAssetsAt(nowMillis: Long): Option[Map[String, Registered]] = copy match {
    case Some(current) if nowMillis - current.readAtMillis < MaxAgeMillis => Some(current.assetsByCode)
    case tooOldOrNone =>
      tryo(Assets.getAssets().map(asset => asset.assetCode -> Registered(asset.decimalPlaces, asset.assetType)).toMap) match {
        case Full(loaded) if loaded.nonEmpty =>
          copy = Some(Copy(loaded, nowMillis))
          Some(loaded)
        case Full(_) =>
          logger.debug("registry says: the asset registry is empty")
          tooOldOrNone.map(_.assetsByCode)
        case failure =>
          logger.debug(s"registry says: could not read the asset registry: $failure")
          tooOldOrNone.map(_.assetsByCode)
      }
  }

  /** The codes in the registry as this process sees them at `nowMillis`. For tests of the copy's age. */
  private[asset] def registeredCodesAt(nowMillis: Long): Set[String] =
    registeredAssetsAt(nowMillis).map(_.keySet).getOrElse(Set.empty)

  private def registry: Option[Map[String, Int]] = registeredAssets.map(_.map { case (code, asset) => code -> asset.decimalPlaces })

  private lazy val builtInCodesUpperCase: Set[String] = APIUtil.builtInCurrencyCodes.map(CurrencyCodes.normalise)

  /** Whether OBP knows this currency code, ignoring letter case. */
  def isKnownCode(code: String): Boolean = code != null && {
    val normalised = CurrencyCodes.normalise(code)
    registry match {
      case Some(codes) => codes.contains(normalised) || LegacySpellings.contains(normalised)
      case None => builtInCodesUpperCase.contains(normalised)
    }
  }

  /**
   * The crypto codes the built-in list knows, upper case. Without a registry these stand in for the
   * registry's CRYPTO assets.
   */
  private val BuiltInCryptoCodes: Set[String] = Set("XBT", "ADA", "ETH") ++ LegacySpellings

  /**
   * This returns the number of decimal places an amount in this currency may have, when OBP enforces
   * it, ignoring letter case.
   *
   * It is None for a code OBP does not know, and for crypto assets (`ADA`, `ETH`, `XBT`, and the units
   * `lovelace` and `wei`). Their registered decimal places are still the built-in default of 2, not
   * their real precision, which comes with the move to exact amount storage (ideas/ASSET_REGISTRY.md
   * section 7, Parts A to C); enforcing 2 would refuse an ordinary payment of 0.001 ETH.
   */
  def enforcedDecimalPlaces(code: String): Option[Int] =
    if (code == null || !isKnownCode(code)) None
    else {
      val normalised = CurrencyCodes.normalise(code)
      val isCrypto = registeredAssets.flatMap(_.get(normalised)) match {
        case Some(asset) => asset.assetType == AssetTypes.CRYPTO
        case None => BuiltInCryptoCodes.contains(normalised)
      }
      if (isCrypto) None else Some(decimalPlaces(normalised))
    }

  /** The number of decimal places of this currency code, ignoring letter case. */
  def decimalPlaces(code: String): Int = {
    val normalised = CurrencyCodes.normalise(code)
    registry.flatMap(_.get(normalised)).getOrElse(Helper.builtInCurrencyDecimalPlaces(normalised))
  }
}

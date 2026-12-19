/*
 * Look4Sat. Amateur radio satellite tracker and pass predictor.
 * Copyright (C) 2019-2026 Arty Bishop and contributors.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package com.rtbishop.look4sat.core.domain.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Only the uuid is mandatory: third party sources rarely publish the full SatNOGS schema, and a
 *  missing optional field should not cost the whole transceiver. */
@Serializable
data class SatRadio(
    @SerialName("uuid") val uuid: String,
    @SerialName("description") val info: String = "",
    @SerialName("alive") val isAlive: Boolean = true,
    @SerialName("downlink_low") val downlinkLow: Long? = null,
    @SerialName("downlink_high") val downlinkHigh: Long? = null,
    @SerialName("mode") val downlinkMode: String? = null,
    @SerialName("uplink_low") val uplinkLow: Long? = null,
    @SerialName("uplink_high") val uplinkHigh: Long? = null,
    @SerialName("uplink_mode") val uplinkMode: String? = null,
    @SerialName("invert") val isInverted: Boolean = false,
    @SerialName("norad_cat_id") val catnum: Int? = null,
    /** SatNOGS: the real catalogue number a temporary (90000+) NORAD ID follows; the TLEs come under it. */
    @SerialName("norad_follow_id") val followCatnum: Int? = null,
    /** SatNOGS: the downlink actually observed when the satellite is known to drift off its nominal frequency. */
    @SerialName("downlink_drifted") val downlinkDrifted: Long? = null
) {
    /** File the transceiver under the satellite the orbit belongs to, at the frequency it is really heard on. */
    fun resolved(): SatRadio {
        val drift = if (downlinkDrifted != null && downlinkLow != null && downlinkDrifted > 0) downlinkDrifted - downlinkLow else 0L
        return copy(
            catnum = followCatnum?.takeIf { it > 0 } ?: KNOWN_FOLLOWS[catnum] ?: catnum,
            downlinkLow = downlinkLow?.plus(drift),
            downlinkHigh = downlinkHigh?.plus(drift),
            followCatnum = null,
            downlinkDrifted = null
        )
    }

    companion object {
        /** Temporary SatNOGS IDs whose real catalogue number SatNOGS has not linked yet. Its own link wins once set. */
        val KNOWN_FOLLOWS = mapOf(
            98246 to 101134, // T.MicroSat-3
            98245 to 101135  // T.MicroSat-4
        )
    }
}

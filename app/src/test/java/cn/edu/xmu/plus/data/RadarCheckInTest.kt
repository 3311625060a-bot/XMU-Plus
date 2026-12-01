package cn.edu.xmu.plus.data

import cn.edu.xmu.plus.network.mapRollcallError
import cn.edu.xmu.plus.network.resolveOngoingRollcallType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RadarCheckInTest {

    @Test
    fun `wgs84ToGcj02 applies expected shift in Xiamen campus`() {
        val wgsLat = 24.4360
        val wgsLng = 118.0955
        val (gcjLat, gcjLng) = GeoCoordinateConverter.wgs84ToGcj02(wgsLat, wgsLng)

        val deltaLat = gcjLat - wgsLat
        val deltaLng = gcjLng - wgsLng

        assertFalse(GeoCoordinateConverter.isOutsideChina(wgsLat, wgsLng))
        assertTrue("Expected slight negative latitude shift in Xiamen, got $deltaLat", deltaLat in -0.0038..-0.0020)
        assertTrue("Expected positive longitude shift in Xiamen, got $deltaLng", deltaLng in 0.0040..0.0060)
    }

    @Test
    fun `wgs84ToGcj02 leaves coordinates outside China unchanged`() {
        val tokyo = GeoCoordinateConverter.wgs84ToGcj02(35.6895, 139.6917)
        assertEquals(35.6895, tokyo.first, 1e-9)
        assertEquals(139.6917, tokyo.second, 1e-9)

        val london = GeoCoordinateConverter.wgs84ToGcj02(51.5074, -0.1278)
        assertEquals(51.5074, london.first, 1e-9)
        assertEquals(-0.1278, london.second, 1e-9)
    }

    @Test
    fun `resolveOngoingRollcallType matches TronClass precedence`() {
        assertEquals(
            "radar",
            resolveOngoingRollcallType(isRadar = true, isNumber = false, rawType = "another", source = "manual"),
        )
        assertEquals(
            "radar",
            resolveOngoingRollcallType(isRadar = true, isNumber = true, rawType = "number", source = "number"),
        )
        assertEquals(
            "radar",
            resolveOngoingRollcallType(isRadar = false, isNumber = false, rawType = "another", source = "radar"),
        )
        assertEquals(
            "number",
            resolveOngoingRollcallType(isRadar = false, isNumber = true, rawType = "another", source = "manual"),
        )
        assertEquals(
            "self_registration",
            resolveOngoingRollcallType(isRadar = false, isNumber = false, rawType = "self_registration", source = "manual"),
        )
        assertEquals(
            "qr",
            resolveOngoingRollcallType(isRadar = false, isNumber = false, rawType = "another", source = "manual"),
        )
    }

    @Test
    fun `mapRollcallError formats radar and general error messages`() {
        val outOfScopeNoDist = mapRollcallError(400, "radar_out_of_rollcall_scope")
        assertTrue(outOfScopeNoDist.contains("未在老师点名有效范围内"))

        val outOfScopeWithDist = mapRollcallError(400, "radar_out_of_rollcall_scope", 214.6)
        assertTrue(outOfScopeWithDist.contains("215 米"))

        assertTrue(mapRollcallError(400, "rollcall_position_invalid").contains("经纬度"))
        assertTrue(mapRollcallError(400, "radar_signal_invalid_no_signal").contains("雷达信号"))
        assertTrue(mapRollcallError(400, "rollcall_beacon_nonce_invalid").contains("雷达信号"))
        assertTrue(mapRollcallError(400, "invalid_ip_address").contains("IP"))
        assertTrue(mapRollcallError(400, "rollcall_device_already_in_use").contains("已被其他账号"))
        assertTrue(mapRollcallError(404, null).contains("已结束"))
    }
}

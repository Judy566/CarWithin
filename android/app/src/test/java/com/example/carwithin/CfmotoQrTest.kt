package com.example.carwithin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CfmotoQrTest {
    @Test
    fun parsesOfficialLink() {
        val url = "https://c.cfmoto.com/app/download.html?modelid=37416&sn=JWbW&action=9" +
            "&ssid=CFMOTO-58a61f&pwd=cfb92edf3e&auth=wpa2-psk&mac=6C%3A5D%3A4A%3A2D%3A87%3A7F&name=CFMOTO-58a61f"
        val wifi = CfmotoQr.parse(url)!!
        assertEquals("CFMOTO-58a61f", wifi.ssid)
        assertEquals("cfb92edf3e", wifi.password)
        assertEquals("wpa2-psk", wifi.auth)
    }

    @Test
    fun parsesRawQuery() {
        val wifi = CfmotoQr.parse("ssid=CFMOTO-1a2b3c&pwd=12345678")!!
        assertEquals("CFMOTO-1a2b3c", wifi.ssid)
        assertEquals("12345678", wifi.password)
    }

    @Test
    fun decodesPercentEscapes() {
        val wifi = CfmotoQr.parse("https://x.y/?ssid=CFMOTO%2D58a61f&pwd=cfb92edf3e")!!
        assertEquals("CFMOTO-58a61f", wifi.ssid)
    }

    @Test
    fun acceptsOpenHotspot() {
        val wifi = CfmotoQr.parse("ssid=CFMOTO-58a61f&auth=nopass")!!
        assertEquals("", wifi.password)
    }

    @Test
    fun rejectsMissingSsid() {
        assertNull(CfmotoQr.parse("https://c.cfmoto.com/app/download.html?sn=JWbW"))
        assertNull(CfmotoQr.parse("随便一段文字"))
        assertNull(CfmotoQr.parse(""))
    }

    @Test
    fun rejectsShortPassword() {
        assertNull(CfmotoQr.parse("ssid=CFMOTO-58a61f&pwd=1234567&auth=wpa2-psk"))
    }
}

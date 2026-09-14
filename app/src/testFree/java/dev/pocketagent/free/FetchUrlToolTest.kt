package dev.pocketagent.free

import com.fasterxml.jackson.databind.ObjectMapper
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FetchUrlToolTest {
    private val tool = FetchUrlTool(OkHttpClient())
    private val mapper = ObjectMapper()

    private fun fetch(url: String) = runBlocking { tool.run(mapper.createObjectNode().put("url", url)) }

    @Test
    fun refusesLocalAndPrivateAddressesWithoutConnecting() {
        listOf(
            "http://localhost:8080/",
            "http://127.0.0.1/admin",
            "http://192.168.1.1/",
            "http://10.0.0.5/",
            "http://172.16.3.4/",
            "http://169.254.169.254/latest/meta-data/",
            "http://100.101.102.103:11434/",  // Tailscale / CGNAT range
            "http://[::1]/",
            "http://[fd12:3456::1]/",
            "http://printer.local/",
            "http://nas.lan/",
            "http://my-mac.tail1234.ts.net/",
        ).forEach { url ->
            val out = fetch(url)
            assertTrue("$url should be refused, got: ${out.text}", out.isError)
            assertTrue(url, out.text.contains("private") || out.text.contains("Local"))
        }
    }

    @Test
    fun refusesNonHttpUrls() {
        assertTrue(fetch("file:///data/data/com.sovereignedge.pocketagent/files/secrets").isError)
        assertTrue(fetch("ftp://example.com/").isError)
        assertTrue(fetch("not a url").isError)
    }

    @Test
    fun htmlBecomesReadableText() {
        val html = """
            <html><head><title>t</title><style>body{color:red}</style></head>
            <body><script>alert('x')</script><h1>Weather</h1><p>Sunny &amp; 22&#176;C</p>
            <ul><li>Wind: 5&nbsp;km/h</li><li>Rain: none</li></ul></body></html>
        """.trimIndent()
        val text = FetchUrlTool.htmlToText(html)
        assertEquals("Weather\nSunny & 22°C\nWind: 5 km/h\nRain: none", text)
        assertFalse(text.contains("alert"))
        assertFalse(text.contains("color:red"))
    }
}

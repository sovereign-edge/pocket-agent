package dev.pocketagent.free

import com.fasterxml.jackson.databind.JsonNode
import dev.pocketagent.agent.AgentTool
import dev.pocketagent.agent.Risk
import dev.pocketagent.agent.Schema
import dev.pocketagent.agent.ToolGroup
import dev.pocketagent.agent.ToolOutput
import dev.pocketagent.agent.UNTRUSTED_NOTE
import dev.pocketagent.agent.str
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/**
 * Web access for models without server-side web tools: fetches a public page and returns its readable text.
 * Local and private network addresses are refused, so text the agent reads can't steer it at the user's router,
 * LAN devices or Tailscale peers. Redirects are followed manually so every hop is checked, and the client only
 * connects to addresses that passed the same check, directly and never through a proxy.
 */
class FetchUrlTool(http: OkHttpClient) : AgentTool(
    name = "fetch_url",
    description = "Download a public web page and return its readable text. Use it when the user gives a link or " +
        "asks about something on a specific site. It can't reach local network or private addresses.",
    group = ToolGroup.WEB,
    risk = Risk.READ,
) {
    private val client = http.newBuilder()
        .callTimeout(20, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        // The addresses checked are the ones connected to: a second lookup could answer differently (DNS
        // rebinding), and a proxy would connect on the tool's behalf without any check.
        .dns(PublicOnlyDns)
        .proxy(Proxy.NO_PROXY)
        // Its own pool, so a connection the app opened to a private server without these checks is never reused.
        .connectionPool(ConnectionPool())
        .build()

    override val properties = mapOf("url" to Schema.str("Full http:// or https:// URL"))
    override val required = listOf("url")

    override suspend fun run(input: JsonNode): ToolOutput = withContext(Dispatchers.IO) {
        var url = input.str("url")?.trim()?.toHttpUrlOrNull()
            ?: return@withContext ToolOutput.error("Give a full http:// or https:// URL.")
        repeat(MAX_REDIRECTS + 1) {
            publicAddressProblem(url)?.let { return@withContext ToolOutput.error(it) }
            val request = Request.Builder().url(url).header("User-Agent", USER_AGENT).header("Accept", "text/html,text/plain,application/json;q=0.9,*/*;q=0.1").build()
            client.newCall(request).execute().use { response ->
                if (response.isRedirect) {
                    url = response.header("Location")?.let { url.resolve(it) }
                        ?: return@withContext ToolOutput.error("${url.host} sent a redirect without a valid location.")
                    return@use
                }
                if (!response.isSuccessful) return@withContext ToolOutput.error("HTTP ${response.code} from ${url.host}.")
                val type = response.header("Content-Type").orEmpty().lowercase()
                if (type.isNotEmpty() && !type.startsWith("text/") && "json" !in type && "xml" !in type) {
                    return@withContext ToolOutput.error("That URL isn't a text page ($type).")
                }
                val source = response.body?.source() ?: return@withContext ToolOutput.error("Empty response from ${url.host}.")
                source.request(MAX_BYTES)
                val raw = source.buffer.readUtf8(minOf(source.buffer.size, MAX_BYTES))
                val text = if ("html" in type || raw.trimStart().startsWith("<")) htmlToText(raw) else raw
                val clipped = if (text.length > MAX_CHARS) text.take(MAX_CHARS) + "\n[truncated]" else text
                return@withContext ToolOutput("$UNTRUSTED_NOTE\nSource: $url\n\n$clipped")
            }
        }
        ToolOutput.error("Too many redirects.")
    }

    private fun publicAddressProblem(url: HttpUrl): String? {
        if (url.scheme != "http" && url.scheme != "https") return "Only http and https URLs are supported."
        val host = url.host.lowercase()
        if (host == "localhost" || LOCAL_SUFFIXES.any { host.endsWith(it) }) return "Local and private network addresses can't be fetched."
        val addresses = runCatching { InetAddress.getAllByName(host).toList() }.getOrElse { return "Couldn't resolve $host." }
        if (addresses.isEmpty() || addresses.any(::isPrivate)) return "Local and private network addresses can't be fetched."
        return null
    }

    /** Resolves like the system does, and refuses the host outright if any of its addresses is not public. */
    private object PublicOnlyDns : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val addresses = Dns.SYSTEM.lookup(hostname)
            if (addresses.isEmpty() || addresses.any(::isPrivate)) {
                throw UnknownHostException("$hostname is a local or private network address.")
            }
            return addresses
        }
    }

    companion object {
        private const val MAX_REDIRECTS = 5
        private const val MAX_BYTES = 2L * 1024 * 1024
        private const val MAX_CHARS = 20_000
        private const val USER_AGENT = "PocketAgent/0.2 (+https://github.com/sovereign-edge/pocket-agent)"
        private val LOCAL_SUFFIXES = listOf(".local", ".lan", ".internal", ".home.arpa", ".ts.net", ".localhost")

        internal fun isPrivate(address: InetAddress): Boolean {
            if (address.isLoopbackAddress || address.isSiteLocalAddress || address.isLinkLocalAddress ||
                address.isAnyLocalAddress || address.isMulticastAddress
            ) return true
            val b = address.address
            // 100.64.0.0/10 (carrier-grade NAT, used by Tailscale) and fc00::/7 (unique local IPv6).
            return (b.size == 4 && (b[0].toInt() and 0xFF) == 100 && (b[1].toInt() and 0xC0) == 64) ||
                (b.size == 16 && (b[0].toInt() and 0xFE) == 0xFC)
        }

        private val DROP_BLOCKS = Regex("<(script|style|noscript|svg|template|head)\\b.*?</\\1>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val BLOCK_BREAKS = Regex("</?(p|div|br|li|tr|h[1-6]|section|article|header|footer|ul|ol|table|blockquote)\\b[^>]*>", RegexOption.IGNORE_CASE)
        private val TAGS = Regex("<[^>]+>")
        private val NUMERIC_ENTITY = Regex("&#(x?)([0-9a-fA-F]+);")

        fun htmlToText(html: String): String {
            var text = html.replace(DROP_BLOCKS, " ")
            text = text.replace(BLOCK_BREAKS, "\n").replace(TAGS, " ")
            text = NUMERIC_ENTITY.replace(text) { m ->
                val code = m.groupValues[2].toIntOrNull(if (m.groupValues[1].isEmpty()) 10 else 16)
                code?.takeIf { it in 1..0x10FFFF }?.let { String(Character.toChars(it)) } ?: " "
            }
            text = text.replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&#39;", "'").replace("&apos;", "'")
            return text.lines()
                .map { it.replace(Regex("[ \\t\\u00A0]+"), " ").trim() }
                .filter { it.isNotEmpty() }
                .joinToString("\n")
        }
    }
}

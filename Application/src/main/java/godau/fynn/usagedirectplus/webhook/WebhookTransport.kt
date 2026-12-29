package godau.fynn.usagedirectplus.webhook

import godau.fynn.usagedirectplus.BuildConfig
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL

data class WebhookRequest(
    val endpointUrl: String,
    val body: ByteArray,
    val headers: Map<String, String>
)

data class WebhookResponse(
    val statusCode: Int,
    val errorSnippet: String? = null
)

/**
 * Abstraction for executing signed webhook HTTP POST requests.
 */
fun interface WebhookTransport {
    @Throws(IOException::class)
    fun post(request: WebhookRequest): WebhookResponse
}

/**
 * Minimal HTTPS transport backed by [HttpURLConnection] with strict TLS and redirect protection.
 *
 * When [allowLocalHttp] is `true` (defaulting to `BuildConfig.DEBUG`), cleartext `http://` is
 * permitted strictly for loopback, RFC1918 private IPv4, IPv6 loopback/link-local/ULA,
 * `localhost`, and `.local` hosts after verifying all resolved [InetAddress] entries.
 */
class HttpsWebhookTransport(
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS,
    private val allowLocalHttp: Boolean = BuildConfig.DEBUG,
    private val dnsResolver: (String) -> Array<InetAddress> = { host -> InetAddress.getAllByName(host) }
) : WebhookTransport {

    @Throws(IOException::class)
    override fun post(request: WebhookRequest): WebhookResponse {
        val url = URL(request.endpointUrl)
        val protocol = url.protocol.orEmpty()
        when {
            "https".equals(protocol, ignoreCase = true) -> Unit
            "http".equals(protocol, ignoreCase = true) && allowLocalHttp -> {
                if (!WebhookNetworkPolicy.isLocalOrPrivateHostSyntax(url.host)) {
                    throw IOException("Cleartext HTTP is only allowed for local/private hosts in debug builds")
                }
                val cleanHost = WebhookNetworkPolicy.normalizeHost(url.host.orEmpty())
                val addresses = dnsResolver(cleanHost)
                if (addresses.isEmpty()) {
                    throw IOException("Could not resolve local host: $cleanHost")
                }
                if (addresses.any { !WebhookNetworkPolicy.isLocalOrPrivateAddress(it) }) {
                    throw IOException("Resolved host address is not local/private; HTTPS is required")
                }
            }
            else -> throw IOException("HTTPS is required for webhook delivery")
        }

        val connection = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            doOutput = true
            useCaches = false
            // Never forward HMAC signatures or Bearer tokens across redirects.
            instanceFollowRedirects = false
            setFixedLengthStreamingMode(request.body.size)
            for ((name, value) in request.headers) {
                setRequestProperty(name, value)
            }
        }

        return try {
            connection.outputStream.use { output ->
                output.write(request.body)
                output.flush()
            }
            val code = connection.responseCode
            val snippet = if (code !in 200..299) {
                readErrorSnippet(connection.errorStream)
            } else {
                null
            }
            WebhookResponse(statusCode = code, errorSnippet = snippet)
        } finally {
            connection.disconnect()
        }
    }

    private fun readErrorSnippet(stream: InputStream?): String? {
        if (stream == null) return null
        return try {
            stream.use { input ->
                val buffer = ByteArray(MAX_ERROR_SNIPPET_BYTES)
                val read = input.read(buffer)
                if (read <= 0) return null
                String(buffer, 0, read, Charsets.UTF_8)
                    .replace(Regex("[\\r\\n\\t]+"), " ")
                    .trim()
                    .ifEmpty { null }
            }
        } catch (_: IOException) {
            null
        }
    }

    companion object {
        const val DEFAULT_CONNECT_TIMEOUT_MS = 15_000
        const val DEFAULT_READ_TIMEOUT_MS = 20_000
        private const val MAX_ERROR_SNIPPET_BYTES = 256
    }
}

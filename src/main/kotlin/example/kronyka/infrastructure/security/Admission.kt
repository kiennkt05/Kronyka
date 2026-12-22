package example.kronyka.infrastructure.security

import jakarta.servlet.http.HttpServletRequest
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.http.server.RequestPath
import java.net.InetAddress
import java.security.MessageDigest
import kotlin.uuid.Uuid

data class Quota(val burst: Int, val perSecond: Int) {
    init {
        require(burst in 1..1_000_000 && perSecond in 1..1_000_000)
        require(burst <= perSecond * 3600L) { "Bucket refill must take at most an hour" }
    }
}

@ConfigurationProperties("kronyka.admission")
data class AdmissionSettings(
    val namespace: String = "kronyka-local",
    val host: String = "localhost",
    val port: Int = 6379,
    val timeoutMillis: Int = 400,
    val connections: Int = 8,
    val batchSize: Int = 64,
    val queueCapacity: Int = 1024,
    val decisionTimeoutMillis: Long = 1200,
    val trustedProxies: List<String> = emptyList(),
    val auth: Quota = Quota(30, 15),
    val login: Quota = Quota(10, 3),
    val register: Quota = Quota(3, 1),
    val read: Quota = Quota(500, 250),
    val anonymous: Quota = Quota(30, 15),
    val authenticated: Quota = Quota(60, 30),
    val write: Quota = Quota(100, 50),
    val ordinary: Quota = Quota(60, 30),
    val writer: Quota = Quota(12, 6)
) {
    init {
        require(namespace.matches(Regex("[a-zA-Z0-9_-]{1,64}")))
        require(host.isNotBlank() && port in 1..65535 && timeoutMillis in 1..5000)
        require(connections in 1..64 && batchSize in 1..256 && queueCapacity in 1..8192)
        require(decisionTimeoutMillis in 1..5000)
        require(ordinary.burst < write.burst && ordinary.perSecond < write.perSecond)
    }
}

data class Budget(val key: String, val quota: Quota)

class AdmissionPolicy(private val settings: AdmissionSettings) {
    private val trusted = settings.trustedProxies.map { InetAddress.ofLiteral(it) }.toSet()
    private val deadline = Regex("/api/auctions/[^/]+/(commit|reveal|buy-dutch)")

    internal fun clientIp(request: HttpServletRequest): String {
        val peer = InetAddress.ofLiteral(request.remoteAddr)
        if (peer !in trusted) return peer.hostAddress
        val headers = request.getHeaders("X-Forwarded-For").toList()
        if (headers.size != 1 || headers.single().length > 1024) return peer.hostAddress
        var hop = peer
        for (part in headers.single().split(',').asReversed()) {
            if (hop !in trusted) break
            val literal = part.trim()
            if ('%' in literal) return peer.hostAddress
            hop = try {
                InetAddress.ofLiteral(literal)
            } catch (_: IllegalArgumentException) {
                return peer.hostAddress
            }
        }
        return hop.hostAddress
    }

    fun budgets(request: HttpServletRequest, user: Uuid?): List<Budget> {
        // Match decoded servlet paths even for encoded unreserved characters.
        val path = RequestPath.parse(request.requestURI, request.contextPath).pathWithinApplication()
            .elements().joinToString("") { element ->
                if (element is org.springframework.http.server.PathContainer.PathSegment) element.valueToMatch()
                else element.value()
            }
        if (!path.startsWith("/api/")) return emptyList()
        val method = request.method
        fun ipKey(): String = MessageDigest.getInstance("SHA-256")
            .digest(clientIp(request).toByteArray()).toHexString()
        return with(settings) {
            when {
                method == "POST" && path == "/api/auth/login" ->
                    listOf(Budget("auth", auth), Budget("login:${ipKey()}", login))
                method == "POST" && path == "/api/auth/register" ->
                    listOf(Budget("auth", auth), Budget("register:${ipKey()}", register))
                method == "GET" || method == "HEAD" -> listOf(
                    Budget("read", read),
                    if (user == null) Budget("anonymous:${ipKey()}", anonymous)
                    else Budget("reader:$user", authenticated)
                )
                user != null && method in setOf("POST", "DELETE", "PUT", "PATCH") -> buildList {
                    add(Budget("write", write))
                    if (method != "POST" || !deadline.matches(path)) add(Budget("ordinary", ordinary))
                    add(Budget("writer:$user", writer))
                }
                else -> emptyList()
            }
        }
    }
}

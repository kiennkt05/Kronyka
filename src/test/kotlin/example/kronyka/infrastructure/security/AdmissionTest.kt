package example.kronyka.infrastructure.security

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import tools.jackson.databind.ObjectMapper
import kotlin.uuid.Uuid

class AdmissionTest {
    private val policy = AdmissionPolicy(AdmissionSettings(trustedProxies = listOf("10.0.0.1", "10.0.0.2")))
    private val request = MockHttpServletRequest("GET", "/api/auctions")

    @Test
    fun `only trusted hops can append a client address`() {
        request.remoteAddr = "192.0.2.20"
        request.addHeader("X-Forwarded-For", "192.0.2.55, 192.0.2.21, 10.0.0.2")
        policy.clientIp(request) shouldBe "192.0.2.20"
        request.remoteAddr = "10.0.0.1"
        policy.clientIp(request) shouldBe "192.0.2.21"
        request.addHeader("X-Forwarded-For", "192.0.2.99")
        policy.clientIp(request) shouldBe "10.0.0.1"
        request.removeHeader("X-Forwarded-For")
        request.addHeader("X-Forwarded-For", "hostname.invalid")
        policy.clientIp(request) shouldBe "10.0.0.1"
        request.removeHeader("X-Forwarded-For")
        request.addHeader("X-Forwarded-For", "2001:db8::1")
        val shortForm = policy.budgets(request, null)
        request.removeHeader("X-Forwarded-For")
        request.addHeader("X-Forwarded-For", "2001:0db8:0:0:0:0:0:1")
        policy.budgets(request, null) shouldBe shortForm
    }

    @Test
    fun `identity and capacity match the endpoint`() {
        val user = Uuid.random()
        fun keys(path: String, method: String = "POST", id: Uuid? = user) =
            policy.budgets(MockHttpServletRequest(method, path), id).map { it.key }
        keys("/api/auth/login").map { it.substringBefore(':') } shouldBe listOf("auth", "login")
        keys("/api/auth/register").map { it.substringBefore(':') } shouldBe listOf("auth", "register")
        keys("/api/auth/%6Cogin") shouldBe keys("/api/auth/login")
        keys("/api/auctions", "GET", null).last().startsWith("anonymous:") shouldBe true
        keys("/api/auctions", "GET") shouldBe listOf("read", "reader:$user")
        keys("/api/auctions", id = null) shouldBe emptyList<String>()
        keys("/api/auctions") shouldBe listOf("write", "ordinary", "writer:$user")
        keys("/api/auctions/id", "DELETE") shouldBe keys("/api/auctions")
        for (path in listOf("commit", "reveal", "buy-dutch")) {
            keys("/api/auctions/id/$path") shouldBe listOf("write", "writer:$user")
        }
        keys("/actuator/health", "GET") shouldBe emptyList<String>()
        keys("/v3/api-docs", "GET") shouldBe emptyList<String>()
    }

    @Test
    fun `quota and infrastructure responses are distinguishable`() {
        val mapper = ObjectMapper()
        for ((decision, status, code) in listOf(
            Triple(Admission.Limited(2), 429, 1010), Triple(Admission.Unavailable, 503, 1011)
        )) {
            val response = MockHttpServletResponse()
            AdmissionFilter(policy, { decision }, mapper).admit(request, response, null) shouldBe false
            response.status shouldBe status
            response.getHeader("Retry-After") shouldBe if (status == 429) "2" else null
            mapper.readTree(response.contentAsString).get("code").asInt() shouldBe code
        }
    }

    @Test
    fun `invalid settings and unsafe signing material fail closed`() {
        shouldThrow<IllegalArgumentException> { Quota(1, 0) }
        shouldThrow<IllegalArgumentException> { Quota(3601, 1) }
        shouldThrow<IllegalArgumentException> { AdmissionSettings(namespace = "{bad}") }
        for (secret in listOf("", "password", "0".repeat(64), "invalid!".repeat(8))) {
            shouldThrow<IllegalArgumentException> { JwtTokenProvider(ObjectMapper(), secret) }
        }
    }

    @Test
    fun `a disconnected admission backend cannot silently grant capacity`() {
        java.net.ServerSocket(0).use { server ->
            RedisAdmission(AdmissionSettings(port = server.localPort, timeoutMillis = 50), SimpleMeterRegistry()).use {
                it.acquire(policy.budgets(request, null)) shouldBe Admission.Unavailable
            }
        }
    }
}

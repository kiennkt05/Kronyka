package example.kronyka.infrastructure.security

import tools.jackson.databind.JsonNode
import example.kronyka.domain.model.User
import io.kotest.matchers.shouldBe
import org.jetbrains.exposed.v1.spring.boot4.autoconfigure.ExposedAutoConfiguration
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest
import org.springframework.context.annotation.Import
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.MvcResult
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.ObjectMapper
import kotlin.time.Clock
import kotlin.uuid.Uuid

@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
@WebMvcTest(
    controllers = [JwtSecurityTest.JwtSecurityProbe::class],
    excludeAutoConfiguration = [ExposedAutoConfiguration::class]
)
@AutoConfigureMockMvc(addFilters = true)
@Import(SecurityConfig::class, JwtTokenProvider::class, JwtSecurityTest.JwtSecurityProbe::class)
@TestPropertySource(properties = ["jwt.secret=" + JwtSecurityTest.TEST_SECRET])
class JwtSecurityTest {

    companion object {
        const val TEST_SECRET = "d7b7c148f4aa510bb28e90909d1bbed51a92af08aa3ee77d25845458e8b900de"
    }

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var objectMapper: ObjectMapper

    @Autowired
    private lateinit var jwtTokenProvider: JwtTokenProvider

    @Test
    fun `public routes do not require authentication`() {
        val publicRequests = listOf(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/auth/register"),
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/auth/login"),
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/auctions"),
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/auctions/${Uuid.generateV7()}")
        )

        publicRequests.forEach { request ->
            mockMvc.perform(request).andReturn().response.status shouldBe 200
        }
    }

    @Test
    fun `protected routes reject missing authentication with bearer challenge`() {
        val protectedRequests = listOf(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/auctions"),
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/auctions/${Uuid.generateV7()}/buy-dutch"),
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/auctions/${Uuid.generateV7()}/bids"),
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/private")
        )

        protectedRequests.forEach { request ->
            assertUnauthenticated(mockMvc.perform(request).andReturn())
        }
    }

    @Test
    fun `method and path boundaries remain protected`() {
        val protectedRequests = listOf(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/auth/register"),
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/auth/login"),
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/auctions/${Uuid.generateV7()}"),
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/auctions/${Uuid.generateV7()}/nested")
        )

        protectedRequests.forEach { request ->
            assertUnauthenticated(mockMvc.perform(request).andReturn())
        }
    }

    @Test
    fun `a matching signature cannot override an invalid algorithm or subject`() {
        fun encode(value: String) = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray())
        fun signed(alg: String, subject: String): String {
            val header = encode("""{"alg":"$alg","typ":"JWT"}""")
            val claims = encode("""{"sub":"$subject","exp":${Clock.System.now().epochSeconds + 600}}""")
            val mac = javax.crypto.Mac.getInstance("HmacSHA256")
            mac.init(javax.crypto.spec.SecretKeySpec(TEST_SECRET.toByteArray(), mac.algorithm))
            val signature = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString(mac.doFinal("$header.$claims".toByteArray()))
            return "$header.$claims.$signature"
        }
        val id = user().id.toString()
        jwtTokenProvider.validateToken(signed("HS256", id)) shouldBe true
        jwtTokenProvider.validateToken(signed("none", id)) shouldBe false
        jwtTokenProvider.validateToken(signed("HS512", id)) shouldBe false
        jwtTokenProvider.validateToken(signed("HS256", "not-a-uuid")) shouldBe false
    }

    @Test
    fun `invalid malformed tampered and expired tokens are rejected`() {
        val user = user()
        val validToken = jwtTokenProvider.generateToken(user)
        val tamperedToken = validToken.dropLast(1) + if (validToken.last() == 'A') 'B' else 'A'
        val expiredToken = JwtTokenProvider(objectMapper, TEST_SECRET, -1).generateToken(user)

        listOf("malformed-token", tamperedToken, expiredToken).forEach { token ->
            val result = mockMvc.perform(
                org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/auth/me")
                    .header("Authorization", "Bearer $token")
            ).andReturn()

            assertUnauthenticated(result)
        }
    }

    @Test
    fun `valid token exposes its user identity and ignores spoofed header`() {
        val user = user()
        val result = mockMvc.perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/auth/me")
                .header("Authorization", "Bearer ${jwtTokenProvider.generateToken(user)}")
                .header("X-User-Id", Uuid.generateV7().toString())
        ).andReturn()

        result.response.status shouldBe 200
        result.response.contentAsString shouldBe user.id.toString()
    }

    @Test
    fun `authentication context does not leak into a subsequent unauthenticated request`() {
        val user = user()
        val authenticated = mockMvc.perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/auth/me")
                .header("Authorization", "Bearer ${jwtTokenProvider.generateToken(user)}")
        ).andReturn()
        authenticated.response.status shouldBe 200

        val unauthenticated = mockMvc.perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/auth/me")
        ).andReturn()

        assertUnauthenticated(unauthenticated)
    }

    private fun user(): User = User(
        id = Uuid.generateV7(),
        username = "security-test-user",
        passwordHash = "unused",
        fullName = "Security Test User",
        createdAt = Clock.System.now()
    )

    private fun assertUnauthenticated(result: MvcResult) {
        result.response.status shouldBe 401
        result.response.getHeader("WWW-Authenticate") shouldBe "Bearer"
        responseJson(result).get("code").asInt() shouldBe 1004
    }

    private fun responseJson(result: MvcResult): JsonNode =
        objectMapper.readTree(result.response.contentAsString)

    @RestController
    class JwtSecurityProbe {
        @GetMapping("/api/auth/me")
        fun me(@AuthenticationPrincipal userId: Uuid): String = userId.toString()

        @PostMapping("/api/auth/register", "/api/auth/login")
        fun publicAuth(): String = "public"

        @GetMapping("/api/auctions", "/api/auctions/{id}")
        fun publicAuctions(): String = "public"
    }
}

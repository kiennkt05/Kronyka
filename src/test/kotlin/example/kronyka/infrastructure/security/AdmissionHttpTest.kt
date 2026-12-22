package example.kronyka.infrastructure.security

import example.kronyka.domain.model.User
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import kotlin.time.Clock
import kotlin.uuid.Uuid

@SpringBootTest
@AutoConfigureMockMvc
@Import(AdmissionHttpTest.Fixtures::class)
class AdmissionHttpTest {
    class Recorder : Limiter {
        val calls = mutableListOf<List<Budget>>()
        var decision: Admission = Admission.Allowed
        override fun acquire(budgets: List<Budget>): Admission {
            calls.add(budgets)
            return decision
        }
    }

    @TestConfiguration
    class Fixtures {
        @Bean fun policy() = AdmissionPolicy(AdmissionSettings())
        @Bean fun recorder() = Recorder()
    }

    @Autowired private lateinit var mvc: MockMvc
    @Autowired private lateinit var recorder: Recorder
    @Autowired private lateinit var tokens: JwtTokenProvider

    @Test
    fun `only verified subjects receive user budgets and each request is charged once`() {
        recorder.calls.clear()
        val user = User(Uuid.random(), "test", "", "Test", Clock.System.now())
        val bearer = "Bearer " + tokens.generateToken(user)
        mvc.perform(get("/api/auctions").header("Authorization", bearer)).andExpect(status().isOk)
        mvc.perform(get("/api/auctions").header("Authorization", bearer + "x")).andExpect(status().isUnauthorized)
        mvc.perform(get("/api/auctions")).andExpect(status().isOk)
        mvc.perform(post("/api/auctions")).andExpect(status().isUnauthorized)
        mvc.perform(post("/api/auctions").header("Authorization", bearer).contentType("application/json").content("{}"))
            .andExpect(status().isBadRequest)
        recorder.calls.size shouldBe 4
        recorder.calls[0].last().key shouldBe "reader:${user.id}"
        recorder.calls[1].last().key.startsWith("anonymous:") shouldBe true
        recorder.calls[2] shouldBe recorder.calls[1]
        recorder.calls[3].last().key shouldBe "writer:${user.id}"
    }

    @Test
    fun `auth admission precedes request validation and uses IP even with a token`() {
        val user = User(Uuid.random(), "test", "", "Test", Clock.System.now())
        val bearer = "Bearer " + tokens.generateToken(user)
        recorder.calls.clear()
        recorder.decision = Admission.Limited(1)
        try {
            for (route in listOf("register", "login")) {
                val response = mvc.perform(post("/api/auth/$route").header("Authorization", bearer)
                    .contentType("application/json").content("{}"))
                    .andExpect(status().isTooManyRequests)
                    .andExpect(jsonPath("$.code").value(1010))
                    .andReturn().response
                response.getHeader("Retry-After") shouldBe "1"
                recorder.calls.last().last().key.startsWith("$route:") shouldBe true
            }
            recorder.calls.size shouldBe 2
            recorder.decision = Admission.Unavailable
            mvc.perform(get("/api/auctions"))
                .andExpect(status().isServiceUnavailable)
                .andExpect(jsonPath("$.code").value(1011))
        } finally {
            recorder.decision = Admission.Allowed
        }
    }

    @Test
    fun `OpenAPI documents rate and availability failures without losing the BCrypt code`() {
        mvc.perform(get("/v3/api-docs"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.paths['/api/auth/login'].post.responses['429'].headers['Retry-After']").exists())
            .andExpect(jsonPath("$.paths['/api/auth/login'].post.responses['503'].description")
                .value("BCrypt capacity exhausted (1009) or Request admission unavailable (1011)"))
            .andExpect(jsonPath("$.paths['/api/auctions'].get.responses['429']").exists())
    }
}

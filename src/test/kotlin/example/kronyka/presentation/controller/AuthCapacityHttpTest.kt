package example.kronyka.presentation.controller

import example.kronyka.domain.repository.UserRepository
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@SpringBootTest(properties = [
    "kronyka.auth.bcrypt-bulkhead.enabled=true",
    "kronyka.auth.bcrypt-bulkhead.max-concurrent=1",
    "kronyka.auth.bcrypt-bulkhead.wait-timeout=0ms"
])
@AutoConfigureMockMvc
class AuthCapacityHttpTest {
    @Autowired private lateinit var mvc: MockMvc
    @Autowired private lateinit var encoder: PasswordEncoder
    @Autowired private lateinit var users: UserRepository

    private fun request(path: String, username: String) = mvc.perform(post("/api/auth/$path")
        .contentType(MediaType.APPLICATION_JSON)
        .content("""{"username":"$username","password":"secret123","full_name":"Fixture User"}"""))

    @Test
    fun `saturation rejects both endpoints before persistence or token issuance then login recovers`() {
        val existing = "bulkhead_existing"
        val rejected = "bulkhead_rejected"
        request("register", existing).andExpect(status().isCreated)
        val insideEncoder = CountDownLatch(1)
        val release = CountDownLatch(1)
        // Pause inside the real encoder after it has acquired the only permit.
        val heldPassword = object : CharSequence by "secret123" {
            override fun toString(): String {
                insideEncoder.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                return "secret123"
            }
        }
        Executors.newVirtualThreadPerTaskExecutor().use { workers ->
            val held = workers.submit { encoder.encode(heldPassword) }
            try {
                insideEncoder.await(3, TimeUnit.SECONDS) shouldBe true
                for ((path, username) in listOf("register" to rejected, "login" to existing)) {
                    request(path, username).andExpect(status().isServiceUnavailable)
                        .andExpect(jsonPath("$.code").value(1009))
                        .andExpect(jsonPath("$.result").doesNotExist())
                }
                runBlocking { users.existsByUsername(rejected) } shouldBe false
            } finally {
                release.countDown()
            }
            held.get(3, TimeUnit.SECONDS)
        }
        request("login", existing).andExpect(status().isOk)
            .andExpect(jsonPath("$.result.access_token").isNotEmpty)
    }
}

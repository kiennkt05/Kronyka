package example.kronyka.infrastructure.security

import example.kronyka.presentation.dto.ApiResponse
import example.kronyka.presentation.dto.ErrorCode
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.core.userdetails.UserDetailsService
import org.springframework.security.core.userdetails.UsernameNotFoundException
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.security.web.AuthenticationEntryPoint
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter
import tools.jackson.databind.ObjectMapper

@Configuration
@EnableConfigurationProperties(BCryptBulkheadSettings::class)
class SecurityConfig {

    @Bean
    fun passwordEncoder(settings: BCryptBulkheadSettings, meters: ObjectProvider<MeterRegistry>): PasswordEncoder {
        val bcrypt = BCryptPasswordEncoder()
        return if (settings.enabled) BCryptBulkhead(bcrypt, settings, meters.getObject()) else bcrypt
    }

    @Bean
    fun userDetailsService(): UserDetailsService = UserDetailsService { username ->
        throw UsernameNotFoundException("User $username not found via in-memory provider; use stateless JWT authentication.")
    }

    @Bean
    fun securityFilterChain(
        http: HttpSecurity,
        tokenProvider: JwtTokenProvider,
        objectMapper: ObjectMapper,
        policy: ObjectProvider<AdmissionPolicy>,
        limiter: ObjectProvider<Limiter>
    ): SecurityFilterChain {
        val entryPoint = AuthenticationEntryPoint { _, response, _ ->
            response.status = ErrorCode.UNAUTHENTICATED.httpStatus.value()
            response.contentType = MediaType.APPLICATION_JSON_VALUE
            response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer")
            response.writer.write(objectMapper.writeValueAsString(ApiResponse.error<Unit>(ErrorCode.UNAUTHENTICATED)))
        }

        val admission = policy.ifAvailable?.let { AdmissionFilter(it, limiter.getObject(), objectMapper) }
        val invalidToken = AuthenticationEntryPoint { request, response, failure ->
            // Invalid tokens never select a user bucket or enter a controller.
            if (admission == null || admission.admit(request, response, null)) {
                entryPoint.commence(request, response, failure)
            }
        }
        http
            // Bearer tokens are sent explicitly in headers, not in browser cookies.
            .csrf { it.disable() }
            .sessionManagement { it.sessionCreationPolicy(SessionCreationPolicy.STATELESS) }
            .requestCache { it.disable() }
            .exceptionHandling { it.authenticationEntryPoint(entryPoint) }
            .addFilterBefore(JwtAuthFilter(tokenProvider, invalidToken), UsernamePasswordAuthenticationFilter::class.java)
            .authorizeHttpRequests {
                it.requestMatchers(HttpMethod.POST, "/api/auth/register", "/api/auth/login").permitAll()
                it.requestMatchers(HttpMethod.GET, "/api/auctions", "/api/auctions/{id}", "/api/auctions/{id}/price").permitAll()
                it.requestMatchers(
                    "/scalar",
                    "/scalar/**",
                    "/v3/api-docs",
                    "/v3/api-docs/**",
                    "/v3/api-docs.yaml",
                    "/actuator/health",
                    "/actuator/health/**",
                    "/actuator/info"
                ).permitAll()
                it.anyRequest().authenticated()
            }

        if (admission != null) http.addFilterAfter(admission, JwtAuthFilter::class.java)
        return http.build()
    }
}

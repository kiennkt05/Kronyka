package example.kronyka.infrastructure.security

import example.kronyka.presentation.dto.ApiResponse
import example.kronyka.presentation.dto.ErrorCode
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.filter.OncePerRequestFilter
import tools.jackson.databind.ObjectMapper
import kotlin.uuid.Uuid

class AdmissionFilter(
    private val policy: AdmissionPolicy,
    private val limiter: Limiter,
    private val mapper: ObjectMapper
) : OncePerRequestFilter() {
    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        val auth = SecurityContextHolder.getContext().authentication
        val user = auth?.takeIf { it.isAuthenticated }?.principal as? Uuid
        if (admit(request, response, user)) chain.doFilter(request, response)
    }

    fun admit(request: HttpServletRequest, response: HttpServletResponse, user: Uuid?): Boolean {
        val budgets = policy.budgets(request, user)
        if (budgets.isEmpty()) return true
        val code = when (val decision = limiter.acquire(budgets)) {
            Admission.Allowed -> return true
            Admission.Unavailable -> ErrorCode.ADMISSION_UNAVAILABLE
            is Admission.Limited -> {
                response.setHeader(HttpHeaders.RETRY_AFTER, decision.retrySeconds.toString())
                ErrorCode.RATE_LIMITED
            }
        }
        response.status = code.httpStatus.value()
        response.contentType = MediaType.APPLICATION_JSON_VALUE
        response.writer.write(mapper.writeValueAsString(ApiResponse.error<Unit>(code)))
        return false
    }
}

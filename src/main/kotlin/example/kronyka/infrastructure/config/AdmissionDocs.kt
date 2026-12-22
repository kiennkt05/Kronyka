package example.kronyka.infrastructure.config

import io.swagger.v3.oas.models.headers.Header
import io.swagger.v3.oas.models.media.Content
import io.swagger.v3.oas.models.media.IntegerSchema
import io.swagger.v3.oas.models.media.MediaType
import io.swagger.v3.oas.models.media.ObjectSchema
import io.swagger.v3.oas.models.media.StringSchema
import io.swagger.v3.oas.models.responses.ApiResponse
import org.springdoc.core.customizers.OpenApiCustomizer
import org.springframework.stereotype.Component
import io.swagger.v3.oas.models.OpenAPI

@Component
class AdmissionDocs : OpenApiCustomizer {
    override fun customise(api: OpenAPI) {
        api.paths.filterKeys { it.startsWith("/api/") }.values.flatMap { it.readOperations() }.forEach { op ->
            op.responses["429"] = error("Rate limit exceeded (1010)").addHeaderObject(
                "Retry-After", Header().description("Retry delay in seconds").schema(IntegerSchema())
            )
            val unavailable = "Request admission unavailable (1011)"
            val existing = op.responses["503"]
            if (existing == null) op.responses["503"] = error(unavailable)
            else if (!existing.description.orEmpty().contains(unavailable)) {
                existing.description = "${existing.description} or $unavailable"
            }
        }
    }

    private fun error(description: String) = ApiResponse().description(description).content(
        Content().addMediaType("application/json", MediaType().schema(
            ObjectSchema().addProperty("code", IntegerSchema()).addProperty("message", StringSchema())
        ))
    )
}

package com.onlinereader.api

import com.onlinereader.crawler.ResponseBodyTooLargeException
import com.onlinereader.crawler.SsrfBlockedException
import com.onlinereader.crawler.SsrfGuard
import com.onlinereader.db.SecretDecryptionException
import com.onlinereader.db.SecretKeyConfigurationException
import com.onlinereader.localbook.BookValidationException
import com.onlinereader.localbook.QuotaExceededException
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.autohead.AutoHeadResponse
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.plugins.forwardedheaders.XForwardedHeaders
import io.ktor.server.plugins.partialcontent.PartialContent
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.response.respond
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.net.URI

const val APP_CONTENT_SECURITY_POLICY: String =
    "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline' blob:; " +
        "font-src 'self' blob: data:; img-src 'self' blob: data: https: http:; " +
        "media-src 'self' blob:; connect-src 'self'; object-src 'none'; " +
        "base-uri 'self'; frame-src 'self' blob:; frame-ancestors 'none'"

private val SecurityHeadersPlugin = createApplicationPlugin("SecurityHeaders") {
    onCall { call ->
        val headers = call.response.headers
        headers.append("Content-Security-Policy", APP_CONTENT_SECURITY_POLICY, safeOnly = false)
        headers.append("X-Content-Type-Options", "nosniff", safeOnly = false)
        headers.append("Referrer-Policy", "no-referrer", safeOnly = false)
        headers.append("X-Frame-Options", "DENY", safeOnly = false)
    }
}

fun main() {
    val config = AppConfig.fromEnv()
    embeddedServer(CIO, host = config.host, port = config.port) {
        onlineReaderModule(config)
    }.start(wait = true)
}

fun Application.onlineReaderModule(
    config: AppConfig,
    servicesOverride: AppServices? = null,
) {
    val services = servicesOverride ?: AppServices(config)
    if (services.userSourceStateRepo.isEncryptionConfigured) {
        runCatching {
            services.maintenanceRepo.migrateLegacyVariablesJsonToEncrypted(services.userSourceStateRepo)
        }.onSuccess { result ->
            if (result.migratedCount > 0 || result.remainingCount > 0) {
                environment.log.info(
                    "Legacy user_source_state variables_json migration: migrated={}, remaining={}",
                    result.migratedCount,
                    result.remainingCount,
                )
            }
        }.onFailure { err ->
            environment.log.warn(
                "Legacy user_source_state variables_json migration failed: {}",
                err.javaClass.simpleName,
            )
        }
    }
    monitor.subscribe(ApplicationStopped) {
        services.close()
    }

    install(SecurityHeadersPlugin)
    install(CallLogging) {
        format { call ->
            val status = call.response.status()?.value?.toString() ?: "UNKNOWN"
            val method = call.request.httpMethod.value
            val path = call.request.path()
            "$status: $method $path"
        }
    }
    install(AutoHeadResponse)
    install(PartialContent)
    install(SSE)
    install(ContentNegotiation) {
        json(
            Json {
                ignoreUnknownKeys = true
                encodeDefaults = true
            },
        )
    }
    install(XForwardedHeaders)
    install(CORS) {
        allowMethod(HttpMethod.Options)
        allowMethod(HttpMethod.Get)
        allowMethod(HttpMethod.Post)
        allowMethod(HttpMethod.Put)
        allowMethod(HttpMethod.Patch)
        allowMethod(HttpMethod.Delete)
        allowHeader(HttpHeaders.Authorization)
        allowHeader(HttpHeaders.ContentType)
        allowHeader(HttpHeaders.Range)
        exposeHeader(HttpHeaders.AcceptRanges)
        exposeHeader(HttpHeaders.ContentRange)
        exposeHeader(HttpHeaders.ContentLength)
        config.corsAllowedOrigins.forEach { origin ->
            runCatching { URI(origin) }.getOrNull()?.let { uri ->
                val hostPort = if (uri.port > 0) "${uri.host}:${uri.port}" else uri.host
                if (!hostPort.isNullOrBlank()) {
                    allowHost(hostPort, schemes = listOf(uri.scheme ?: "http"))
                }
            }
        }
    }
    install(StatusPages) {
        exception<AuthException> { call, cause ->
            call.respond(HttpStatusCode.fromValue(cause.statusCode), ErrorResponse(cause.message ?: "Auth error"))
        }
        exception<QuotaExceededException> { call, cause ->
            call.respond(HttpStatusCode.PayloadTooLarge, ErrorResponse(cause.message ?: "Storage quota exceeded"))
        }
        exception<BookValidationException> { call, cause ->
            call.respond(HttpStatusCode.BadRequest, ErrorResponse(cause.message ?: "Invalid book upload"))
        }
        exception<SsrfBlockedException> { call, cause ->
            call.respond(HttpStatusCode.Forbidden, ErrorResponse(formatSsrfErrorMessage(cause)))
        }
        exception<SecretKeyConfigurationException> { call, _ ->
            call.respond(
                HttpStatusCode.ServiceUnavailable,
                ErrorResponse("SOURCE_STATE_ENC_KEY is not configured"),
            )
        }
        exception<SecretDecryptionException> { call, cause ->
            call.application.environment.log.error("Failed to decrypt encrypted source state: {}", cause.javaClass.simpleName)
            call.respond(HttpStatusCode.InternalServerError, ErrorResponse("Failed to decrypt source state"))
        }
        exception<ResponseBodyTooLargeException> { call, _ ->
            call.respond(HttpStatusCode.BadGateway, ErrorResponse("Upstream response exceeded size limit"))
        }
        exception<SerializationException> { call, _ ->
            call.respond(HttpStatusCode.BadRequest, ErrorResponse("Invalid JSON request payload"))
        }
        exception<BadRequestException> { call, cause ->
            call.respond(HttpStatusCode.BadRequest, ErrorResponse(cause.message ?: "Bad request"))
        }
        exception<java.io.IOException> { call, cause ->
            val ssrf = SsrfGuard.unwrapSsrfException(cause)
            if (ssrf != null) {
                call.respond(HttpStatusCode.Forbidden, ErrorResponse(formatSsrfErrorMessage(ssrf)))
            } else if (cause.message?.contains("formFieldLimit", ignoreCase = true) == true) {
                call.respond(
                    HttpStatusCode.BadRequest,
                    ErrorResponse("Multipart form field exceeds allowed size limit"),
                )
            } else {
                call.application.environment.log.error("Unhandled exception", cause)
                call.respond(HttpStatusCode.InternalServerError, ErrorResponse("Internal server error"))
            }
        }
        exception<Throwable> { call, cause ->
            val ssrf = SsrfGuard.unwrapSsrfException(cause)
            if (ssrf != null) {
                call.respond(HttpStatusCode.Forbidden, ErrorResponse(formatSsrfErrorMessage(ssrf)))
            } else {
                call.application.environment.log.error("Unhandled exception", cause)
                call.respond(HttpStatusCode.InternalServerError, ErrorResponse("Internal server error"))
            }
        }
    }

    routing {
        registerApiRoutes(services = services)
    }
}

internal fun formatSsrfErrorMessage(cause: SsrfBlockedException): String =
    cause.message?.trim()?.takeIf { it.isNotEmpty() } ?: "Target URL blocked by SSRF guard"

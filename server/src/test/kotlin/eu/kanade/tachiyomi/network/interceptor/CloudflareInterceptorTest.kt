package eu.kanade.tachiyomi.network.interceptor

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CloudflareInterceptorTest {
    private fun response(
        code: Int,
        contentType: String,
        server: String? = "cloudflare",
        mitigated: String? = null,
    ): Response =
        Response
            .Builder()
            .request(Request.Builder().url("https://example.com/api").build())
            .protocol(Protocol.HTTP_2)
            .code(code)
            .message("")
            .apply {
                server?.let { header("Server", it) }
                mitigated?.let { header("cf-mitigated", it) }
            }.body("{}".toResponseBody(contentType.toMediaType()))
            .build()

    @Test
    fun htmlBlockFromCloudflareIsAChallenge() {
        assertTrue(CloudflareInterceptor.isCloudflareChallenge(response(403, "text/html; charset=UTF-8")))
        assertTrue(CloudflareInterceptor.isCloudflareChallenge(response(503, "text/html")))
    }

    @Test
    fun mitigatedChallengeIsAChallengeWhateverTheBody() {
        assertTrue(CloudflareInterceptor.isCloudflareChallenge(response(403, "application/json", mitigated = "challenge")))
    }

    @Test
    fun siteJsonErrorBehindCloudflareIsLeftToTheSource() {
        assertFalse(CloudflareInterceptor.isCloudflareChallenge(response(403, "application/json")))
        assertFalse(CloudflareInterceptor.isCloudflareChallenge(response(503, "application/problem+json")))
    }

    @Test
    fun otherServersAndCodesAreNotChallenges() {
        assertFalse(CloudflareInterceptor.isCloudflareChallenge(response(403, "text/html", server = "nginx")))
        assertFalse(CloudflareInterceptor.isCloudflareChallenge(response(404, "text/html")))
    }
}

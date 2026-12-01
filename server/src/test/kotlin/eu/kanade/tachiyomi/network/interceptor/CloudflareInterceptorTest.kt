package eu.kanade.tachiyomi.network.interceptor

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class CloudflareInterceptorTest {
    private fun response(
        code: Int,
        server: String? = "cloudflare",
        cfMitigated: String? = null,
        contentType: String = "application/json",
        body: String = """{"message":"Invalid token.","code":"key_retired"}""",
    ): Response {
        val request = Request.Builder().url("https://example.com/api/v1/manga").build()
        return Response
            .Builder()
            .request(request)
            .protocol(Protocol.HTTP_2)
            .code(code)
            .message(if (code == 200) "OK" else "Error")
            .apply {
                if (server != null) header("Server", server)
                if (cfMitigated != null) header("cf-mitigated", cfMitigated)
            }.body(body.toResponseBody(contentType.toMediaType()))
            .build()
    }

    @Test
    fun `detects real Cloudflare challenge responses`() {
        assertTrue(
            CloudflareInterceptor.isCloudflareChallenge(
                response(403, "cloudflare", "challenge", "text/html", "<html></html>"),
            ),
        )
        assertTrue(
            CloudflareInterceptor.isCloudflareChallenge(
                response(503, "cloudflare-nginx", "challenge", "text/html", "<html></html>"),
            ),
        )
        assertTrue(
            CloudflareInterceptor.isCloudflareChallenge(
                response(403, "cloudflare", "Challenge", "text/html", "<html></html>"),
            ),
        )
    }

    @Test
    fun `ignores non-challenge responses behind Cloudflare`() {
        assertFalse(CloudflareInterceptor.isCloudflareChallenge(response(403, "cloudflare", cfMitigated = null)))
        assertFalse(CloudflareInterceptor.isCloudflareChallenge(response(503, "cloudflare", cfMitigated = null)))
        assertFalse(CloudflareInterceptor.isCloudflareChallenge(response(403, "nginx", cfMitigated = "challenge")))
        assertFalse(CloudflareInterceptor.isCloudflareChallenge(response(200, "cloudflare", cfMitigated = "challenge")))
    }

    @Test
    fun `passes non-challenge JSON 403 through untouched`() {
        val body = """{"message":"Invalid token.","code":"key_retired"}"""
        val original = response(code = 403, server = "cloudflare", cfMitigated = null, body = body)
        val client =
            OkHttpClient
                .Builder()
                .addInterceptor(CloudflareInterceptor(setUserAgent = {}))
                .addInterceptor { original }
                .build()

        val returned = client.newCall(original.request).execute()

        assertSame(original, returned)
        assertEquals(403, returned.code)
        assertEquals(body, returned.body.string())
    }
}

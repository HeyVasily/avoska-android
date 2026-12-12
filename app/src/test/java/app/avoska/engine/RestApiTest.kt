package app.avoska.engine

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.util.concurrent.TimeUnit.NANOSECONDS
import java.util.concurrent.TimeUnit.SECONDS

class RestApiTest {
    @Test
    fun requestsFollowTheCurrentSessionAddress(): Unit = runBlocking {
        var address = "127.0.0.1:12345"
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals("fixture", request.header("X-API-Key"))
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(request.url.port.toString().toResponseBody()).build()
        }.build()
        val api = RestApi(SyncthingSession({ address }, "fixture", "fixture"), client)

        assertEquals("12345", api.get("rest", "system", "status").toString())
        address = "127.0.0.1:23456"
        assertEquals("23456", api.events(0).toString())
        address = ""
        assertThrows(IOException::class.java) { api.get("rest", "system", "status") }
    }

    @Test
    fun configWritesRequireHttp200() {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(202).message("Accepted").body("".toResponseBody()).build()
        }.build()
        val api = RestApi(SyncthingSession("127.0.0.1:1", "fixture", "fixture"), client)

        val error = assertThrows(RestHttpError::class.java) {
            api.patch("rest", "config", "folders", "media", body = buildJsonObject {})
        }
        assertEquals(202, error.status)
        assertEquals(202, assertThrows(RestHttpError::class.java) { api.delete("rest", "config", "folders", "media") }.status)
    }

    @Test
    fun eventsHaveTheirOwnDeadlineBeyondTheLocalCallTimeout() = runBlocking {
        val client = OkHttpClient.Builder().callTimeout(5, SECONDS).addInterceptor { chain ->
            val request = chain.request()
            val timeout = NANOSECONDS.toSeconds(chain.call().timeout().timeoutNanos())
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(timeout.toString().toResponseBody())
                .build()
        }.build()
        val api = RestApi(SyncthingSession("127.0.0.1:1", "fixture", "fixture"), client)

        assertEquals("5", api.get("rest", "config").toString())
        val body = buildJsonObject {}
        assertEquals(RestApi.CONFIG_TIMEOUT_SECONDS.toString(), api.put("rest", "config", "folders", "media", body = body).toString())
        assertEquals(RestApi.CONFIG_TIMEOUT_SECONDS.toString(), api.patch("rest", "config", "devices", "peer", body = body).toString())
        assertEquals(RestApi.CONFIG_TIMEOUT_SECONDS.toString(), api.delete("rest", "config", "devices", "peer").toString())
        assertEquals("5", api.post("rest", "db", "ignores", body = body).toString())
        assertEquals((RestApi.EVENT_TIMEOUT_SECONDS + 30).toString(), api.events(0).toString())
    }
}

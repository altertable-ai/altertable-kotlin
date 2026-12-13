@file:OptIn(AltertableInternal::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@file:Suppress("DEPRECATION")

package ai.altertable.sdk

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.net.CookieHandler
import java.net.CookieManager
import java.net.CookiePolicy
import java.net.HttpCookie
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList

/** Public-client fixture checks through the default Ktor/OkHttp engine, not MockEngine. */
class SpecV014TransportTest {
    private data class Request(
        val path: String,
        val headers: Map<String, List<String>>,
        val records: List<JsonObject>,
    )

    private class Server(
        status: (Int) -> Int = { 200 },
    ) : AutoCloseable {
        val requests = CopyOnWriteArrayList<Request>()
        private val httpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val baseUrl = "http://127.0.0.1:${httpServer.address.port}"

        init {
            httpServer.createContext("/") { exchange ->
                val body = exchange.requestBody.bufferedReader().use { it.readText() }
                requests +=
                    Request(
                        exchange.requestURI.path,
                        exchange.requestHeaders.mapKeys { it.key.lowercase() },
                        Json.parseToJsonElement(body).jsonArray.map { it.jsonObject },
                    )
                val code = status(requests.size)
                exchange.responseHeaders.add("Set-Cookie", "visitor=server-secret; Path=/")
                if (code == 307) exchange.responseHeaders.add("Location", "$baseUrl/redirected")
                val response = "{}".toByteArray()
                exchange.sendResponseHeaders(code, response.size.toLong())
                exchange.responseBody.use { it.write(response) }
            }
            httpServer.start()
        }

        override fun close() = httpServer.stop(0)
    }

    private fun fixture(name: String): JsonObject {
        val relative = "specs/product-analytics/fixtures/$name.json"
        val file = listOf(File(relative), File("../$relative")).first { it.isFile }
        return Json.parseToJsonElement(file.readText()).jsonObject
    }

    private fun JsonObject.callerProperties(): Map<String, Any> =
        mapValues { (_, value) ->
            when (value) {
                JsonNull -> JsonNull
                is JsonPrimitive -> if (value.isString) value.content else value.content.toInt()
                else -> value
            }
        }

    private fun client(
        scope: TestScope,
        server: Server,
        mode: TrackingMode = TrackingMode.AUDIENCE,
        retries: Int = 0,
        hooks: List<EventInterceptor> = emptyList(),
    ): AltertableClient =
        AltertableClient(
            AltertableConfig(
                apiKey = "environment-bound-key",
                environment = "ignored-staging",
                mode = mode,
                dispatcher = StandardTestDispatcher(scope.testScheduler),
                network = NetworkConfig(baseUrl = server.baseUrl, maxRetries = retries),
                tracking = TrackingConfig(flushIntervalMs = 1_000_000),
                beforeSend = hooks,
            ),
            InMemoryStorage(),
        )

    private fun assertAudience(request: Request) {
        assertEquals("environment-bound-key", request.headers["x-api-key"]?.single())
        assertNull(request.headers["cookie"])
        assertNull(request.headers["cookie2"])
        assertNull(request.headers["authorization"])
        request.records.forEach { record ->
            assertEquals(setOf("event", "timestamp", "properties", "mode"), record.keys)
            assertEquals("audience", record["mode"]!!.jsonPrimitive.content)
            Instant.parse(record["timestamp"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun `audience track fixture survives caller hook and final real transport`() =
        runTest {
            val fixture = fixture("audience_track_basic")
            val input = fixture["input"]!!.jsonObject
            val properties = input["properties"]!!.jsonObject.callerProperties()
            val before = properties.toMap()
            Server().use { server ->
                val hooks: List<EventInterceptor> = listOf { (it as Event.Track).copy(properties = properties) }
                client(this, server, hooks = hooks).use { client ->
                    runCurrent()
                    client.identify("")
                    client.alias("")
                    client.updateTraits(mapOf("email" to "not-sent"))
                    client.track(input["event"]!!.jsonPrimitive.content)
                    runCurrent()
                    client.awaitFlush()
                    assertEquals(1, server.requests.size)
                    val request = server.requests.single()
                    assertEquals("/track", request.path)
                    assertAudience(request)
                    val expected = fixture["output"]!!.jsonObject["payload"]!!.jsonObject
                    val actual = request.records.single().filterKeys { it != "timestamp" }
                    assertEquals(expected.filterKeys { it != "timestamp" }, actual)
                    assertEquals(before, properties)
                }
            }
        }

    @Test
    fun `all audience URL fixtures are reduced over real HTTP`() =
        runTest {
            val cases = fixture("audience_urls")["cases"]!!.jsonArray
            Server().use { server ->
                client(this, server).use { client ->
                    runCurrent()
                    cases.forEachIndexed { index, case ->
                        val value = case.jsonObject["input"]!!
                        val property: Any =
                            when {
                                value == JsonNull -> JsonNull
                                value.jsonPrimitive.isString -> value.jsonPrimitive.content
                                else -> value.jsonPrimitive.content.toInt()
                            }
                        client.track("URL $index", mapOf("\$url" to property, "\$referer" to property))
                    }
                    runCurrent()
                    client.awaitFlush()
                    server.requests.forEach(::assertAudience)
                    val records = server.requests.flatMap { it.records }
                    assertEquals(cases.size, records.size)
                    cases.zip(records).forEach { (case, record) ->
                        val properties = record["properties"]!!.jsonObject
                        assertEquals(case.jsonObject["url"], properties["\$url"])
                        assertEquals(case.jsonObject["referer"], properties["\$referer"])
                    }
                }
            }
        }

    @Test
    fun `audience retries and subsequent deliveries never replay cookies`() =
        runTest {
            val previous = CookieHandler.getDefault()
            val ambient = CookieManager(null, CookiePolicy.ACCEPT_ALL)
            CookieHandler.setDefault(ambient)
            try {
                Server { count -> if (count == 1) 503 else 200 }.use { server ->
                    ambient.cookieStore.add(URI(server.baseUrl), HttpCookie("ambient", "product-secret"))
                    client(this, server, retries = 1).use { client ->
                        runCurrent()
                        client.track("First")
                        runCurrent()
                        client.awaitFlush()
                        client.track("Second")
                        runCurrent()
                        client.awaitFlush()
                        assertEquals(listOf("/track", "/track", "/track"), server.requests.map { it.path })
                        server.requests.forEach(::assertAudience)
                        assertEquals(
                            listOf("First", "First", "Second"),
                            server.requests.map {
                                it.records
                                    .single()["event"]!!
                                    .jsonPrimitive.content
                            },
                        )
                        assertEquals(listOf("ambient"), ambient.cookieStore.cookies.map { it.name })
                    }
                }
            } finally {
                CookieHandler.setDefault(previous)
            }
        }

    @Test
    fun `POST redirects are refused without replaying response cookies`() =
        runTest {
            Server { 307 }.use { server ->
                client(this, server).use { client ->
                    runCurrent()
                    client.track("Not redirected")
                    runCurrent()
                    client.awaitFlush()
                    assertEquals(1, server.requests.size)
                    assertAudience(server.requests.single())
                    assertEquals("/track", server.requests.single().path)
                    assertEquals(1, client.eventQueue.flush().size)
                }
            }
        }

    @Test
    fun `deprecated environment is omitted from all endpoints over real HTTP`() =
        runTest {
            val input = fixture("environment_deprecation")["input"]!!.jsonObject
            val properties = input["properties"]!!.jsonObject.callerProperties()
            Server().use { server ->
                client(this, server, mode = TrackingMode.PRODUCT).use { client ->
                    runCurrent()
                    client.identify("user_123", mapOf("environment" to "business-value"))
                    client.track(input["event"]!!.jsonPrimitive.content, properties)
                    client.alias("alias_123")
                    runCurrent()
                    client.awaitFlush()
                    assertEquals(setOf("/track", "/identify", "/alias"), server.requests.map { it.path }.toSet())
                    server.requests.forEach { request ->
                        assertEquals("environment-bound-key", request.headers["x-api-key"]?.single())
                        request.records.forEach { assertFalse(it.containsKey("environment")) }
                    }
                    val track =
                        server.requests
                            .single { it.path == "/track" }
                            .records
                            .single()
                    assertEquals(
                        input["properties"]!!.jsonObject["environment"],
                        track["properties"]!!.jsonObject["environment"],
                    )
                    assertTrue(track.containsKey("device_id"))
                    assertFalse(track.containsKey("mode"))
                }
            }
        }
}

package ai.opencode.server

import ai.opencode.core.dependencies.Clock
import ai.opencode.core.dependencies.ImmediateClock
import ai.opencode.core.dependencies.withDependenciesSuspending
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.server.live.DataPayload
import ai.opencode.server.live.perform
import ai.opencode.server.live.request
import ai.opencode.server.live.untilLinkChanges
import ai.opencode.server.retry.AppPhase
import ai.opencode.server.retry.NetworkRetry
import ai.opencode.server.retry.RequestIdempotency
import ai.opencode.server.retry.RetryEnvironment
import ai.opencode.server.retry.RetryPolicy
import ai.opencode.server.retry.TransportFailure
import ai.opencode.server.testing.WireFixture
import ai.opencode.server.testing.WireFixture.Reply
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Cache
import okhttp3.Request
import okhttp3.Response
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Starting connections over: fresh OkHttp pools, reads hung on a dead socket going again, and what
 * triggers it.
 */
class ServerLinkPoolTests {
    @get:Rule val isolation = TestIsolationRule()

    /** A store whose clock the test moves. */
    private fun store(
        resets: AtomicInteger = AtomicInteger(0),
        offset: AtomicReference<Duration> = AtomicReference(Duration.ZERO),
    ): ServerLinkStore = ServerLinkStore(
        health = {},
        resetPools = { resets.incrementAndGet() },
        now = { offset.get() },
    )

    @Test fun freshPoolsReplaceTheOldOnes() {
        val pools = RotatingPools { OpenCodeTransport.pools(TestNetworkBlock.interceptor) }
        val before = pools.current
        pools.reset()
        val after = pools.current
        assertNotSame(before.request, after.request)
        assertNotSame(before.measuredRequest, after.measuredRequest)
        assertNotSame(before.eventStream, after.eventStream)
        assertNotSame(before.request.connectionPool, after.request.connectionPool)
        assertEquals(after.request.dispatcher.maxRequests, after.request.dispatcher.maxRequestsPerHost)
    }

    @Test fun aResetForgetsAddressesBumpsTheEpochAndCoalescesABurst() {
        val resets = AtomicInteger(0)
        val offset = AtomicReference(Duration.ZERO)
        val store = store(resets, offset)
        store.adopt(ServerLinkTests.saved.at(ServerLinkTests.tailnet))
        store.reset(ServerLinkReset.Reroute)
        assertEquals(1, resets.get())
        assertEquals(ServerLinkEpoch(pools = 1, changes = 1), store.epoch)
        assertEquals("Raced again, not assumed", ServerLinkTests.lan, store.resolve(ServerLinkTests.saved).url)
        // Every window reroutes at once: one reset.
        store.reset(ServerLinkReset.Reroute)
        assertEquals(1, resets.get())
        offset.set(2.seconds)
        store.reset(ServerLinkReset.Retry)
        assertEquals(2, resets.get())
    }

    @Test fun onlyALongTripToTheBackgroundResets() {
        val resets = AtomicInteger(0)
        val offset = AtomicReference(Duration.ZERO)
        val store = store(resets, offset)
        store.note(AppPhase.Background)
        offset.set(5.seconds)
        store.note(AppPhase.Active)
        store.reset(ServerLinkReset.Foreground)
        assertEquals("A quick look at another app keeps the pools", 0, resets.get())
        store.note(AppPhase.Background)
        offset.set(5.seconds + ServerLinkStore.longBackground)
        store.note(AppPhase.Active)
        store.reset(ServerLinkReset.Foreground)
        assertEquals(1, resets.get())
        offset.set(60.seconds)
        store.reset(ServerLinkReset.Foreground)
        assertEquals("Each return counts once", 1, resets.get())
    }

    @Test fun twoTimeoutsInARowResetPoolsThatHadAnswered() {
        val resets = AtomicInteger(0)
        val offset = AtomicReference(Duration.ZERO)
        val store = store(resets, offset)
        store.noteTimeout()
        store.noteTimeout()
        assertEquals("Nothing has answered on these pools: the host is away, not the pools wedged", 0, resets.get())
        store.noteAnswer()
        store.noteTimeout()
        assertEquals(0, resets.get())
        store.noteTimeout()
        assertEquals(1, resets.get())
        // Fresh pools that haven't answered yet don't reset again and again.
        offset.set(5.seconds)
        store.noteTimeout()
        store.noteTimeout()
        store.noteTimeout()
        assertEquals(1, resets.get())
    }

    @Test fun aTimeoutInBetweenAnswersStartsTheCountOver() {
        val resets = AtomicInteger(0)
        val store = store(resets)
        store.noteAnswer()
        store.noteTimeout()
        store.noteAnswer()
        store.noteTimeout()
        assertEquals(0, resets.get())
    }

    @Test fun timeoutsDoNotResetPoolsWhileAStreamIsFresh() {
        val resets = AtomicInteger(0)
        val offset = AtomicReference(Duration.ZERO)
        val store = store(resets, offset)
        val server = ServerLinkTests.saved
        store.noteAnswer(server.persistenceID)
        store.noteStreamActivity(server)

        // Two timeouts landing together between 15 s heartbeats keep the healthy stream alive.
        offset.set(10.seconds)
        store.noteTimeout()
        store.noteTimeout()
        assertEquals(0, resets.get())

        // Once the stream goes silent past the window, two timeouts reset the pools again.
        offset.set(ServerLinkStore.liveStreamWindow)
        store.noteTimeout()
        assertEquals(0, resets.get())
        store.noteTimeout()
        assertEquals(1, resets.get())

        // An ended stream stops shielding immediately, even if its last line was recent.
        offset.set(30.seconds)
        store.noteAnswer(server.persistenceID)
        store.noteStreamActivity(server)
        store.noteStreamEnded(server)
        store.noteTimeout()
        store.noteTimeout()
        assertEquals(2, resets.get())
    }

    /**
     * Home's resume can arrive before the app's own activation is observed: the trip away still
     * counts. On Android [ServerLinkStore.followAppPhases] relays `AppPhases`, so the phases are
     * noted directly.
     */
    @Test fun aReturnCountsEvenBeforeTheAppsActivationArrives() {
        val resets = AtomicInteger(0)
        val offset = AtomicReference(Duration.ZERO)
        val store = store(resets, offset)
        store.note(AppPhase.Background)
        offset.set(ServerLinkStore.longBackground + 1.seconds)
        store.reset(ServerLinkReset.Foreground)
        assertEquals("Measured from leaving", 1, resets.get())
        store.note(AppPhase.Active)
        offset.set(ServerLinkStore.longBackground * 3)
        store.reset(ServerLinkReset.Foreground)
        assertEquals("That return was already counted", 1, resets.get())
    }

    @Test fun aReturnAfterTheAppsActivationCountsToo() {
        val resets = AtomicInteger(0)
        val offset = AtomicReference(Duration.ZERO)
        val store = store(resets, offset)
        store.note(AppPhase.Background)
        offset.set(ServerLinkStore.longBackground)
        store.note(AppPhase.Active)
        store.reset(ServerLinkReset.Foreground)
        assertEquals(1, resets.get())
    }

    @Test fun aMoveToAnotherAddressWakesWaitersButTheSameAddressDoesNot() = runBlocking {
        val store = store()
        val saved = ServerLinkTests.saved
        store.adopt(saved)
        assertEquals(0, store.epoch.changes)
        store.adopt(saved)
        assertEquals(0, store.epoch.changes)
        val woke = AtomicBoolean(false)
        val waiter = launch(Dispatchers.Default) {
            store.changed(0)
            woke.set(true)
        }
        delay(50)
        assertFalse(woke.get())
        store.adopt(saved.at(ServerLinkTests.tailnet))
        withTimeout(5_000) { waiter.join() }
        assertTrue(woke.get())
        assertEquals(ServerLinkEpoch(pools = 0, changes = 1), store.epoch)
    }

    // Interrupting reads

    /** A read stuck on a socket the phone moved away from goes again on the fresh pools at once instead of waiting out its timeout. */
    @Test fun aHungReadGoesAgainWhenTheConnectionsReset() = runBlocking {
        val attempts = AtomicInteger(0)
        val fixture = WireFixture { if (attempts.incrementAndGet() == 1) Reply.Silent else Reply.Json(200, """{"data":[]}""") }
        try {
            val store = store()
            val started = TimeSource.Monotonic.markNow()
            val read = async(Dispatchers.Default) {
                withDependenciesSuspending({
                    this[ServerLinkClient] = ServerLinkClient.live(store)
                    this[Clock] = ImmediateClock()
                }) {
                    NetworkRetry.policy.withValue(RetryPolicy.request) {
                        NetworkRetry.environment.withValue(RetryEnvironment.online(unit = 0.0)) {
                            request<DataPayload<List<String>>>("/api/session", server = fixture.server)
                        }
                    }
                }
            }
            for (attempt in 0 until 100) {
                if (attempts.get() != 0) break
                delay(10)
            }
            delay(50)
            store.reset(ServerLinkReset.Reroute)
            withTimeout(9_000) { read.await() }
            assertEquals(2, attempts.get())
            assertTrue("Not the 10 s request timeout", started.elapsedNow() < 5.seconds)
        } finally {
            fixture.close()
        }
    }

    /** A GET that spends something (a pairing code) or a probe of one address isn't cut off either. */
    @Test fun anUnsafeGetOrAProbeIsNotInterrupted() {
        for (probe in listOf(false, true)) {
            anUnsafeGetOrAProbeIsNotInterrupted(probe)
        }
    }

    private fun anUnsafeGetOrAProbeIsNotInterrupted(probe: Boolean) = runBlocking {
        val fixture = WireFixture { Reply.Silent }
        try {
            val store = store()
            val finished = AtomicBoolean(false)
            val read = launch(Dispatchers.Default) {
                withDependenciesSuspending({ this[ServerLinkClient] = ServerLinkClient.live(store) }) {
                    NetworkRetry.policy.withValue(RetryPolicy.once) {
                        runCatching {
                            perform(
                                "/auth/connect/code",
                                idempotency = if (probe) RequestIdempotency.Idempotent else RequestIdempotency.Unsafe,
                                isConnectionProbe = probe,
                                server = fixture.server,
                            )
                        }.exceptionOrNull()?.let { if (it is CancellationException) throw it }
                    }
                }
                finished.set(true)
            }
            for (attempt in 0 until 100) {
                if (fixture.requests.isNotEmpty()) break
                delay(10)
            }
            store.reset(ServerLinkReset.Retry)
            delay(300)
            assertFalse("Still waiting for its answer (probe: $probe)", finished.get())
            read.cancel()
            read.join()
            assertEquals(1, fixture.requests.size)
        } finally {
            fixture.close()
        }
    }

    /** A change that lands before the read is sent (while its address was being found) still sends it again. */
    @Test fun aChangeBeforeTheReadStartsCountsToo() = runBlocking {
        val store = store()
        val link = ServerLinkClient.live(store)
        val before = store.epoch
        store.reset(ServerLinkReset.Reroute)
        val started = TimeSource.Monotonic.markNow()
        val error = runCatching {
            untilLinkChanges(before, ServerLinkTests.saved, link) { delay(30.seconds) }
        }.exceptionOrNull()
        assertTrue(error != null && error !is CancellationException)
        assertTrue(started.elapsedNow() < 2.seconds)
    }

    /** Timeouts from probes don't count toward a reset; a read's do. */
    @Test fun probeTimeoutsDontResetThePools() = runBlocking {
        val fixture = WireFixture { Reply.Failure(UrlErrorCode.TIMED_OUT) }
        try {
            val resets = AtomicInteger(0)
            val store = store(resets)
            store.noteAnswer()
            withDependenciesSuspending({ this[ServerLinkClient] = ServerLinkClient.live(store) }) {
                NetworkRetry.policy.withValue(RetryPolicy.once) {
                    NetworkRetry.environment.withValue(RetryEnvironment.online()) {
                        for (probe in listOf(true, true, false, false)) {
                            try {
                                perform("/api/info", isConnectionProbe = probe, server = fixture.server)
                            } catch (error: OpenCodeClientError) {
                                // Timed out, as expected.
                            }
                            if (probe) assertEquals(0, resets.get())
                        }
                    }
                }
            }
            assertEquals(1, resets.get())
        } finally {
            fixture.close()
        }
    }

    /** A reset ends the event stream on the retired pools, as a retryable interruption: the socket under it may be the wedged one. */
    @Test fun aResetEndsTheEventStream() = runBlocking {
        val fixture = WireFixture { Reply.Open(200, "data: {\"type\":\"server.connected\"}\n\n") }
        try {
            val store = store()
            val outcome = AtomicReference<OpenCodeClientError?>(null)
            val connected = AtomicBoolean(false)
            val reader = launch(Dispatchers.Default) {
                withDependenciesSuspending({ this[ServerLinkClient] = ServerLinkClient.live(store) }) {
                    try {
                        OpenCodeClient.liveValue.events(fixture.server).collect { event ->
                            if (event == OpenCodeServerEvent.Connected) connected.set(true)
                        }
                    } catch (error: OpenCodeClientError) {
                        outcome.set(error)
                    }
                }
            }
            for (attempt in 0 until 200) {
                if (connected.get()) break
                delay(10)
            }
            assertTrue(connected.get())
            store.reset(ServerLinkReset.Timeouts)
            for (attempt in 0 until 200) {
                if (outcome.get() != null) break
                delay(10)
            }
            reader.cancel()
            assertEquals(TransportFailure.Interrupted, outcome.get()?.transport)
        } finally {
            fixture.close()
        }
    }

    /** A send isn't cut off: whether it acted would be unknown. */
    @Test fun aPostInFlightIsNotInterrupted() = runBlocking {
        val fixture = WireFixture { Reply.Silent }
        try {
            val store = store()
            val finished = AtomicBoolean(false)
            val send = launch(Dispatchers.Default) {
                withDependenciesSuspending({ this[ServerLinkClient] = ServerLinkClient.live(store) }) {
                    NetworkRetry.policy.withValue(RetryPolicy.once) {
                        runCatching {
                            perform("/api/session", method = "POST", body = "{}".encodeToByteArray(), server = fixture.server)
                        }.exceptionOrNull()?.let { if (it is CancellationException) throw it }
                    }
                }
                finished.set(true)
            }
            for (attempt in 0 until 100) {
                if (fixture.requests.isNotEmpty()) break
                delay(10)
            }
            store.reset(ServerLinkReset.Retry)
            delay(300)
            assertFalse("Still waiting for its answer", finished.get())
            send.cancel()
            send.join()
            assertEquals(1, fixture.requests.size)
        } finally {
            fixture.close()
        }
    }

    private class CatalogServer : AutoCloseable {
        val http = MockWebServer()
        @Volatile var cacheControl = "private, no-cache"
        @Volatile var vary = "Accept-Encoding, Authorization, X-OpenCode-Directory, X-Proxy-Key"
        @Volatile var tagged = true
        @Volatile var redirect: String? = null
        @Volatile var body = """[{"id":"p1"}]"""
        val seen = CopyOnWriteArrayList<Pair<Int, RecordedRequest>>()

        init {
            http.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.path == redirect) {
                        seen += 302 to request
                        return MockResponse().setResponseCode(302).addHeader("Location", "/moved").addHeader("Cache-Control", "max-age=3600")
                    }
                    val tag = "W/\"${body.hashCode()}\""
                    val response = MockResponse().addHeader("Cache-Control", cacheControl)
                        .addHeader("Vary", vary)
                        .addHeader("Set-Cookie", "session=cookie-secret")
                    if (tagged) response.addHeader("ETag", tag)
                    val fresh = tagged && request.getHeader("If-None-Match") == tag
                    seen += (if (fresh) 304 else 200) to request
                    return if (fresh) response.setResponseCode(304) else response.addHeader("Content-Type", "application/json").setBody(body)
                }
            }
            http.start()
        }

        val server get() = OpenCodeServer(url = "http://127.0.0.1:${http.port}", username = "user", password = "secret")
        val statuses get() = seen.map { it.first }

        override fun close() = http.close()
    }

    private fun withCatalogCache(block: suspend (RotatingPools, Cache, File) -> Unit) = runBlocking {
        val directory = Files.createTempDirectory("catalog").toFile()
        val pools = RotatingPools(DeferredCatalogCache { directory }) { OpenCodeTransport.pools(TestNetworkBlock.interceptor) }
        val cache = pools.current.catalog.cache!!
        try {
            withDependenciesSuspending({ this[OpenCodeTransport] = OpenCodeTransport(pools) }) { block(pools, cache, directory) }
        } finally {
            cache.close()
            directory.deleteRecursively()
        }
    }

    private suspend fun read(server: OpenCodeServer, path: String = "/api/project") = perform(path, server = server).data.decodeToString()

    private fun stored(cache: Cache, directory: File): String {
        cache.flush()
        return directory.walkTopDown().filter { it.isFile }.joinToString("\n") { it.readText() }
    }

    private fun assertNoSecrets(stored: String, server: OpenCodeServer) {
        for (secret in listOf(server.basicAuthorization!!.removePrefix("Basic "), "Authorization", "proxy-secret", "Set-Cookie", "cookie-secret")) {
            assertFalse(secret, stored.contains(secret, ignoreCase = true))
        }
    }

    private fun proxied(server: OpenCodeServer) = server.copy(headers = listOf(OpenCodeServer.Header("X-Proxy-Key", "proxy-secret")))

    @Test fun transportPoolsAttachDedicatedResponseCacheAndKeepMediaUncached() = withCatalogCache { pools, cache, directory ->
        assertEquals(File(directory, "http-cache"), cache.directory)
        assertEquals(64L * 1024 * 1024, cache.maxSize())
        pools.reset()
        assertSame(cache, pools.current.catalog.cache)
        for (client in listOf(pools.current.request, pools.current.measuredRequest, pools.current.longPoll, pools.current.eventStream, pools.current.media)) {
            assertNull(client.cache)
        }
        assertNull(OpenCodeTransport.testValue.catalog.cache)
    }

    @Test fun theCatalogCacheOpensOnceItsDirectoryIsKnown() {
        val directory = Files.createTempDirectory("catalog").toFile()
        var known: File? = null
        val pools = RotatingPools(DeferredCatalogCache { known }) { OpenCodeTransport.pools(TestNetworkBlock.interceptor) }
        try {
            assertNull(pools.current.catalog.cache)
            known = directory
            val cache = pools.current.catalog.cache
            assertEquals(File(directory, "http-cache"), cache?.directory)
            pools.reset()
            assertSame(cache, pools.current.catalog.cache)
            cache?.close()
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun catalogReadsRevalidateAcrossPoolResets() = withCatalogCache { pools, _, _ ->
        CatalogServer().use { catalog ->
            for (route in CatalogRoute.entries) {
                catalog.seen.clear()
                assertEquals(catalog.body, read(catalog.server, route.path))
                pools.reset()
                assertEquals(catalog.body, read(catalog.server, route.path))
                assertEquals(route.path, listOf(200, 304), catalog.statuses)
            }
            catalog.body = """[{"id":"p2"}]"""
            assertEquals(catalog.body, read(catalog.server))
            assertEquals(catalog.body, read(catalog.server))
            assertEquals(listOf(200, 304, 200, 304), catalog.statuses)
            assertTrue(catalog.seen.all { it.second.getHeader("Authorization") == catalog.server.basicAuthorization })
            assertTrue(catalog.seen.all { it.second.getHeader("X-OpenCode-Cache-Scope") == null })
        }
        assertEquals(listOf("/api/config/shell", "/api/skill", "/api/project", "/api/location"), CatalogRoute.entries.map { it.path })
    }

    @Test fun catalogsThatCanCarryConfiguredSecretsAreNotStored() = withCatalogCache { _, cache, directory ->
        CatalogServer().use { catalog ->
            catalog.body = """[{"settings":{"apiKey":"configured-secret"}}]"""
            val routes = listOf("/api/config", "/api/provider", "/api/model", "/api/agent")
            for (route in routes) {
                catalog.seen.clear()
                assertNull(route, CatalogRoute.of("GET", route))
                repeat(2) { assertEquals(catalog.body, read(catalog.server, route)) }
                assertEquals(route, listOf(200, 200), catalog.statuses)
            }
            assertEquals(0L, cache.size())
            assertFalse(cache.urls().hasNext())
            val stored = stored(cache, directory)
            for (text in routes + "configured-secret") assertFalse(text, stored.contains(text))
        }
    }

    @Test fun evictingAServerDropsItsCatalogsFromEveryAddressAndKeepsOthers() = withCatalogCache { pools, cache, directory ->
        CatalogServer().use { primary ->
            CatalogServer().use { alternate ->
                CatalogServer().use { other ->
                    other.body = """[{"id":"other"}]"""
                    val removed = primary.server.copy(alternateURLs = listOf(alternate.server.url))
                    read(removed)
                    perform("/api/skill", query = listOf("location[directory]" to "/work"), server = removed.at(alternate.server.url))
                    read(other.server)
                    assertEquals(3, cache.urls().asSequence().count())

                    pools.reset()
                    OpenCodeTransport(pools).evictCatalogs(removed)

                    assertEquals(listOf("${other.server.url}/api/project"), cache.urls().asSequence().toList())
                    val stored = stored(cache, directory)
                    assertFalse(stored.contains(primary.body))
                    assertTrue(stored.contains(other.body))
                    read(removed)
                    read(other.server)
                    assertEquals(listOf(200, 200), primary.statuses)
                    assertEquals(listOf(200, 304), other.statuses)
                }
            }
        }
    }

    @Test fun evictingAServerReachesCatalogsStoredBeforeThisLaunch() {
        val directory = Files.createTempDirectory("catalog").toFile()
        fun launch() = RotatingPools(DeferredCatalogCache { directory }) { OpenCodeTransport.pools(TestNetworkBlock.interceptor) }
        try {
            CatalogServer().use { catalog ->
                runBlocking {
                    val earlier = launch()
                    withDependenciesSuspending({ this[OpenCodeTransport] = OpenCodeTransport(earlier) }) { read(catalog.server) }
                    assertTrue(earlier.current.catalog.cache!!.size() > 0)
                    earlier.current.catalog.cache!!.close()

                    val later = launch()
                    OpenCodeTransport(later).evictCatalogs(catalog.server)
                    assertEquals(0L, later.current.catalog.cache!!.size())
                    later.current.catalog.cache!!.close()
                }
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun onlyTaggedCatalogReadsAreStored() = withCatalogCache { _, cache, _ ->
        CatalogServer().use { catalog ->
            repeat(2) { read(catalog.server, "/api/session") }
            repeat(2) { perform("/api/project", method = "PATCH", server = catalog.server) }
            catalog.tagged = false
            repeat(2) { read(catalog.server) }
            catalog.tagged = true
            catalog.cacheControl = "no-store"
            repeat(2) { read(catalog.server) }
            catalog.cacheControl = "private, no-cache"
            for (vary in listOf("*", "Accept-Encoding, *")) {
                catalog.vary = vary
                repeat(2) { read(catalog.server) }
            }
            assertEquals(List(12) { 200 }, catalog.statuses)
            assertEquals(0L, cache.size())

            catalog.seen.clear()
            catalog.vary = "Accept-Encoding"
            catalog.cacheControl = "max-age=3600"
            repeat(2) { read(catalog.server) }
            assertEquals("Every read still asks the server", listOf(200, 304), catalog.statuses)
        }
    }

    @Test fun cachedCatalogsStayWithTheirServerAndKeepNoCredentials() = withCatalogCache { _, cache, directory ->
        CatalogServer().use { one ->
            CatalogServer().use { two ->
                two.body = """[{"id":"other"}]"""
                read(one.server)
                assertEquals(two.body, read(two.server))
                assertEquals(one.body, read(one.server))
                assertEquals(listOf(200, 304), one.statuses)
                assertEquals(listOf(200), two.statuses)
            }
            one.seen.clear()
            val proxied = proxied(one.server)
            read(one.server.copy(password = "changed"))
            read(proxied)
            read(proxied)
            assertEquals(listOf(200, 200, 304), one.statuses)
            val stored = stored(cache, directory)
            assertTrue(stored.contains("/api/project"))
            assertNoSecrets(stored, one.server)
        }
    }

    @Test fun aRevalidationThatRefusesStorageEvictsTheEntryAndKeepsNoCredentials() = withCatalogCache { pools, cache, directory ->
        CatalogServer().use { catalog ->
            val server = proxied(catalog.server)
            var seen: Response? = null
            val watched = pools.current.catalog.newBuilder().addInterceptor { chain -> chain.proceed(chain.request()).also { seen = it.networkResponse } }.build()
            val transport = OpenCodeTransport(with(pools.current) { OpenCodeTransport.Pools(request, measuredRequest, longPoll, eventStream, media, watched) })
            withDependenciesSuspending({ this[OpenCodeTransport] = transport }) {
                val refusals = listOf(
                    "no-store" to "Authorization, X-Proxy-Key",
                    "no-store" to "*",
                    "private, no-cache" to "*",
                    "private, no-cache" to "Authorization, X-Proxy-Key, *",
                )
                for ((cacheControl, vary) in refusals) {
                    catalog.seen.clear()
                    read(server)
                    assertTrue(cache.size() > 0)
                    catalog.cacheControl = cacheControl
                    catalog.vary = vary
                    assertEquals(catalog.body, read(server))
                    assertEquals("X-OpenCode-Cache-Scope", seen?.header("Vary"))
                    assertNull(seen?.header("Set-Cookie"))
                    assertEquals(0L, cache.size())
                    assertNoSecrets(stored(cache, directory), server)
                    catalog.cacheControl = "private, no-cache"
                    catalog.vary = "Authorization, X-Proxy-Key"
                    read(server)
                    assertEquals("$cacheControl / $vary", listOf(200, 304, 200), catalog.statuses)
                    cache.evictAll()
                }
            }
        }
    }

    @Test fun untaggedRequestsCannotBorrowACachedScope() = withCatalogCache { pools, cache, directory ->
        CatalogServer().use { catalog ->
            read(catalog.server)
            val scope = Regex("[0-9a-f]{64}").find(stored(cache, directory))!!.value
            val forged = catalog.server.authorize(Request.Builder().url("${catalog.server.url}/api/project"))
                .header("X-OpenCode-Cache-Scope", scope).build()
            pools.current.catalog.newCall(forged).execute().use { it.body.bytes() }
            assertNull(catalog.seen.last().second.getHeader("X-OpenCode-Cache-Scope"))
            read(catalog.server)
            assertEquals(listOf(200, 200, 304), catalog.statuses)
        }
    }

    @Test fun redirectedCatalogReadsAreNotStored() = withCatalogCache { _, cache, _ ->
        CatalogServer().use { catalog ->
            catalog.redirect = "/api/project"
            repeat(2) { read(catalog.server) }
            assertEquals(listOf(302, 200, 302, 200), catalog.statuses)
            assertEquals(0L, cache.size())
        }
    }
}

package io.smsrelay.manager.net

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ManagerHttpClientTest {
    @Test
    fun defaultClientUsesFastTimeoutsAndHigherPerHostConcurrency() {
        val client = defaultManagerHttpClient()
        assertEquals(4_000, client.connectTimeoutMillis)
        assertEquals(10_000, client.readTimeoutMillis)
        assertEquals(12_000, client.callTimeoutMillis)
        assertEquals(16, client.dispatcher.maxRequestsPerHost)
        assertEquals(64, client.dispatcher.maxRequests)
        assertEquals(20_000, client.pingIntervalMillis)
        assertTrue(client.retryOnConnectionFailure)
        assertEquals(0, client.connectionPool.idleConnectionCount())
    }
}

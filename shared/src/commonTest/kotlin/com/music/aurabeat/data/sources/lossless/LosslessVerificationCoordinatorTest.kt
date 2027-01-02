package com.music.aurabeat.data.sources.lossless

import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class LosslessVerificationCoordinatorTest {

    @AfterTest
    fun tearDown() {
        LosslessVerificationCoordinator.resetForTest()
        LosslessProvider.all.forEach { it.session.forget() }
    }

    @Test
    fun unconfiguredProvidersReportNotConfiguredAndConfiguredReportAuthRequired() = runBlocking {
        LosslessProvider.all.forEach { it.session.forget() }
        LosslessVerificationCoordinator.verifyAllSequential(
            providers = listOf(LosslessProvider.Tidal, LosslessProvider.Qobuz),
            isConfigured = { it == LosslessProvider.Tidal },
        )
        assertEquals(
            ProviderVerificationStatus.AUTH_REQUIRED,
            LosslessVerificationCoordinator.statusOf(LosslessProvider.Tidal),
        )
        assertEquals(
            ProviderVerificationStatus.NOT_CONFIGURED,
            LosslessVerificationCoordinator.statusOf(LosslessProvider.Qobuz),
        )
    }

    @Test
    fun sequentialVerificationCoversEveryProviderInOrder() = runBlocking {
        val checked = mutableListOf<String>()
        LosslessVerificationCoordinator.verifyAllSequential(
            providers = LosslessProvider.all,
            isConfigured = { provider ->
                checked += provider.id
                false
            },
        )
        // Each configured-check sees every provider sequentially; second pass skips nothing.
        assertEquals(
            LosslessProvider.all.map { it.id },
            checked.take(LosslessProvider.all.size),
        )
    }
}

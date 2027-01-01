package com.example

import com.example.ble.BleConnectionState
import com.example.ble.BleDriverCoordinator
import com.example.ble.ConnectionSessionGuard
import com.example.ble.EcgStreamWatchdogPolicy
import com.example.ble.EcgWatchdogAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BleConnectionLoopFixTest {

    @Test
    fun testStaleDisconnectFromOldGenerationIsIgnored() {
        val guard = ConnectionSessionGuard()
        val oldGen = guard.beginConnect("H10-OLD")
        val activeGen = guard.onDeviceConnected("H10-ACTIVE")

        assertTrue("Active generation must advance past old attempt", activeGen > oldGen)

        val stale = guard.onDeviceDisconnected("H10-OLD", callbackGeneration = oldGen)
        assertTrue("Stale disconnect must be ignored", stale.shouldIgnore)
        assertFalse("Stale disconnect must not clear state", stale.shouldClearState)
        assertFalse("Stale disconnect must not trigger reconnect", stale.shouldReconnect)
        assertTrue("Active connection must stay intact", guard.isConnectedTo("H10-ACTIVE", activeGen))
    }

    @Test
    fun testUserDisconnectPreventsReconnectAndRejectsLateConnect() {
        val guard = ConnectionSessionGuard()
        val gen = guard.onDeviceConnected("A1B2C3D4")
        assertTrue(gen > 0L)

        val target = guard.beginUserDisconnect(nowMs = 10_000L)
        assertEquals("A1B2C3D4", target)

        val decision = guard.onDeviceDisconnected("A1B2C3D4", nowMs = 10_050L)
        assertFalse(decision.shouldIgnore)
        assertTrue(decision.shouldClearState)
        assertFalse("Manual disconnect must never auto-reconnect", decision.shouldReconnect)

        val lateConnGen = guard.onDeviceConnected("A1B2C3D4")
        assertEquals("Late deviceConnected after manual disconnect must be rejected", -1L, lateConnGen)

        assertEquals(1_550L, guard.requiredReconnectSettleDelayMs(nowMs = 11_000L))
        assertEquals(0L, guard.requiredReconnectSettleDelayMs(nowMs = 12_600L))
    }

    @Test
    fun testUnexpectedDisconnectTriggersReconnect() {
        val guard = ConnectionSessionGuard()
        val gen = guard.onDeviceConnected("A1B2C3D4")
        assertTrue(guard.isConnectedTo("A1B2C3D4", gen))

        val decision = guard.onDeviceDisconnected("A1B2C3D4", callbackGeneration = gen, nowMs = 20_000L)
        assertFalse(decision.shouldIgnore)
        assertTrue(decision.shouldClearState)
        assertTrue("Unexpected drop must trigger reconnect", decision.shouldReconnect)
    }

    @Test
    fun testSlowPmdStartupDoesNotTriggerAggressive10sDisconnectLoop() {
        val policy = EcgStreamWatchdogPolicy()
        policy.onConnected(nowMs = 0L)

        // At 10s, 15s, 20s: battery & HR may be arriving while PMD negotiates (ecgFeatureReady == false)
        assertEquals(EcgWatchdogAction.NONE, policy.evaluate(10_000L))
        assertEquals(EcgWatchdogAction.NONE, policy.evaluate(15_000L))
        assertEquals(EcgWatchdogAction.NONE, policy.evaluate(20_000L))
        assertEquals(EcgWatchdogAction.NONE, policy.evaluate(24_999L))

        // At 25s, policy retries ECG stream gently WITHOUT disconnecting the link
        assertEquals(EcgWatchdogAction.RETRY_ECG_STREAM, policy.evaluate(25_000L))
    }

    @Test
    fun testInitialEcgRetryBackoffAndEventualReconnectEscalation() {
        val policy = EcgStreamWatchdogPolicy()
        policy.onConnected(nowMs = 0L)
        policy.onEcgFeatureReady(nowMs = 1_000L)
        policy.onEcgStartAttempted(nowMs = 1_000L, isRetry = false)

        // Must wait full initial grace window (12s after ready)
        assertEquals(EcgWatchdogAction.NONE, policy.evaluate(11_000L))
        assertEquals(EcgWatchdogAction.RETRY_ECG_STREAM, policy.evaluate(13_000L))

        // Retry 1
        policy.onEcgStartAttempted(nowMs = 13_000L, isRetry = true)
        assertEquals(EcgWatchdogAction.NONE, policy.evaluate(20_000L))
        assertEquals(EcgWatchdogAction.RETRY_ECG_STREAM, policy.evaluate(23_000L))

        // Retry 2
        policy.onEcgStartAttempted(nowMs = 23_000L, isRetry = true)
        assertEquals(EcgWatchdogAction.NONE, policy.evaluate(35_000L))
        assertEquals(EcgWatchdogAction.RETRY_ECG_STREAM, policy.evaluate(38_000L))

        // Retry 3 (exhausts restart attempts; must still wait final grace before recycling link)
        policy.onEcgStartAttempted(nowMs = 38_000L, isRetry = true)
        assertEquals(EcgWatchdogAction.NONE, policy.evaluate(48_000L))
        assertEquals(EcgWatchdogAction.RECONNECT_LINK, policy.evaluate(53_000L))
    }

    @Test
    fun testMidStreamSilenceRetriesBeforeReconnecting() {
        val policy = EcgStreamWatchdogPolicy()
        policy.onConnected(nowMs = 0L)
        policy.onEcgFeatureReady(nowMs = 1_000L)
        policy.onEcgSampleReceived(nowMs = 2_000L)

        // Normal streaming silence < 15s stays untouched
        assertEquals(EcgWatchdogAction.NONE, policy.evaluate(12_000L))
        assertEquals(EcgWatchdogAction.RETRY_ECG_STREAM, policy.evaluate(17_000L))

        // If samples resume, watchdog resets cleanly
        policy.onEcgStartAttempted(nowMs = 17_000L, isRetry = true)
        policy.onEcgSampleReceived(nowMs = 18_000L)
        assertEquals(EcgWatchdogAction.NONE, policy.evaluate(25_000L))
    }

    @Test
    fun testAccAndClockSyncWaitForFirstEcgSample() {
        val policy = EcgStreamWatchdogPolicy()
        policy.onConnected(nowMs = 0L)
        policy.onAccFeatureReady()
        policy.onEcgFeatureReady(nowMs = 1_000L)

        assertFalse("ACC must wait for first ECG packet", policy.shouldStartAccNow())
        assertFalse("Clock sync must wait for first ECG packet", policy.shouldSyncClockNow())

        policy.onEcgSampleReceived(nowMs = 2_000L)
        assertTrue("ACC can start once ECG data arrives", policy.shouldStartAccNow())
        assertTrue("Clock sync can run once ECG data arrives", policy.shouldSyncClockNow())

        policy.markAccStarted()
        policy.markClockSynced()
        assertFalse(policy.shouldStartAccNow())
        assertFalse(policy.shouldSyncClockNow())
    }

    @Test
    fun testDriverCoordinatorPreventsDualConnections() {
        assertFalse(
            BleDriverCoordinator.shouldLaunchNativeFallback(
                sdkState = BleConnectionState.Scanning,
                nativeState = BleConnectionState.Disconnected
            )
        )
        assertFalse(
            BleDriverCoordinator.shouldLaunchNativeFallback(
                sdkState = BleConnectionState.Connecting("Polar H10"),
                nativeState = BleConnectionState.Disconnected
            )
        )
        assertFalse(
            BleDriverCoordinator.shouldLaunchNativeFallback(
                sdkState = BleConnectionState.Disconnected,
                nativeState = BleConnectionState.Connecting("Polar H10")
            )
        )
        assertTrue(
            BleDriverCoordinator.shouldLaunchNativeFallback(
                sdkState = BleConnectionState.Disconnected,
                nativeState = BleConnectionState.Disconnected
            )
        )

        assertTrue(BleDriverCoordinator.shouldCancelNative(BleConnectionState.Connecting("Polar H10")))
        assertTrue(BleDriverCoordinator.shouldCancelNative(BleConnectionState.Connected("Polar H10", true)))
        assertFalse(BleDriverCoordinator.shouldCancelNative(BleConnectionState.Scanning))

        assertTrue(BleDriverCoordinator.shouldCancelSdk(BleConnectionState.Connecting("Polar H10")))
        assertTrue(BleDriverCoordinator.shouldCancelSdk(BleConnectionState.Connected("Polar H10", false)))
        assertFalse(BleDriverCoordinator.shouldCancelSdk(BleConnectionState.Disconnected))
    }

    @Test
    fun testStalePmdStreamErrorDetection() {
        val alreadyInState = com.polar.androidcommunications.api.ble.exceptions.BleControlPointCommandError(
            "PMD start rejected",
            com.polar.androidcommunications.api.ble.model.gatt.client.pmd.PmdControlPointResponse.PmdControlPointResponseCode.ERROR_ALREADY_IN_STATE
        )
        val invalidState = com.polar.androidcommunications.api.ble.exceptions.BleControlPointCommandError(
            "PMD invalid state",
            com.polar.androidcommunications.api.ble.model.gatt.client.pmd.PmdControlPointResponse.PmdControlPointResponseCode.ERROR_INVALID_STATE
        )
        val invalidParam = com.polar.androidcommunications.api.ble.exceptions.BleControlPointCommandError(
            "PMD bad param",
            com.polar.androidcommunications.api.ble.model.gatt.client.pmd.PmdControlPointResponse.PmdControlPointResponseCode.ERROR_INVALID_PARAMETER
        )
        val wrapped = RuntimeException("Stream start failed", alreadyInState)

        assertTrue(com.example.ble.PolarBleSdkWrapper.isStalePmdStreamError(alreadyInState))
        assertTrue(com.example.ble.PolarBleSdkWrapper.isStalePmdStreamError(invalidState))
        assertTrue(com.example.ble.PolarBleSdkWrapper.isStalePmdStreamError(wrapped))
        assertTrue(com.example.ble.PolarBleSdkWrapper.isStalePmdStreamError(IllegalStateException("ERROR_ALREADY_IN_STATE")))
        assertFalse(com.example.ble.PolarBleSdkWrapper.isStalePmdStreamError(invalidParam))
        assertFalse(com.example.ble.PolarBleSdkWrapper.isStalePmdStreamError(RuntimeException("Timeout")))
        assertFalse(com.example.ble.PolarBleSdkWrapper.isStalePmdStreamError(null))
    }
}

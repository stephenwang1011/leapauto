package com.leapauto.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WidgetSyncCadencePolicyTest {

    @Test
    fun `driving task keeps the ten second cadence after a transient failure`() {
        assertTrue(
            WidgetSyncCadencePolicy.shouldContinueDrivingCadence(
                requestWasDriving = true,
                lastKnownDriving = null
            )
        )
        assertTrue(
            WidgetSyncCadencePolicy.shouldContinueDrivingCadence(
                requestWasDriving = true,
                lastKnownDriving = false
            )
        )
    }

    @Test
    fun `last known driving snapshot also keeps the ten second cadence`() {
        assertTrue(
            WidgetSyncCadencePolicy.shouldContinueDrivingCadence(
                requestWasDriving = false,
                lastKnownDriving = true
            )
        )
    }

    @Test
    fun `parked task remains on the parked cadence`() {
        assertFalse(
            WidgetSyncCadencePolicy.shouldContinueDrivingCadence(
                requestWasDriving = false,
                lastKnownDriving = false
            )
        )
    }

    @Test
    fun `post park unlocked follow-up checks at 45s and 90s then stops once locked or capped`() {
        // 刚从行车转入驻车且仍解锁 -> 45秒后第1次补刷
        org.junit.Assert.assertEquals(
            45L,
            WidgetSyncCadencePolicy.nextPostParkLockCheckDelaySeconds(
                requestWasDriving = true,
                previousAttempt = 0,
                currentDriving = false,
                currentLocked = false
            )
        )
        // 第1次补刷仍未锁 -> 90秒后第2次补刷
        org.junit.Assert.assertEquals(
            90L,
            WidgetSyncCadencePolicy.nextPostParkLockCheckDelaySeconds(
                requestWasDriving = false,
                previousAttempt = 1,
                currentDriving = false,
                currentLocked = false
            )
        )
        // 第2次补刷达上限 -> 停止追刷回归 30 分钟常规周期
        org.junit.Assert.assertNull(
            WidgetSyncCadencePolicy.nextPostParkLockCheckDelaySeconds(
                requestWasDriving = false,
                previousAttempt = 2,
                currentDriving = false,
                currentLocked = false
            )
        )
        // 已锁车 -> 立即停止追刷
        org.junit.Assert.assertNull(
            WidgetSyncCadencePolicy.nextPostParkLockCheckDelaySeconds(
                requestWasDriving = true,
                previousAttempt = 0,
                currentDriving = false,
                currentLocked = true
            )
        )
        // 普通 30 分钟驻车周期刷新（非刚停稳且不在追刷链）-> 不额外触发短时追刷
        org.junit.Assert.assertNull(
            WidgetSyncCadencePolicy.nextPostParkLockCheckDelaySeconds(
                requestWasDriving = false,
                previousAttempt = 0,
                currentDriving = false,
                currentLocked = false
            )
        )
        // 重新进入行驶态 -> 交给行车快刷，不走驻车追刷
        org.junit.Assert.assertNull(
            WidgetSyncCadencePolicy.nextPostParkLockCheckDelaySeconds(
                requestWasDriving = false,
                previousAttempt = 1,
                currentDriving = true,
                currentLocked = false
            )
        )
    }
}

package com.leapauto.app

/**
 * Keeps a driving widget refresh loop alive through transient failures.
 *
 * A rapid request is created only after a confirmed driving status. If that
 * request fails before a new snapshot can be saved, it must retry at the same
 * cadence instead of silently falling back to the parked 30-minute schedule.
 */
object WidgetSyncCadencePolicy {
    const val MAX_POST_PARK_LOCK_CHECK_ATTEMPTS = 2
    private val POST_PARK_LOCK_CHECK_DELAYS_SECONDS = longArrayOf(45L, 90L)

    fun shouldContinueDrivingCadence(
        requestWasDriving: Boolean,
        lastKnownDriving: Boolean?
    ): Boolean = requestWasDriving || lastKnownDriving == true

    /**
     * 刚从行驶转入驻车且车门仍处于未上锁状态时，安排短时退避追刷（最多 2 次：45 秒、90 秒），
     * 覆盖下车后通过门把手按钮或远离自动锁车的延时窗口；一旦确认上锁或达到上限立即返回 null 回归 30 分钟常规周期。
     */
    fun nextPostParkLockCheckDelaySeconds(
        requestWasDriving: Boolean,
        previousAttempt: Int,
        currentDriving: Boolean,
        currentLocked: Boolean?
    ): Long? {
        if (currentDriving || currentLocked != false) return null
        val inFollowUpChain = requestWasDriving || previousAttempt > 0
        if (!inFollowUpChain) return null
        if (previousAttempt < 0 || previousAttempt >= MAX_POST_PARK_LOCK_CHECK_ATTEMPTS) return null
        return POST_PARK_LOCK_CHECK_DELAYS_SECONDS[previousAttempt]
    }
}

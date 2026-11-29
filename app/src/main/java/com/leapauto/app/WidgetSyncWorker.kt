package com.leapauto.app

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.widget.RemoteViews
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.leapauto.app.trip.TripReconciliationEngine
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Performs widget network synchronization outside the AppWidgetProvider receiver window. */
class WidgetSyncWorker(appContext: Context, workerParams: WorkerParameters) :
    Worker(appContext, workerParams) {

    override fun doWork(): Result {
        val context = applicationContext
        val requestWasDriving = inputData.getBoolean(KEY_DRIVING_SYNC, false)
        val postParkAttempt = inputData.getInt(KEY_POST_PARK_LOCK_ATTEMPT, 0)
        val manager = AppWidgetManager.getInstance(context)
        val controlWidgetIds = manager.getAppWidgetIds(ComponentName(context, ControlWidget::class.java))
        val compactWidgetIds = manager.getAppWidgetIds(ComponentName(context, CompactControlWidget::class.java))
        if (controlWidgetIds.isEmpty() && compactWidgetIds.isEmpty()) return Result.success()

        val store = SessionStore(context)
        var session: Session? = null
        return try {
            val current = store.load()
            session = current
            if (current.oldAuth == null || current.newAuth == null || current.selectedVin.isBlank()) {
                val fullViews = ControlWidget.baseViews(context)
                fullViews.setTextViewText(R.id.txtWUpdated, "打开 App 登录")
                ControlWidget.updateSyncCadence(context, null)
                updateWidgets(store, manager, controlWidgetIds, compactWidgetIds, fullViews, partial = false)
            } else {
                val config = store.loadVehicleConfig(current.selectedVin)
                val api = LeapmotorApi(current)
                val status = api.getVehicleState()
                val telemetryScheduleStart = WidgetStatusMapper.normalizeScheduledStartTime(
                    status.optString("chargeScheduleStart")
                )
                if (telemetryScheduleStart != null) {
                    store.saveScheduledChargeStartTime(current.selectedVin, telemetryScheduleStart)
                } else if (ChargeStatus.state(status) == 4) {
                    val cloudScheduleStart = WidgetStatusMapper.normalizeScheduledStartTime(
                        runCatching { api.getVehicleChargePlan()?.beginTime }.getOrNull()
                    )
                    if (cloudScheduleStart != null) {
                        store.saveScheduledChargeStartTime(current.selectedVin, cloudScheduleStart)
                        status.put("chargeScheduleStart", cloudScheduleStart)
                    }
                }
                ChargeNotificationManager.process(context, store, current.selectedVin, status)
                // [FEATURE: TRIP_LOG] Start
                try {
                    val rawMileage = status.opt("totalMileage") ?: status.opt("1318")
                    val mileageKm = rawMileage?.toString()?.toDoubleOrNull()
                    val rawSoc = status.opt("preciseSoc")
                        ?: status.opt("100003")
                        ?: status.opt("soc")
                        ?: status.opt("1204")
                    val socPercent = rawSoc?.toString()?.trim()?.removeSuffix("%")?.toDoubleOrNull()
                    val isDriving = WidgetStatusMapper.isDriving(status)
                    val gear = status.optString("gearStatus").takeIf { it.isNotBlank() }
                        ?: status.optString("1010").takeIf { it.isNotBlank() }
                    val fuelSocPercent = VehicleStatusMapper.fuelSocPercent(status)?.toDouble()
                    val settledRecord = TripReconciliationEngine.processTelemetry(
                        context = context,
                        vin = current.selectedVin,
                        mileageKm = mileageKm,
                        socPercent = socPercent,
                        isDriving = isDriving,
                        gear = gear,
                        locationName = null,
                        carType = current.selectedCarType,
                        fuelSocPercent = fuelSocPercent
                    )
                    // 仅当后台本次确实新结算了行程且终点为空时，即时解析一次当前驻车地名并回填（不落盘原始经纬度，平时刷新零额外高德开销）
                    if (settledRecord != null && settledRecord.endLocation.isNullOrBlank()) {
                        val resolvedName = resolveBackgroundLocationName(
                            context = context,
                            status = status,
                            carType = current.selectedCarType
                        )
                        if (!resolvedName.isNullOrBlank()) {
                            com.leapauto.app.trip.TripRecordStore(context)
                                .updateLatestLocation(current.selectedVin, resolvedName)
                        }
                    }
                } catch (_: Exception) {}
                // [FEATURE: TRIP_LOG] End

                val workerPowerType = VehiclePowerTypeResolver.fromStatus(
                    status, config.powerType, current.selectedCarType
                )
                val powerType = workerPowerType.toStatusPowerType()
                val partialViews = RemoteViews(context.packageName, R.layout.widget_layout)
                ControlWidget.renderStatus(context, partialViews, status, current.selectedCarType, partial = true)
                store.save(current)
                val updated = formatUpdatedTime()
                val cabinTemp = VehicleStatusMapper.cabinTemperature(status)
                partialViews.setTextViewText(R.id.txtWUpdated, ControlWidget.formatUpdatedWithCabinTemp(updated, cabinTemp))
                val previousDriving = store.loadWidgetSnapshot(current.selectedVin)?.driving == true
                val currentDriving = WidgetStatusMapper.isDriving(status)
                var effectiveLocked: Boolean? = null
                store.saveWidgetSnapshot(
                    vin = current.selectedVin,
                    carType = current.selectedCarType,
                    range = VehicleStatusMapper.widgetRange(status, session.selectedCarType, powerType) ?: "--",
                    soc = VehicleStatusMapper.electricSocPercent(status)
                        ?: VehicleStatusMapper.soc(status),
                    fuelSoc = VehicleStatusMapper.fuelSocPercent(status),
                    updated = updated,
                    powerType = workerPowerType,
                    electricRange = VehicleStatusMapper.electricRemainingRange(status),
                    fuelRange = VehicleStatusMapper.fuelRemainingRange(status),
                    electricTotalRange = VehicleStatusMapper.electricTotalRange(status),
                    fuelTotalRange = VehicleStatusMapper.fuelTotalRange(status),
                    statusLabel = WidgetStatusMapper.label(status, session.selectedCarType).orEmpty(),
                    locked = store.resolveEffectiveLock(current.selectedVin, WidgetStatusMapper.locked(status))
                        .also { effectiveLocked = it },
                    acEnabled = WidgetAcMapper.state(status),
                    acTone = ClimateTemperatureToneResolver.tone(
                        acEnabled = WidgetAcMapper.state(status),
                        coolingAndHeating = status.optInt("acCoolingAndHeating", status.optInt("coolingAndHeating", -1)).takeIf { it != -1 },
                        climateMode = status.optInt("climateMode", -1).takeIf { it != -1 },
                        targetTemperature = status.opt("acSetting")?.toString()?.toIntOrNull()
                    ),
                    chargingPower = ChargeStatus.power(status),
                    chargeState = ChargeStatus.state(status),
                    chargeSoc = ChargeStatus.socPercent(status.opt("soc")),
                    chargeRemainTime = ChargeStatus.remainingTime(status.opt("chargeRemainTime")),
                    driving = currentDriving,
                    capturedAt = System.currentTimeMillis(),
                    lastSuccessAt = System.currentTimeMillis(),
                    sessionGeneration = current.generation,
                    trunkState = TrunkStateMapper.fromSignal(status.opt("bbcmBackDoorStatus")),
                    sentryEnabled = WidgetSentryMapper.state(status),
                    windowOpen = WidgetStatusMapper.openWindowLabels(status, current.selectedCarType).isNotEmpty(),
                    cabinTemperature = VehicleStatusMapper.cabinTemperature(status)
                )
                ControlWidget.updateSyncCadence(
                    context = context,
                    driving = currentDriving,
                    rescheduleAfterCurrentSync = true
                )
                val nextLockCheckDelay = WidgetSyncCadencePolicy.nextPostParkLockCheckDelaySeconds(
                    requestWasDriving = requestWasDriving || previousDriving,
                    previousAttempt = postParkAttempt,
                    currentDriving = currentDriving,
                    currentLocked = effectiveLocked
                )
                if (nextLockCheckDelay != null) {
                    ControlWidget.enqueuePostParkLockCheck(
                        context = context,
                        delaySeconds = nextLockCheckDelay,
                        attempt = postParkAttempt + 1,
                        rescheduleAfterCurrentSync = postParkAttempt > 0
                    )
                } else if (postParkAttempt == 0 && (currentDriving || effectiveLocked == true)) {
                    ControlWidget.cancelPostParkLockCheck(context)
                }
                updateWidgets(store, manager, controlWidgetIds, compactWidgetIds, partialViews, partial = true)
                com.leapauto.app.tiles.TilePromptHelper.requestTilesUpdate(context)
            }
            Result.success()
        } catch (error: Exception) {
            val terminalAuthFailure = error is ApiException &&
                (SessionExpiry.isRefreshTokenInvalid(error.message) || error.httpStatus in setOf(401, 403))
            if (terminalAuthFailure) {
                store.invalidateWidgetSnapshot()
                val fullViews = ControlWidget.baseViews(context)
                fullViews.setTextViewText(R.id.txtWUpdated, "请打开App登录")
                ControlWidget.updateSyncCadence(context, null)
                updateWidgets(store, manager, controlWidgetIds, compactWidgetIds, fullViews, partial = false)
                return Result.success()
            }
            val snapshot = session?.let { current -> store.loadWidgetSnapshot(current.selectedVin) }
            val continueDrivingCadence = WidgetSyncCadencePolicy.shouldContinueDrivingCadence(
                requestWasDriving = requestWasDriving,
                lastKnownDriving = snapshot?.driving
            )
            if (snapshot != null) {
                // Preserve the last known-good data and timestamp on transient failures.
                val partialViews = RemoteViews(context.packageName, R.layout.widget_layout)
                ControlWidget.renderSnapshot(context, partialViews, snapshot, partial = true)
                ControlWidget.updateSyncCadence(
                    context,
                    continueDrivingCadence,
                    rescheduleAfterCurrentSync = true
                )
                updateWidgets(store, manager, controlWidgetIds, compactWidgetIds, partialViews, partial = true)
            } else {
                val fullViews = ControlWidget.baseViews(context)
                fullViews.setTextViewText(
                    R.id.txtWUpdated,
                    if (continueDrivingCadence) "正在重试" else "同步失败"
                )
                ControlWidget.updateSyncCadence(
                    context,
                    continueDrivingCadence,
                    rescheduleAfterCurrentSync = true
                )
                updateWidgets(store, manager, controlWidgetIds, compactWidgetIds, fullViews, partial = false)
            }
            Result.success()
        }
    }

    private fun updateWidgets(
        store: SessionStore,
        manager: AppWidgetManager,
        controlWidgetIds: IntArray,
        compactWidgetIds: IntArray,
        views: RemoteViews,
        partial: Boolean = true
    ) {
        store.suppressWidgetSyncFor(SUPPRESS_ECHO_WINDOW_MILLIS)
        if (controlWidgetIds.isNotEmpty()) {
            if (partial) {
                manager.partiallyUpdateAppWidget(controlWidgetIds, views)
            } else {
                manager.updateAppWidget(controlWidgetIds, views)
            }
        }
        if (compactWidgetIds.isNotEmpty()) {
            if (partial) {
                manager.partiallyUpdateAppWidget(compactWidgetIds, CompactControlWidget.partialViews(applicationContext))
            } else {
                manager.updateAppWidget(compactWidgetIds, CompactControlWidget.baseViews(applicationContext))
            }
        }
    }

    private fun formatUpdatedTime(): String =
        SimpleDateFormat("'今天' HH:mm'更新'", Locale.CHINA).format(Date())

    private fun resolveBackgroundLocationName(
        context: Context,
        status: org.json.JSONObject,
        carType: String
    ): String? {
        val nowMs = System.currentTimeMillis()
        val legacyT03 = carType.contains("T03", ignoreCase = true)
        val tsMs = VehicleLocationTimestamp.resolveEpochMs(
            status.opt(if (legacyT03) "collectTime" else VehicleLocationDomain.LOCATION_TIMESTAMP_SIGNAL),
            nowMs
        )
        val validation = if (legacyT03) {
            VehicleLocationDomain.validate(
                values = mapOf(
                    VehicleLocationDomain.PRIMARY_LONGITUDE_KEY to status.opt("longitude")
                        .takeUnless { it == org.json.JSONObject.NULL },
                    VehicleLocationDomain.PRIMARY_LATITUDE_KEY to status.opt("latitude")
                        .takeUnless { it == org.json.JSONObject.NULL }
                ),
                previous = null,
                queriedAtEpochMs = tsMs
            )
        } else {
            VehicleLocationDomain.validateVerifiedSignalMap(
                values = mapOf(
                    VehicleLocationDomain.VERIFIED_LONGITUDE_SIGNAL to
                        status.opt(VehicleLocationDomain.VERIFIED_LONGITUDE_SIGNAL)
                            .takeUnless { it == org.json.JSONObject.NULL },
                    VehicleLocationDomain.VERIFIED_LATITUDE_SIGNAL to
                        status.opt(VehicleLocationDomain.VERIFIED_LATITUDE_SIGNAL)
                            .takeUnless { it == org.json.JSONObject.NULL }
                ),
                previous = null,
                queriedAtEpochMs = tsMs
            )
        }
        val valid = validation as? VehicleLocationValidation.Valid ?: return null
        val address = VehicleLocationGeocoder.reverseGeocode(
            latitude = valid.location.latitude,
            longitude = valid.location.longitude,
            context = context
        ) ?: return null
        return address.shortAddress.ifBlank { address.fullAddress }.takeIf { it.isNotBlank() }
    }

    companion object {
        internal const val KEY_DRIVING_SYNC = "widget_driving_sync"
        internal const val KEY_POST_PARK_LOCK_ATTEMPT = "widget_post_park_lock_attempt"
        private const val SUPPRESS_ECHO_WINDOW_MILLIS = 10_000L
    }
}

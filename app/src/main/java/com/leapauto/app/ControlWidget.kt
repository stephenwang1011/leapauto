package com.leapauto.app

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.os.Build
import android.view.View
import androidx.core.content.ContextCompat
import android.widget.RemoteViews
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.json.JSONObject
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import java.util.concurrent.TimeUnit

/**
 * 零跑桌面插件：续航和四轮胎压在后台同步，四个图标入口复用现有控车服务。
 * 车况同步失败时保留可操作布局，并显示最近一次成功同步的数据。
 */
class ControlWidget : AppWidgetProvider() {

    companion object {
        const val ACTION_WIDGET_COMMAND = "com.leapauto.app.action.WIDGET_COMMAND"

        /** 在不重建布局的前提下，把控车进度回写到所有桌面插件实例。 */
        fun showControlStatus(
            context: Context,
            text: String,
            acEnabled: Boolean? = null,
            acTone: ClimateTemperatureTone = ClimateTemperatureTone.DEFAULT,
            locked: Boolean? = null
        ) {
            CompactControlWidget.showControlStatus(context, acEnabled, acTone, locked)
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, ControlWidget::class.java))
            if (ids.isEmpty()) return
            val themeContext = widgetThemeContext(context)
            val update = baseViews(context).apply {
                setTextViewText(R.id.txtWUpdated, text)
                val shouldUpdateSlots = acEnabled != null || locked != null
                if (shouldUpdateSlots) {
                    val store = SessionStore(context)
                    val currentVin = store.load().selectedVin
                    val snapshot = store.loadWidgetSnapshot(currentVin)
                    val effectiveLocked = locked ?: snapshot?.locked
                    applyActionSlots(
                        context = themeContext,
                        views = this,
                        actions = store.loadWidget4x2Actions(),
                        locked = effectiveLocked,
                        trunkState = snapshot?.trunkState ?: TrunkState.UNKNOWN,
                        sentryEnabled = snapshot?.sentryEnabled,
                        acEnabled = acEnabled ?: snapshot?.acEnabled,
                        acTone = acTone,
                        windowOpen = snapshot?.windowOpen,
                        scheduledAcEnabled = store.loadScheduledAcEnabled(currentVin)
                    )
                }
            }
            manager.partiallyUpdateAppWidget(ids, update)
        }

        /** 立即把本机保存的外观应用到所有已添加的小组件。 */
        fun refreshAppearance(context: Context) {
            CompactControlWidget.refreshAppearance(context)
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, ControlWidget::class.java))
            if (ids.isEmpty()) return
            // Re-render the complete tree so values-night text/icon resources are rebound too.
            manager.updateAppWidget(ids, baseViews(context))
        }

        fun enqueueSync(context: Context) {
            val request = OneTimeWorkRequestBuilder<WidgetSyncWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                "widget_status_sync",
                ExistingWorkPolicy.KEEP,
                request
            )
        }

        /**
         * Runs one network sync after a widget command when vehicle telemetry
         * may arrive just after the bounded command-confirmation window.
         * This uses a separate work name so a parked cadence request cannot
         * suppress the command's follow-up refresh.
         */
        fun enqueueCommandSync(context: Context, delaySeconds: Long = 0L) {
            val builder = OneTimeWorkRequestBuilder<WidgetSyncWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            if (delaySeconds > 0L) {
                builder.setInitialDelay(delaySeconds, TimeUnit.SECONDS)
            }
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                COMMAND_SYNC_WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                builder.build()
            )
        }

        /** 刚停车且仍处于解锁态时的短时追刷任务，捕获下车后门把手锁车/远离自动锁车。 */
        fun enqueuePostParkLockCheck(
            context: Context,
            delaySeconds: Long,
            attempt: Int,
            rescheduleAfterCurrentSync: Boolean = false
        ) {
            val request = OneTimeWorkRequestBuilder<WidgetSyncWorker>()
                .setInitialDelay(delaySeconds.coerceAtLeast(1L), TimeUnit.SECONDS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setInputData(workDataOf(WidgetSyncWorker.KEY_POST_PARK_LOCK_ATTEMPT to attempt))
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                POST_PARK_LOCK_SYNC_WORK_NAME,
                if (rescheduleAfterCurrentSync) {
                    ExistingWorkPolicy.APPEND_OR_REPLACE
                } else {
                    ExistingWorkPolicy.REPLACE
                },
                request
            )
        }

        fun cancelPostParkLockCheck(context: Context) {
            WorkManager.getInstance(context.applicationContext).cancelUniqueWork(POST_PARK_LOCK_SYNC_WORK_NAME)
        }

        /** Keeps a single silent refresh alive while at least one widget is installed. */
        fun schedulePeriodicSync(context: Context) {
            val request = PeriodicWorkRequestBuilder<WidgetSyncWorker>(30, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                PERIODIC_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
        }

        fun cancelPeriodicSync(context: Context) {
            WorkManager.getInstance(context.applicationContext).cancelUniqueWork(PERIODIC_WORK_NAME)
        }

        /**
         * Uses a short silent refresh while the vehicle is moving and the normal
         * parked cadence otherwise. Unknown state stops both loops until the
         * next explicit widget update or a successful app refresh.
         */
        fun updateSyncCadence(
            context: Context,
            driving: Boolean?,
            rescheduleAfterCurrentSync: Boolean = false
        ) {
            if (driving == true) {
                cancelPeriodicSync(context)
                cancelPostParkLockCheck(context)
                val request = OneTimeWorkRequestBuilder<WidgetSyncWorker>()
                    .setInitialDelay(DRIVING_SYNC_INTERVAL_SECONDS, TimeUnit.SECONDS)
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .setInputData(workDataOf(WidgetSyncWorker.KEY_DRIVING_SYNC to true))
                    .build()
                WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                    RAPID_WORK_NAME,
                    if (rescheduleAfterCurrentSync) {
                        // Do not cancel the Worker that just fetched the current snapshot.
                        ExistingWorkPolicy.APPEND_OR_REPLACE
                    } else {
                        ExistingWorkPolicy.REPLACE
                    },
                    request
                )
            } else if (driving == false) {
                WorkManager.getInstance(context.applicationContext).cancelUniqueWork(RAPID_WORK_NAME)
                schedulePeriodicSync(context)
            } else {
                WorkManager.getInstance(context.applicationContext).cancelUniqueWork(RAPID_WORK_NAME)
                cancelPostParkLockCheck(context)
                cancelPeriodicSync(context)
            }
        }

        /** Immediately renders the latest locally saved snapshot without starting another network call. */
        fun refreshData(context: Context) {
            val appContext = context.applicationContext
            CompactControlWidget.refreshData(appContext)
            val manager = AppWidgetManager.getInstance(appContext)
            val ids = manager.getAppWidgetIds(ComponentName(appContext, ControlWidget::class.java))
            if (ids.isEmpty()) return
            SessionStore(appContext).suppressWidgetSyncFor(10_000L)
            manager.partiallyUpdateAppWidget(ids, partialViews(appContext))
        }

        internal fun partialViews(context: Context, status: JSONObject, carType: String): RemoteViews =
            RemoteViews(context.packageName, R.layout.widget_layout).apply {
                renderStatus(context, this, status, carType, partial = true)
            }

        internal fun partialViews(context: Context, snapshot: SessionStore.WidgetSnapshot): RemoteViews =
            RemoteViews(context.packageName, R.layout.widget_layout).apply {
                renderSnapshot(context, this, snapshot, partial = true)
            }

        internal fun partialViews(context: Context): RemoteViews {
            val store = SessionStore(context)
            val snapshot = store.loadSelectedWidgetSnapshot()
            val views = RemoteViews(context.packageName, R.layout.widget_layout)
            if (snapshot != null) {
                renderSnapshot(context, views, snapshot, partial = true)
            } else {
                return baseViews(context)
            }
            return views
        }

        fun formatUpdatedTime(): String =
            SimpleDateFormat("'今天'HH:mm'更新'", Locale.CHINA).format(Date())

        internal fun formatUpdatedWithCabinTemp(updated: String, cabinTemp: String?): String {
            val baseUpdated = updated.replace("今天 ", "今天").trim()
            val cleanTemp = cabinTemp?.trim()?.takeIf { it.isNotBlank() }?.removePrefix("车内")?.trim()
            return if (!cleanTemp.isNullOrBlank()) {
                "$baseUpdated · 车内$cleanTemp"
            } else {
                baseUpdated
            }
        }

        internal fun baseViews(context: Context): RemoteViews = RemoteViews(context.packageName, R.layout.widget_layout).apply {
            val store = SessionStore(context)
            val themeContext = widgetThemeContext(context)
            val darkTheme = widgetEffectiveDarkTheme(context)
            applyWidgetBackground(context, this, darkTheme)
            applyStaticAppearance(themeContext, this)
            val snapshot = store.loadSelectedWidgetSnapshot()
            val session = store.load()
            val vehicles = store.loadVehicles()
            val matchedVehicle = vehicles.firstOrNull { it.vin == session.selectedVin }
            val fallbackNickname = session.selectedNickname.ifBlank { matchedVehicle?.nickname.orEmpty() }
            val config = store.loadVehicleConfig(
                vin = session.selectedVin,
                defaultModel = session.selectedCarType,
                defaultNickname = fallbackNickname
            )
            val appearance = resolveWidgetAppearance(config, snapshot?.carType ?: session.selectedCarType)
            setVehicleImage(this, appearance, session.selectedVin, context)
            val title = widgetTitle(config, appearance, session.selectedNickname, matchedVehicle?.nickname.orEmpty())
            setTextViewText(R.id.txtWTitle, title)
            val updatedText = formatUpdatedWithCabinTemp(snapshot?.updated ?: formatUpdatedTime(), snapshot?.cabinTemperature)
            setTextViewText(R.id.txtWUpdated, updatedText)
            snapshot?.let { snapshot ->
                val widgetPowerType = VehiclePowerTypeResolver.resolve(
                    configuredPowerType = config.powerType,
                    carType = snapshot.carType.ifBlank { session.selectedCarType },
                    cachedPowerType = snapshot.powerType,
                    hasFuelTelemetry = snapshot.fuelRange != null || snapshot.fuelSoc != null
                )
                setTextViewText(R.id.txtWTitle, title)
                setTextViewText(R.id.txtWRange, snapshot.range)
                applyRangePresentation(
                    themeContext,
                    this,
                    WidgetRangePresentationMapper.fromValues(
                        totalRange = snapshot.range,
                        electricRange = snapshot.electricRange,
                        fuelRange = snapshot.fuelRange,
                        electricTotalRange = snapshot.electricTotalRange,
                        fuelTotalRange = snapshot.fuelTotalRange,
                        electricSocPercent = snapshot.soc,
                        fuelSocPercent = snapshot.fuelSoc,
                        powerType = widgetPowerType
                    )
                )
                applyPureRangeTone(themeContext, this, snapshot.soc, widgetPowerType)
                setWidgetStatusText(
                    themeContext,
                    this,
                    WidgetStatusMapper.presentation(
                        chargeState = snapshot.chargeState,
                        chargeRemainTime = snapshot.chargeRemainTime,
                        fallbackLabel = snapshot.statusLabel,
                        soc = snapshot.chargeSoc,
                        chargingPower = snapshot.chargingPower,
                        scheduledChargeStart = store.loadStoredScheduledChargeStartTime(
                            session.selectedVin.ifBlank { snapshot.vin }
                        )
                    )
                )
                val access = store.widgetAccess(snapshot, session)
                setTextViewText(R.id.txtWUpdated, when (access) {
                    SessionStore.WidgetAccess.CONTROL -> snapshot.updated
                    SessionStore.WidgetAccess.NO_SESSION -> "请打开App登录"
                })
            } ?: run {
                applyRangePresentation(themeContext, this, WidgetRangePresentationMapper.fromValues(null, null, null, null))
                applyPureRangeTone(themeContext, this, null, null)
                setWidgetStatusText(themeContext, this, null)
                setTextViewText(
                    R.id.txtWUpdated,
                    when (store.widgetAccess(null, session)) {
                        SessionStore.WidgetAccess.CONTROL -> "等待同步"
                        SessionStore.WidgetAccess.NO_SESSION -> "请打开App登录"
                    }
                )
            }
            setOnClickPendingIntent(R.id.widgetRoot, openAppPendingIntent(context))
            applyActionSlots(
                context = themeContext,
                views = this,
                actions = store.loadWidget4x2Actions(),
                locked = snapshot?.locked,
                trunkState = snapshot?.trunkState ?: TrunkState.UNKNOWN,
                sentryEnabled = snapshot?.sentryEnabled,
                acEnabled = snapshot?.acEnabled,
                acTone = snapshot?.acTone ?: ClimateTemperatureTone.DEFAULT,
                windowOpen = snapshot?.windowOpen,
                scheduledAcEnabled = store.loadScheduledAcEnabled(session.selectedVin)
            )
        }

        internal fun renderStatus(context: Context, views: RemoteViews, status: JSONObject, carType: String, partial: Boolean = false) {
            val store = SessionStore(context)
            val themeContext = widgetThemeContext(context)
            val darkTheme = widgetEffectiveDarkTheme(context)
            // 增量与全量刷新均必须同步应用卡片底板，确保与当前深浅模式的文字图标颜色严格一致，杜绝日落日出深浅切换时底板与文字脱节
            applyWidgetBackground(context, views, darkTheme)
            applyStaticAppearance(themeContext, views)
            views.setOnClickPendingIntent(R.id.widgetRoot, openAppPendingIntent(context))
            val session = store.load()
            val vehicles = store.loadVehicles()
            val matchedVehicle = vehicles.firstOrNull { it.vin == session.selectedVin }
            val fallbackNickname = session.selectedNickname.ifBlank { matchedVehicle?.nickname.orEmpty() }
            val config = store.loadVehicleConfig(
                vin = session.selectedVin,
                defaultModel = carType,
                defaultNickname = fallbackNickname
            )
            val displayStatus = status
            val appearance = resolveWidgetAppearance(config, carType)
            val title = widgetTitle(config, appearance, session.selectedNickname, matchedVehicle?.nickname.orEmpty())
            views.setTextViewText(R.id.txtWTitle, title)
            val cabinTemp = VehicleStatusMapper.cabinTemperature(displayStatus)
            val updatedText = formatUpdatedWithCabinTemp(formatUpdatedTime(), cabinTemp)
            views.setTextViewText(R.id.txtWUpdated, updatedText)
            if (!partial) {
                setVehicleImage(views, appearance, session.selectedVin, context)
            }
            val effectivePowerType = VehiclePowerTypeResolver.fromStatus(
                status = displayStatus,
                configuredPowerType = config.powerType,
                carType = carType.ifBlank { session.selectedCarType }
            )
            val powerType = effectivePowerType.toStatusPowerType()
            val soc = VehicleStatusMapper.electricSocPercent(displayStatus)
            val preciseSocText = VehicleStatusMapper.displayPreciseSoc(
                displayStatus.opt("preciseSoc") ?: displayStatus.opt("soc")
            )
            views.setTextViewText(R.id.txtWRange, VehicleStatusMapper.widgetRange(displayStatus, carType, powerType) ?: "--")
            applyRangePresentation(
                themeContext,
                views,
                WidgetRangePresentationMapper.fromValues(
                    totalRange = VehicleStatusMapper.widgetRange(displayStatus, carType, powerType),
                    electricRange = VehicleStatusMapper.electricRemainingRange(displayStatus),
                    fuelRange = VehicleStatusMapper.fuelRemainingRange(displayStatus),
                    electricTotalRange = VehicleStatusMapper.electricTotalRange(displayStatus),
                    fuelTotalRange = VehicleStatusMapper.fuelTotalRange(displayStatus),
                    electricSocPercent = VehicleStatusMapper.electricSocPercent(displayStatus),
                    fuelSocPercent = VehicleStatusMapper.fuelSocPercent(displayStatus),
                    powerType = effectivePowerType
                )
            )
            applyPureRangeTone(themeContext, views, soc, effectivePowerType, preciseSocText)
            setWidgetStatusText(
                themeContext,
                views,
                WidgetStatusMapper.presentation(
                    status = displayStatus,
                    carType = carType,
                    scheduledChargeStart = store.loadStoredScheduledChargeStartTime(session.selectedVin)
                )
            )
            val acEnabled = WidgetAcMapper.state(displayStatus)
            val acTone = ClimateTemperatureToneResolver.tone(
                acEnabled = acEnabled,
                coolingAndHeating = displayStatus.optInt("acCoolingAndHeating", displayStatus.optInt("coolingAndHeating", -1)).takeIf { it != -1 },
                climateMode = displayStatus.optInt("climateMode", -1).takeIf { it != -1 },
                targetTemperature = displayStatus.opt("acSetting")?.toString()?.toIntOrNull()
            )
            val openWin = WidgetStatusMapper.openWindowLabels(displayStatus, carType).isNotEmpty()
            applyActionSlots(
                context = themeContext,
                views = views,
                actions = store.loadWidget4x2Actions(),
                locked = store.resolveEffectiveLock(session.selectedVin, WidgetStatusMapper.locked(displayStatus)),
                trunkState = TrunkStateMapper.fromSignal(displayStatus.opt("bbcmBackDoorStatus")),
                sentryEnabled = WidgetSentryMapper.state(displayStatus),
                acEnabled = acEnabled,
                acTone = acTone,
                preheatEnabled = BatteryPreheatState.fromRaw(displayStatus.opt("batteryThermalRequest")),
                windowOpen = openWin,
                scheduledAcEnabled = store.loadScheduledAcEnabled(session.selectedVin)
            )
        }

        internal fun renderSnapshot(context: Context, views: RemoteViews, snapshot: SessionStore.WidgetSnapshot, partial: Boolean = false) {
            val store = SessionStore(context)
            val themeContext = widgetThemeContext(context)
            val darkTheme = widgetEffectiveDarkTheme(context)
            // 增量与全量刷新均必须同步应用卡片底板，确保与当前深浅模式的文字图标颜色严格一致，杜绝日落日出深浅切换时底板与文字脱节
            applyWidgetBackground(context, views, darkTheme)
            applyStaticAppearance(themeContext, views)
            views.setOnClickPendingIntent(R.id.widgetRoot, openAppPendingIntent(context))
            val session = store.load()
            val vehicles = store.loadVehicles()
            val configVin = session.selectedVin.ifBlank { snapshot.vin }
            val matchedVehicle = vehicles.firstOrNull { it.vin == configVin }
            val fallbackNickname = session.selectedNickname.ifBlank { matchedVehicle?.nickname.orEmpty() }
            val config = store.loadVehicleConfig(
                vin = configVin,
                defaultModel = snapshot.carType,
                defaultNickname = fallbackNickname
            )
            val appearance = resolveWidgetAppearance(
                config,
                snapshot.carType.ifBlank { session.selectedCarType }
            )
            val title = widgetTitle(config, appearance, session.selectedNickname, matchedVehicle?.nickname.orEmpty())
            views.setTextViewText(R.id.txtWTitle, title)
            if (!partial) {
                setVehicleImage(views, appearance, configVin, context)
            }
            val widgetPowerType = VehiclePowerTypeResolver.resolve(
                configuredPowerType = config.powerType,
                carType = snapshot.carType.ifBlank { session.selectedCarType },
                cachedPowerType = snapshot.powerType,
                hasFuelTelemetry = snapshot.fuelRange != null || snapshot.fuelSoc != null
            )
            views.setTextViewText(R.id.txtWRange, snapshot.range)
            applyRangePresentation(
                themeContext,
                views,
                WidgetRangePresentationMapper.fromValues(
                    totalRange = snapshot.range,
                    electricRange = snapshot.electricRange,
                    fuelRange = snapshot.fuelRange,
                    electricTotalRange = snapshot.electricTotalRange,
                    fuelTotalRange = snapshot.fuelTotalRange,
                    electricSocPercent = snapshot.soc,
                    fuelSocPercent = snapshot.fuelSoc,
                    powerType = widgetPowerType
                )
            )
            applyPureRangeTone(themeContext, views, snapshot.soc, widgetPowerType)
            setWidgetStatusText(
                themeContext,
                views,
                WidgetStatusMapper.presentation(
                    chargeState = snapshot.chargeState,
                    chargeRemainTime = snapshot.chargeRemainTime,
                    fallbackLabel = snapshot.statusLabel.takeUnless {
                        snapshot.carType.contains("T03", ignoreCase = true) && it == "车窗未关闭"
                    },
                    soc = snapshot.chargeSoc,
                    chargingPower = snapshot.chargingPower,
                    scheduledChargeStart = store.loadStoredScheduledChargeStartTime(configVin)
                )
            )
            val updatedText = formatUpdatedWithCabinTemp(snapshot.updated, snapshot.cabinTemperature)
            views.setTextViewText(R.id.txtWUpdated, updatedText)
            applyActionSlots(
                context = themeContext,
                views = views,
                actions = store.loadWidget4x2Actions(),
                locked = snapshot.locked,
                trunkState = snapshot.trunkState,
                sentryEnabled = snapshot.sentryEnabled,
                acEnabled = snapshot.acEnabled,
                acTone = snapshot.acTone,
                windowOpen = snapshot.windowOpen,
                scheduledAcEnabled = store.loadScheduledAcEnabled(session.selectedVin)
            )
        }

        internal fun applyActionSlots(
            context: Context,
            views: RemoteViews,
            actions: List<String>,
            locked: Boolean?,
            trunkState: TrunkState,
            sentryEnabled: Boolean?,
            acEnabled: Boolean?,
            acTone: ClimateTemperatureTone,
            preheatEnabled: Boolean? = null,
            windowOpen: Boolean? = null,
            scheduledAcEnabled: Boolean? = null
        ) {
            val themeContext = widgetThemeContext(context)
            val iconColor = ContextCompat.getColor(themeContext, R.color.widget_action_icon)
            val darkTheme = widgetEffectiveDarkTheme(context)
            val defaultBackground = resolveWidgetActionBackground(context, darkTheme)

            val slotIds = listOf(R.id.slotW1, R.id.slotW2, R.id.slotW3, R.id.slotW4, R.id.slotW5)
            val btnBgIds = listOf(R.id.btnBgSlot1, R.id.btnBgSlot2, R.id.btnBgSlot3, R.id.btnBgSlot4, R.id.btnBgSlot5)
            val imgIds = listOf(R.id.imgWSlot1, R.id.imgWSlot2, R.id.imgWSlot3, R.id.imgWSlot4, R.id.imgWSlot5)
            val coolingIds = listOf(R.id.progressWSlot1AcCooling, R.id.progressWSlot2AcCooling, R.id.progressWSlot3AcCooling, R.id.progressWSlot4AcCooling, R.id.progressWSlot5AcCooling)
            val heatingIds = listOf(R.id.progressWSlot1AcHeating, R.id.progressWSlot2AcHeating, R.id.progressWSlot3AcHeating, R.id.progressWSlot4AcHeating, R.id.progressWSlot5AcHeating)
            val ventIds = listOf(R.id.progressWSlot1AcVent, R.id.progressWSlot2AcVent, R.id.progressWSlot3AcVent, R.id.progressWSlot4AcVent, R.id.progressWSlot5AcVent)
            val busyIds = listOf(R.id.progressWSlot1Busy, R.id.progressWSlot2Busy, R.id.progressWSlot3Busy, R.id.progressWSlot4Busy, R.id.progressWSlot5Busy)

            val busyCommand = SessionStore(context).getWidgetBusyCommand()

            val hasSpacers = actions.size <= 4
            views.setViewVisibility(R.id.spaceWActionStart, if (hasSpacers) View.VISIBLE else View.GONE)
            views.setViewVisibility(R.id.spaceWActionEnd, if (hasSpacers) View.VISIBLE else View.GONE)

            for (i in 0 until 5) {
                val slotId = slotIds[i]
                val btnBgId = btnBgIds[i]
                val imgId = imgIds[i]
                val coolingId = coolingIds[i]
                val heatingId = heatingIds[i]
                val ventId = ventIds[i]
                val busyId = busyIds[i]

                if (i >= actions.size) {
                    views.setViewVisibility(slotId, View.GONE)
                    continue
                }

                views.setViewVisibility(slotId, View.VISIBLE)
                val action = actions[i]
                val isBusy = isActionBusy(action, busyCommand)
                val tone = resolveActionTone(action, locked, trunkState, sentryEnabled, acEnabled, preheatEnabled, windowOpen)
                val slotBg = resolveActionBackground(tone, darkTheme, defaultBackground)
                val slotIconColor = resolveActionIconColor(tone, themeContext, iconColor)

                views.setInt(btnBgId, "setBackgroundResource", slotBg)
                views.setViewVisibility(busyId, if (isBusy) View.VISIBLE else View.GONE)

                if (isBusy) {
                    views.setViewVisibility(imgId, View.GONE)
                    views.setViewVisibility(coolingId, View.GONE)
                    views.setViewVisibility(heatingId, View.GONE)
                    views.setViewVisibility(ventId, View.GONE)
                    views.setOnClickPendingIntent(slotId, null)
                    continue
                }

                when (action) {
                    "unlock" -> {
                        views.setViewVisibility(imgId, View.VISIBLE)
                        views.setViewVisibility(coolingId, View.GONE)
                        views.setViewVisibility(heatingId, View.GONE)
                        views.setViewVisibility(ventId, View.GONE)
                        views.setImageViewResource(imgId, R.drawable.ic_phosphor_lock_open)
                        setImageTint(views, imgId, slotIconColor)
                        views.setFloat(imgId, "setAlpha", 1f)
                        views.setContentDescription(slotId, if (locked == false) "解锁（当前已解锁）" else "解锁")
                        views.setOnClickPendingIntent(slotId, click(context, "unlock"))
                    }
                    "lock" -> {
                        views.setViewVisibility(imgId, View.VISIBLE)
                        views.setViewVisibility(coolingId, View.GONE)
                        views.setViewVisibility(heatingId, View.GONE)
                        views.setViewVisibility(ventId, View.GONE)
                        views.setImageViewResource(imgId, R.drawable.ic_phosphor_lock)
                        setImageTint(views, imgId, slotIconColor)
                        views.setFloat(imgId, "setAlpha", 1f)
                        views.setContentDescription(slotId, if (locked == true) "上锁（当前已上锁）" else "上锁")
                        views.setOnClickPendingIntent(slotId, click(context, "lock"))
                    }
                    "sentry" -> {
                        views.setViewVisibility(imgId, View.VISIBLE)
                        views.setViewVisibility(coolingId, View.GONE)
                        views.setViewVisibility(heatingId, View.GONE)
                        views.setViewVisibility(ventId, View.GONE)
                        val presentation = WidgetSentryMapper.presentation(sentryEnabled)
                        views.setImageViewResource(imgId, R.drawable.ic_sentry)
                        setImageTint(views, imgId, slotIconColor)
                        views.setFloat(imgId, "setAlpha", 1f)
                        views.setContentDescription(slotId, presentation.contentDescription)
                        views.setOnClickPendingIntent(slotId, click(context, presentation.command))
                    }
                    "ac" -> {
                        val presentation = WidgetAcMapper.presentation(acEnabled, acTone)
                        val showCooling = presentation.showEnabledIcon && presentation.tone == ClimateTemperatureTone.COOLING
                        val showHeating = presentation.showEnabledIcon && presentation.tone == ClimateTemperatureTone.HEATING
                        val showVent = presentation.showEnabledIcon && presentation.tone == ClimateTemperatureTone.VENTILATION
                        val showOff = !presentation.showEnabledIcon

                        views.setViewVisibility(imgId, if (showOff) View.VISIBLE else View.GONE)
                        views.setViewVisibility(coolingId, if (showCooling) View.VISIBLE else View.GONE)
                        views.setViewVisibility(heatingId, if (showHeating) View.VISIBLE else View.GONE)
                        views.setViewVisibility(ventId, if (showVent) View.VISIBLE else View.GONE)

                        views.setImageViewResource(imgId, R.drawable.ic_phosphor_fan)
                        setImageTint(views, imgId, slotIconColor)
                        views.setFloat(imgId, "setAlpha", 1f)
                        views.setContentDescription(slotId, presentation.contentDescription)
                        val pendingIntent = presentation.command
                            ?.let { command -> click(context, command) }
                            ?: openAppPendingIntent(context)
                        views.setOnClickPendingIntent(slotId, pendingIntent)
                    }
                    "trunk" -> {
                        views.setViewVisibility(imgId, View.VISIBLE)
                        views.setViewVisibility(coolingId, View.GONE)
                        views.setViewVisibility(heatingId, View.GONE)
                        views.setViewVisibility(ventId, View.GONE)
                        val presentation = TrunkControlPresentationMapper.fromState(trunkState)
                        views.setImageViewResource(imgId, R.drawable.ic_phosphor_trunk_open)
                        setImageTint(views, imgId, slotIconColor)
                        views.setFloat(imgId, "setAlpha", if (trunkState == TrunkState.UNKNOWN) 0.65f else 1f)
                        views.setContentDescription(slotId, presentation.contentDescription)
                        views.setOnClickPendingIntent(
                            slotId,
                            presentation.command?.let { click(context, it) } ?: openAppPendingIntent(context)
                        )
                    }
                    "frunk" -> {
                        views.setViewVisibility(imgId, View.VISIBLE)
                        views.setViewVisibility(coolingId, View.GONE)
                        views.setViewVisibility(heatingId, View.GONE)
                        views.setViewVisibility(ventId, View.GONE)
                        views.setImageViewResource(imgId, R.drawable.ic_frunk)
                        setImageTint(views, imgId, slotIconColor)
                        views.setFloat(imgId, "setAlpha", 1f)
                        views.setContentDescription(slotId, "开前备箱")
                        views.setOnClickPendingIntent(slotId, click(context, "frunkOpen"))
                    }
                    "windowOpen" -> {
                        views.setViewVisibility(imgId, View.VISIBLE)
                        views.setViewVisibility(coolingId, View.GONE)
                        views.setViewVisibility(heatingId, View.GONE)
                        views.setViewVisibility(ventId, View.GONE)
                        views.setImageViewResource(imgId, R.drawable.ic_window_half)
                        setImageTint(views, imgId, slotIconColor)
                        views.setFloat(imgId, "setAlpha", 1f)
                        val isWinOpen = windowOpen == true
                        val targetCmd = WidgetWindowTogglePolicy.resolveCommand("windowOpen", isWinOpen)
                        views.setContentDescription(slotId, WidgetWindowTogglePolicy.contentDescription("windowOpen", isWinOpen))
                        views.setOnClickPendingIntent(slotId, click(context, targetCmd))
                    }
                    "windowVent" -> {
                        views.setViewVisibility(imgId, View.VISIBLE)
                        views.setViewVisibility(coolingId, View.GONE)
                        views.setViewVisibility(heatingId, View.GONE)
                        views.setViewVisibility(ventId, View.GONE)
                        views.setImageViewResource(imgId, R.drawable.ic_window_vent)
                        setImageTint(views, imgId, slotIconColor)
                        views.setFloat(imgId, "setAlpha", 1f)
                        val isWinOpen = windowOpen == true
                        val targetCmd = WidgetWindowTogglePolicy.resolveCommand("windowVent", isWinOpen)
                        views.setContentDescription(slotId, WidgetWindowTogglePolicy.contentDescription("windowVent", isWinOpen))
                        views.setOnClickPendingIntent(slotId, click(context, targetCmd))
                    }
                    "windowClose" -> {
                        views.setViewVisibility(imgId, View.VISIBLE)
                        views.setViewVisibility(coolingId, View.GONE)
                        views.setViewVisibility(heatingId, View.GONE)
                        views.setViewVisibility(ventId, View.GONE)
                        views.setImageViewResource(imgId, R.drawable.ic_phosphor_wind)
                        setImageTint(views, imgId, slotIconColor)
                        views.setFloat(imgId, "setAlpha", 1f)
                        views.setContentDescription(slotId, "一键关窗")
                        views.setOnClickPendingIntent(slotId, click(context, "windowClose"))
                    }
                    "sunshade" -> {
                        views.setViewVisibility(imgId, View.VISIBLE)
                        views.setViewVisibility(coolingId, View.GONE)
                        views.setViewVisibility(heatingId, View.GONE)
                        views.setViewVisibility(ventId, View.GONE)
                        views.setImageViewResource(imgId, R.drawable.ic_phosphor_sun)
                        setImageTint(views, imgId, slotIconColor)
                        views.setFloat(imgId, "setAlpha", 1f)
                        views.setContentDescription(slotId, "遮阳帘")
                        views.setOnClickPendingIntent(slotId, click(context, "sunshadeOpen"))
                    }
                    "horn" -> {
                        views.setViewVisibility(imgId, View.VISIBLE)
                        views.setViewVisibility(coolingId, View.GONE)
                        views.setViewVisibility(heatingId, View.GONE)
                        views.setViewVisibility(ventId, View.GONE)
                        views.setImageViewResource(imgId, R.drawable.ic_phosphor_bell_ringing)
                        setImageTint(views, imgId, slotIconColor)
                        views.setFloat(imgId, "setAlpha", 1f)
                        views.setContentDescription(slotId, "鸣笛寻车")
                        views.setOnClickPendingIntent(slotId, click(context, "horn"))
                    }
                    "batteryPreheat" -> {
                        views.setViewVisibility(imgId, View.VISIBLE)
                        views.setViewVisibility(coolingId, View.GONE)
                        views.setViewVisibility(heatingId, View.GONE)
                        views.setViewVisibility(ventId, View.GONE)
                        views.setImageViewResource(imgId, R.drawable.ic_phosphor_battery_charging)
                        setImageTint(views, imgId, slotIconColor)
                        views.setFloat(imgId, "setAlpha", 1f)
                        val preheatActive = preheatEnabled == true
                        views.setContentDescription(slotId, if (preheatActive) "电池预热（开启中）" else "电池预热")
                        views.setOnClickPendingIntent(
                            slotId,
                            click(context, if (preheatActive) "batteryPreheatOff" else "batteryPreheat")
                        )
                    }
                    "scheduledAc" -> {
                        views.setViewVisibility(imgId, View.VISIBLE)
                        views.setViewVisibility(coolingId, View.GONE)
                        views.setViewVisibility(heatingId, View.GONE)
                        views.setViewVisibility(ventId, View.GONE)
                        views.setImageViewResource(imgId, R.drawable.ic_phosphor_alarm)
                        setImageTint(views, imgId, slotIconColor)
                        views.setFloat(imgId, "setAlpha", 1f)
                        val isAcActive = scheduledAcEnabled == true
                        views.setContentDescription(slotId, if (isAcActive) "定时空调（已开启）" else "定时空调")
                        views.setOnClickPendingIntent(slotId, openScheduledAcPendingIntent(context))
                    }
                    else -> {
                        views.setViewVisibility(slotId, View.GONE)
                    }
                }
            }
        }

        private enum class ActionTone { NEUTRAL, SUCCESS, ALERT }

        private fun resolveActionTone(
            action: String,
            locked: Boolean?,
            trunkState: TrunkState,
            sentryEnabled: Boolean?,
            acEnabled: Boolean?,
            preheatEnabled: Boolean?,
            windowOpen: Boolean?
        ): ActionTone {
            return when (action) {
                "unlock" -> if (locked == false) ActionTone.ALERT else ActionTone.NEUTRAL
                "lock" -> if (locked == true) ActionTone.SUCCESS else ActionTone.NEUTRAL
                "ac" -> if (acEnabled == true) ActionTone.SUCCESS else ActionTone.NEUTRAL
                "sentry" -> if (sentryEnabled == true) ActionTone.SUCCESS else ActionTone.NEUTRAL
                "trunk" -> if (trunkState == TrunkState.OPEN) ActionTone.ALERT else ActionTone.NEUTRAL
                "windowOpen", "windowVent" -> if (windowOpen == true) ActionTone.ALERT else ActionTone.NEUTRAL
                "batteryPreheat" -> if (preheatEnabled == true) ActionTone.SUCCESS else ActionTone.NEUTRAL
                else -> ActionTone.NEUTRAL
            }
        }

        private fun resolveActionBackground(
            tone: ActionTone,
            darkTheme: Boolean,
            defaultBg: Int
        ): Int {
            return when (tone) {
                ActionTone.NEUTRAL -> defaultBg
                ActionTone.SUCCESS -> if (darkTheme) R.drawable.widget_action_slot_primary_dark else R.drawable.widget_action_slot_primary_light
                ActionTone.ALERT -> if (darkTheme) R.drawable.widget_action_slot_alert_dark else R.drawable.widget_action_slot_alert_light
            }
        }

        private fun resolveActionIconColor(
            tone: ActionTone,
            themeContext: Context,
            defaultColor: Int
        ): Int {
            return when (tone) {
                ActionTone.NEUTRAL -> defaultColor
                ActionTone.SUCCESS -> ContextCompat.getColor(themeContext, R.color.energy_green)
                ActionTone.ALERT -> ContextCompat.getColor(themeContext, R.color.alert_red)
            }
        }

        private fun isActionBusy(action: String, busyCommand: String?): Boolean {
            if (busyCommand.isNullOrBlank()) return false
            return when (action) {
                "unlock" -> busyCommand == "unlock"
                "lock" -> busyCommand == "lock"
                "sentry" -> busyCommand == "sentryOn" || busyCommand == "sentryOff"
                "ac" -> busyCommand == "acOn" || busyCommand == "acOff" || busyCommand.startsWith("ac")
                "trunk" -> busyCommand == "trunkOpen" || busyCommand == "trunkClose"
                "frunk" -> busyCommand == "frunkOpen"
                "windowOpen", "windowVent", "windowClose" ->
                    busyCommand == "windowOpen" || busyCommand == "windowClose" || busyCommand == "windowVent"
                "batteryPreheat" -> busyCommand == "batteryPreheat" || busyCommand == "batteryPreheatOff"
                "horn" -> busyCommand == "horn"
                "sunshade" -> busyCommand == "sunshadeOpen" || busyCommand == "sunshadeClose"
                else -> false
            }
        }

        private fun setWidgetStatusText(
            context: Context,
            views: RemoteViews,
            presentation: WidgetStatusPresentation?
        ) {
            val text = presentation?.label
            val visible = !text.isNullOrBlank()
            views.setViewVisibility(R.id.widgetStatusContainer, if (visible) View.VISIBLE else View.GONE)
            views.setViewVisibility(R.id.txtWGeneralStatus, if (visible) View.VISIBLE else View.GONE)
            views.setViewVisibility(
                R.id.imgWChargingStatus,
                if (visible && presentation?.showChargingIcon == true) View.VISIBLE else View.GONE
            )
            if (visible) {
                views.setInt(
                    R.id.widgetStatusContainer,
                    "setBackgroundResource",
                    resolveWidgetStatusPillBackground(context)
                )
                views.setTextViewText(R.id.txtWGeneralStatus, text)
                val color = ContextCompat.getColor(widgetThemeContext(context), widgetStatusColorResource(text))
                views.setTextColor(R.id.txtWGeneralStatus, color)
            }
        }

        private fun applyRangePresentation(
            context: Context,
            views: RemoteViews,
            presentation: WidgetRangePresentation
        ) {
            val hybridVisibility = if (presentation.rangeExtender) View.VISIBLE else View.GONE
            val pureVisibility = if (presentation.rangeExtender) View.GONE else View.VISIBLE
            views.setViewVisibility(R.id.widgetPureRange, pureVisibility)
            views.setViewVisibility(R.id.widgetHybridRange, hybridVisibility)
            if (!presentation.rangeExtender) return
            views.setTextViewText(R.id.txtWElectricRange, formatWidgetRangeLabel(presentation.electricRange))
            views.setTextViewText(R.id.txtWFuelRange, formatWidgetRangeLabel(presentation.fuelRange))
            applyHybridRangeTone(
                views = views,
                progress = presentation.electricProgress,
                known = presentation.electricProgressKnown,
                normalId = R.id.progressWElectric,
                warningId = R.id.progressWElectricWarning,
                criticalId = R.id.progressWElectricCritical
            )
            applyHybridRangeTone(
                views = views,
                progress = presentation.fuelProgress,
                known = presentation.fuelProgressKnown,
                normalId = R.id.progressWFuel,
                warningId = R.id.progressWFuelWarning,
                criticalId = R.id.progressWFuelCritical
            )
            val electricColor = hybridRangeColorResource(presentation.electricProgress, presentation.electricProgressKnown)
            val fuelColor = hybridRangeColorResource(presentation.fuelProgress, presentation.fuelProgressKnown)
            val themeContext = widgetThemeContext(context)
            val highContrast = false
            val electricColorValue = ContextCompat.getColor(
                themeContext,
                highContrastRangeColorResource(electricColor, highContrast)
            )
            val fuelColorValue = ContextCompat.getColor(
                themeContext,
                highContrastRangeColorResource(fuelColor, highContrast)
            )
            views.setImageViewResource(R.id.imgWElectricRangeIcon, R.drawable.ic_hybrid_electric)
            views.setImageViewResource(R.id.imgWFuelRangeIcon, R.drawable.ic_hybrid_fuel)
            setImageTint(views, R.id.imgWElectricRangeIcon, electricColorValue)
            setImageTint(views, R.id.imgWFuelRangeIcon, fuelColorValue)
            views.setTextColor(R.id.txtWElectricRange, electricColorValue)
            views.setTextColor(R.id.txtWFuelRange, fuelColorValue)
            views.setContentDescription(
                R.id.widgetHybridRange,
                "纯电续航 ${formatWidgetRangeLabel(presentation.electricRange)}，剩余 " +
                    "${progressLabel(presentation.electricProgress, presentation.electricProgressKnown)}；" +
                    "燃油续航 ${formatWidgetRangeLabel(presentation.fuelRange)}，剩余 " +
                    progressLabel(presentation.fuelProgress, presentation.fuelProgressKnown)
            )
        }

        private fun applyHybridRangeTone(
            views: RemoteViews,
            progress: Int,
            known: Boolean,
            normalId: Int,
            warningId: Int,
            criticalId: Int
        ) {
            val tone = if (known) WidgetPureRangeToneMapper.fromSoc(progress) else WidgetPureRangeTone.NORMAL
            views.setProgressBar(normalId, 100, progress, false)
            views.setProgressBar(warningId, 100, progress, false)
            views.setProgressBar(criticalId, 100, progress, false)
            views.setViewVisibility(normalId, if (tone == WidgetPureRangeTone.NORMAL) View.VISIBLE else View.GONE)
            views.setViewVisibility(warningId, if (tone == WidgetPureRangeTone.WARNING) View.VISIBLE else View.GONE)
            views.setViewVisibility(criticalId, if (tone == WidgetPureRangeTone.CRITICAL) View.VISIBLE else View.GONE)
        }

        private fun hybridRangeColorResource(progress: Int, known: Boolean): Int {
            if (!known) return R.color.widget_on_surface_variant
            return when (WidgetPureRangeToneMapper.fromSoc(progress)) {
            WidgetPureRangeTone.NORMAL -> R.color.widget_range_good
            WidgetPureRangeTone.WARNING -> R.color.widget_range_warning
            WidgetPureRangeTone.CRITICAL -> R.color.widget_range_critical
            }
        }

        private fun progressLabel(progress: Int, known: Boolean): String =
            if (known) "$progress%" else "数据待同步"

        private fun applyPureRangeTone(
            context: Context,
            views: RemoteViews,
            soc: Int?,
            powerType: SessionStore.VehiclePowerType?,
            socText: String? = null
        ) {
            val progress = soc?.coerceIn(0, 100) ?: 0
            val tone = if (powerType == SessionStore.VehiclePowerType.PURE_ELECTRIC && soc != null) {
                WidgetPureRangeToneMapper.fromSoc(soc)
            } else {
                WidgetPureRangeTone.NORMAL
            }
            views.setProgressBar(R.id.progressWCharge, 100, progress, false)
            views.setProgressBar(R.id.progressWChargeWarning, 100, progress, false)
            views.setProgressBar(R.id.progressWChargeCritical, 100, progress, false)
            views.setViewVisibility(
                R.id.progressWCharge,
                if (tone == WidgetPureRangeTone.NORMAL) View.VISIBLE else View.GONE
            )
            views.setViewVisibility(
                R.id.progressWChargeWarning,
                if (tone == WidgetPureRangeTone.WARNING) View.VISIBLE else View.GONE
            )
            views.setViewVisibility(
                R.id.progressWChargeCritical,
                if (tone == WidgetPureRangeTone.CRITICAL) View.VISIBLE else View.GONE
            )
            val colorResource = if (powerType != SessionStore.VehiclePowerType.PURE_ELECTRIC || soc == null) {
                R.color.widget_on_surface
            } else {
                when (tone) {
                    WidgetPureRangeTone.NORMAL -> R.color.widget_range_good
                    WidgetPureRangeTone.WARNING -> R.color.widget_range_warning
                    WidgetPureRangeTone.CRITICAL -> R.color.widget_range_critical
                }
            }
            val themeCtx = widgetThemeContext(context)
            val onSurface = ContextCompat.getColor(themeCtx, R.color.widget_on_surface)
            val onSurfaceVariant = ContextCompat.getColor(themeCtx, R.color.widget_on_surface_variant)
            val color = ContextCompat.getColor(
                themeCtx,
                highContrastRangeColorResource(
                    colorResource,
                    false
                )
            )
            val unitColor = ContextCompat.getColor(
                themeCtx,
                if (isTransparentMicrocrystal(context)) R.color.widget_on_surface_high_contrast
                else R.color.widget_on_surface_variant
            )
            // 与主界面严格对齐：公里数大字为沉稳白/炭黑；层峦叠嶂透明微晶下单位提亮为高对比度纯白/纯黑，其余保持次级文字灰
            views.setTextColor(R.id.txtWRange, onSurface)
            views.setTextColor(R.id.txtWRangeUnit, unitColor)
            val cleanSoc = (socText?.takeIf { it.isNotBlank() } ?: if (soc != null) "$progress%" else "")
                .removePrefix("·")
                .trim()
            val formattedSoc = if (cleanSoc.isNotBlank()) "· $cleanSoc" else ""
            views.setTextViewText(R.id.txtWPureSoc, formattedSoc)
            views.setTextColor(R.id.txtWPureSoc, color)
        }

        private fun highContrastRangeColorResource(colorResource: Int, enabled: Boolean): Int {
            if (!enabled) return colorResource
            return when (colorResource) {
                R.color.widget_range_good -> R.color.widget_range_good_high_contrast
                R.color.widget_range_warning -> R.color.widget_range_warning_high_contrast
                R.color.widget_range_critical -> R.color.widget_range_critical_high_contrast
                R.color.widget_fuel_range -> R.color.widget_fuel_range_high_contrast
                R.color.widget_on_surface,
                R.color.widget_on_surface_variant -> R.color.widget_on_surface_high_contrast
                else -> colorResource
            }
        }

        internal fun widgetStatusPillBackgroundResource(
            darkTheme: Boolean,
            opacity: Int = SessionStore.WIDGET_OPACITY_OPAQUE,
            bgStyle: Int = SessionStore.WIDGET_BG_STYLE_LANDSCAPE,
            effectiveThemeId: String = VehicleThemePolicy.ORIGINAL_THEME_ID,
            hasThemeBackground: Boolean = false
        ): Int {
            if (hasThemeBackground) {
                return when (effectiveThemeId) {
                    "7" -> R.drawable.widget_status_pill_snow
                    "5" -> R.drawable.widget_status_pill_stone
                    "8" -> R.drawable.widget_status_pill_sky
                    else -> if (darkTheme) R.drawable.widget_status_pill_dark else R.drawable.widget_status_pill_light
                }
            }
            if (bgStyle == SessionStore.WIDGET_BG_STYLE_LANDSCAPE) {
                return if (darkTheme) R.drawable.widget_status_pill_dark else R.drawable.widget_status_pill_light
            }
            return when {
                darkTheme && opacity == 25 -> R.drawable.widget_status_pill_25_dark
                darkTheme && opacity == 50 -> R.drawable.widget_status_pill_50_dark
                darkTheme && opacity == 75 -> R.drawable.widget_status_pill_75_dark
                darkTheme -> R.drawable.widget_status_pill_dark
                opacity == 25 -> R.drawable.widget_status_pill_25_light
                opacity == 50 -> R.drawable.widget_status_pill_50_light
                opacity == 75 -> R.drawable.widget_status_pill_75_light
                else -> R.drawable.widget_status_pill_light
            }
        }

        internal fun resolveWidgetStatusPillBackground(
            context: Context,
            darkTheme: Boolean = widgetEffectiveDarkTheme(context)
        ): Int {
            val store = SessionStore(context)
            val (effectiveThemeId, hasThemeBackground) = resolveActiveThemeBackgroundState(context, store)
            return widgetStatusPillBackgroundResource(
                darkTheme = darkTheme,
                opacity = store.loadWidgetOpacity(),
                bgStyle = store.loadWidgetBackgroundStyle(),
                effectiveThemeId = effectiveThemeId,
                hasThemeBackground = hasThemeBackground
            )
        }

        private fun resolveActiveThemeBackgroundState(
            context: Context,
            store: SessionStore = SessionStore(context)
        ): Pair<String, Boolean> {
            val vin = store.load().selectedVin
            val activeThemeId = ThemeManager.getActiveThemeId(context, vin)
            val is3dSupported = ThemeManager.isVehicle3DSupported(context, vin)
            val effectiveThemeId = VehicleThemePolicy.activeThemeId(is3dSupported, activeThemeId)
            val hasThemeBackground = when (VehicleThemePolicy.background(is3dSupported, activeThemeId)) {
                VehicleThemePolicy.Background.ORIGINAL -> false
                VehicleThemePolicy.Background.BUILT_IN_SNOW -> true
                VehicleThemePolicy.Background.DOWNLOADED -> {
                    val file4x2 = ThemeManager.getWidget4x2BgFile(context, effectiveThemeId)
                    val file3d = ThemeManager.get3dBgFile(context, effectiveThemeId)
                    (file4x2 != null && file4x2.exists() && file4x2.length() > 0L) ||
                        (file3d != null && file3d.exists() && file3d.length() > 0L)
                }
            }
            return effectiveThemeId to hasThemeBackground
        }

        internal fun widgetStatusColorResource(text: String?): Int = when {
            text?.startsWith("剩余") == true -> R.color.energy_green
            text?.startsWith("行驶中") == true -> R.color.driving_cyan
            text == "充电中" || text == "充电完成" || text == "预约充电等待" || text?.endsWith("开始充电") == true -> R.color.energy_green
            text == "车窗未关闭" -> R.color.alert_red
            else -> R.color.widget_on_surface_variant
        }


        internal fun formatVehicleModel(carType: String): String {
            val model = carType.trim()
            return when {
                model.isBlank() || model.equals("Lafa5", ignoreCase = true) || model.equals("Lafa 5", ignoreCase = true) || model.equals("B05", ignoreCase = true) -> "零跑"
                model.startsWith("零跑") -> model
                else -> "零跑 $model"
            }
        }

        /** 车辆昵称优先，未设置昵称时回退到车型名。 */
        internal fun widgetTitle(
            config: SessionStore.VehicleConfig,
            appearance: VehicleAppearance,
            sessionNickname: String = "",
            vehicleNickname: String = ""
        ): String {
            val candidate = config.nickname.trim().ifEmpty {
                sessionNickname.trim().ifEmpty {
                    vehicleNickname.trim()
                }
            }
            if (candidate.isNotEmpty() && !candidate.equals("Lafa5", ignoreCase = true) && !candidate.equals("Lafa 5", ignoreCase = true) && !candidate.equals("B05", ignoreCase = true)) {
                return candidate
            }
            return formatVehicleModel(appearance.model)
        }

        /**
         * Appearance configuration is display-only. The reported carType remains
         * the source for range parsing, snapshots, status text, refresh, and commands.
         */
        internal fun resolveWidgetAppearance(
            config: SessionStore.VehicleConfig,
            reportedCarType: String
        ): VehicleAppearance {
            val displayModel = VehicleStatusMapper.resolveDisplayModel(config.model, reportedCarType)
            return VehicleAppearanceCatalog.resolveAppearance(displayModel, config.color)
        }

        internal fun scaleBitmapForWidget(
            bitmap: android.graphics.Bitmap,
            targetWidth: Int = 680,
            scaleRatio: Float = 0.82f
        ): android.graphics.Bitmap {
            val canvasW = targetWidth
            val canvasH = (bitmap.height * (targetWidth.toFloat() / bitmap.width)).toInt().coerceAtLeast(1)

            val carW = (canvasW * scaleRatio).toInt().coerceAtLeast(1)
            val carH = (canvasH * scaleRatio).toInt().coerceAtLeast(1)

            val scaledCar = android.graphics.Bitmap.createScaledBitmap(bitmap, carW, carH, true)
            val outBitmap = android.graphics.Bitmap.createBitmap(canvasW, canvasH, android.graphics.Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(outBitmap)
            val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG or android.graphics.Paint.FILTER_BITMAP_FLAG).apply {
                isDither = true
            }
            val left = (canvasW - carW) / 2f
            val top = (canvasH - carH) / 2f
            canvas.drawBitmap(scaledCar, left, top, paint)
            if (scaledCar != bitmap) {
                scaledCar.recycle()
            }
            return outBitmap
        }

        private fun setVehicleImage(
            views: RemoteViews,
            appearance: VehicleAppearance,
            vin: String = "",
            context: Context? = null
        ) {
            val remoteBitmap = if (vin.isNotBlank() && context != null) {
                VehicleImageCache.loadWidgetBitmap(context, vin)
            } else {
                null
            }
            if (remoteBitmap != null) {
                val scaledBitmap = scaleBitmapForWidget(remoteBitmap, 680, 0.82f)
                views.setImageViewBitmap(R.id.imgWCar, scaledBitmap)
                views.setViewVisibility(R.id.imgWCar, View.VISIBLE)
            } else {
                views.setImageViewBitmap(R.id.imgWCar, null)
                views.setViewVisibility(R.id.imgWCar, View.INVISIBLE)
            }
        }

        internal fun openAppPendingIntent(context: Context): PendingIntent {
            val intent = Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            return PendingIntent.getActivity(
                context,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        const val EXTRA_OPEN_SCHEDULED_AC = "extra_open_scheduled_ac"

        internal fun openScheduledAcPendingIntent(context: Context): PendingIntent {
            val intent = Intent(context, MainActivity::class.java).apply {
                action = Intent.ACTION_VIEW
                putExtra(EXTRA_OPEN_SCHEDULED_AC, true)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            return PendingIntent.getActivity(
                context,
                171,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        internal fun click(context: Context, command: String): PendingIntent {
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val intent = Intent(context, ControlWidget::class.java).apply {
                action = ACTION_WIDGET_COMMAND
                putExtra(ControlService.EXTRA_COMMAND, command)
            }
            return PendingIntent.getBroadcast(context, command.hashCode(), intent, flags)
        }

        internal fun widgetUsesDarkAppearance(context: Context): Boolean {
            val systemDark = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
                Configuration.UI_MODE_NIGHT_YES
            return SessionStore(context).loadAppearanceMode().resolvesToDark(systemDark)
        }

        internal fun widgetEffectiveDarkTheme(context: Context, activeThemeId: String = ""): Boolean {
            val store = SessionStore(context)
            val vin = store.load().selectedVin
            val resolvedThemeId = if (activeThemeId.isNotBlank()) activeThemeId else {
                ThemeManager.getActiveThemeId(context, vin)
            }
            return when (ThemeManager.getThemeTone(resolvedThemeId, context, vin)) {
                ThemeManager.ThemeTone.LIGHT -> false // 高亮雪景等主题，强制浅底深色字
                ThemeManager.ThemeTone.DARK -> true   // 暮色石筑等主题，强制深底纯白字
                ThemeManager.ThemeTone.AUTO -> widgetUsesDarkAppearance(context)
            }
        }

        internal fun widgetThemeContext(context: Context): Context {
            val darkTheme = widgetEffectiveDarkTheme(context)
            val configuration = Configuration(context.resources.configuration).apply {
                uiMode = uiMode and Configuration.UI_MODE_NIGHT_MASK.inv() or
                    if (darkTheme) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
            }
            return context.createConfigurationContext(configuration)
        }

        internal fun widgetActionBackgroundResource(opacity: Int, darkTheme: Boolean): Int = when {
            darkTheme && opacity == 25 -> R.drawable.widget_action_background_25_dark
            darkTheme && opacity == 50 -> R.drawable.widget_action_background_50_dark
            darkTheme && opacity == 75 -> R.drawable.widget_action_background_75_dark
            darkTheme -> R.drawable.widget_action_background_dark
            opacity == 25 -> R.drawable.widget_action_background_25_light
            opacity == 50 -> R.drawable.widget_action_background_50_light
            opacity == 75 -> R.drawable.widget_action_background_75_light
            else -> R.drawable.widget_action_background_light
        }

        internal fun widgetActionBackgroundResource(darkTheme: Boolean): Int =
            widgetActionBackgroundResource(100, darkTheme)

        internal fun resolveWidgetActionBackground(context: Context, darkTheme: Boolean = widgetEffectiveDarkTheme(context)): Int {
            val opacity = SessionStore(context).loadWidgetOpacity()
            return widgetActionBackgroundResource(opacity, darkTheme)
        }

        internal fun resolveWidgetActionBackground(context: Context, opacity: Int, darkTheme: Boolean = widgetEffectiveDarkTheme(context)): Int =
            widgetActionBackgroundResource(opacity, darkTheme)

        internal fun widgetBackgroundResource(opacity: Int, darkTheme: Boolean): Int = when {
            darkTheme && opacity == 75 -> R.drawable.widget_card_background_75_dark
            darkTheme && opacity == 50 -> R.drawable.widget_card_background_50_dark
            darkTheme && opacity == 25 -> R.drawable.widget_card_background_25_dark
            darkTheme -> R.drawable.widget_card_background_dark
            opacity == 75 -> R.drawable.widget_card_background_75_light
            opacity == 50 -> R.drawable.widget_card_background_50_light
            opacity == 25 -> R.drawable.widget_card_background_25_light
            else -> R.drawable.widget_card_background_light
        }

        internal fun resolveWidgetCardBackground(context: Context, darkTheme: Boolean = widgetEffectiveDarkTheme(context)): Int {
            val store = SessionStore(context)
            val bgStyle = store.loadWidgetBackgroundStyle()
            if (bgStyle == SessionStore.WIDGET_BG_STYLE_LANDSCAPE) {
                return if (darkTheme) R.drawable.widget_card_background_landscape_dark
                else R.drawable.widget_card_background_landscape_light
            }
            // 经典微晶风格 (SessionStore.WIDGET_BG_STYLE_MICROCRYSTAL)
            val opacity = store.loadWidgetOpacity()
            return widgetBackgroundResource(opacity, darkTheme)
        }

        internal fun resolveWidgetCardBackground(context: Context, opacity: Int, darkTheme: Boolean = widgetEffectiveDarkTheme(context)): Int {
            val bgStyle = SessionStore(context).loadWidgetBackgroundStyle()
            if (bgStyle == SessionStore.WIDGET_BG_STYLE_LANDSCAPE) {
                return if (darkTheme) R.drawable.widget_card_background_landscape_dark
                else R.drawable.widget_card_background_landscape_light
            }
            return widgetBackgroundResource(opacity, darkTheme)
        }

        /** Uses the standard RemoteViews tint operation where supported, with a legacy fallback. */
        internal fun setImageTint(views: RemoteViews, viewId: Int, color: Int) {
            views.setInt(viewId, "setColorFilter", color)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                views.setColorStateList(viewId, "setImageTintList", ColorStateList.valueOf(color))
            }
        }

        private fun applyWidgetBackground(context: Context, views: RemoteViews, darkTheme: Boolean) {
            val store = SessionStore(context)
            val session = store.load()
            val vin = session.selectedVin
            val activeThemeId = ThemeManager.getActiveThemeId(context, vin)
            val is3dSupported = ThemeManager.isVehicle3DSupported(context, vin)
            val themeBgBitmap = if (VehicleThemePolicy.background(is3dSupported, activeThemeId) != VehicleThemePolicy.Background.ORIGINAL) {
                ThemeManager.loadWidgetBgBitmap(context, activeThemeId, is4x2 = true, darkTheme = darkTheme, vin = vin)
            } else null

            if (themeBgBitmap != null) {
                views.setImageViewBitmap(R.id.widgetBackgroundImg, themeBgBitmap)
            } else {
                val bgRes = resolveWidgetCardBackground(context, darkTheme)
                views.setImageViewResource(R.id.widgetBackgroundImg, bgRes)
            }
            views.setInt(R.id.widgetRoot, "setBackgroundResource", 0)
        }

        internal fun isOriginalThemeTransparentMicrocrystal(
            hasThemeBackground: Boolean,
            bgStyle: Int,
            opacity: Int
        ): Boolean = !hasThemeBackground &&
            bgStyle == SessionStore.WIDGET_BG_STYLE_MICROCRYSTAL &&
            opacity < SessionStore.WIDGET_OPACITY_OPAQUE

        internal fun secondaryTextColorResource(
            hasThemeBackground: Boolean,
            bgStyle: Int,
            opacity: Int
        ): Int = if (isOriginalThemeTransparentMicrocrystal(hasThemeBackground, bgStyle, opacity)) {
            R.color.widget_on_surface_high_contrast
        } else {
            R.color.widget_on_surface_variant
        }

        internal fun isTransparentMicrocrystal(context: Context): Boolean {
            val store = SessionStore(context)
            val (_, hasThemeBackground) = resolveActiveThemeBackgroundState(context, store)
            return isOriginalThemeTransparentMicrocrystal(
                hasThemeBackground = hasThemeBackground,
                bgStyle = store.loadWidgetBackgroundStyle(),
                opacity = store.loadWidgetOpacity()
            )
        }

        private fun applyStaticAppearance(context: Context, views: RemoteViews) {
            val onSurface = ContextCompat.getColor(context, R.color.widget_on_surface)
            val onSurfaceVariant = ContextCompat.getColor(context, R.color.widget_on_surface_variant)
            val actionIcon = ContextCompat.getColor(context, R.color.widget_action_icon)
            val darkTheme = widgetEffectiveDarkTheme(context)
            val secondaryText = ContextCompat.getColor(
                context,
                if (isTransparentMicrocrystal(context)) R.color.widget_on_surface_high_contrast
                else R.color.widget_on_surface_variant
            )
            views.setTextColor(R.id.txtWTitle, onSurface)
            views.setTextColor(R.id.txtWUpdated, secondaryText)
            views.setTextColor(R.id.txtWRange, onSurface)
            views.setTextColor(R.id.txtWRangeUnit, secondaryText)
            views.setTextColor(R.id.txtWPureSoc, onSurface)
            views.setTextColor(R.id.txtWGeneralStatus, onSurfaceVariant)
            views.setInt(
                R.id.widgetStatusContainer,
                "setBackgroundResource",
                resolveWidgetStatusPillBackground(context, darkTheme)
            )
            val slotIds = listOf(R.id.slotW1, R.id.slotW2, R.id.slotW3, R.id.slotW4, R.id.slotW5)
            val btnBgIds = listOf(R.id.btnBgSlot1, R.id.btnBgSlot2, R.id.btnBgSlot3, R.id.btnBgSlot4, R.id.btnBgSlot5)
            val imgIds = listOf(R.id.imgWSlot1, R.id.imgWSlot2, R.id.imgWSlot3, R.id.imgWSlot4, R.id.imgWSlot5)
            imgIds.forEach { id ->
                setImageTint(views, id, actionIcon)
            }
            // Use the widget's resolved appearance, including the user's explicit
            // light/dark preference, instead of the device configuration alone.
            val actionBackground = resolveWidgetActionBackground(context, darkTheme)
            btnBgIds.forEach { id ->
                views.setInt(id, "setBackgroundResource", actionBackground)
            }
            applyProgressAppearance(context, views, false)
        }

        private fun applyProgressAppearance(context: Context, views: RemoteViews, highContrast: Boolean) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
            val track = ColorStateList.valueOf(
                ContextCompat.getColor(
                    context,
                    if (highContrast) R.color.widget_range_track_high_contrast else R.color.widget_range_track
                )
            )
            val tones = listOf(
                (if (highContrast) R.color.widget_range_good_high_contrast else R.color.widget_range_good) to
                    listOf(R.id.progressWCharge, R.id.progressWElectric, R.id.progressWFuel),
                (if (highContrast) R.color.widget_range_warning_high_contrast else R.color.widget_range_warning) to listOf(
                    R.id.progressWChargeWarning,
                    R.id.progressWElectricWarning,
                    R.id.progressWFuelWarning
                ),
                (if (highContrast) R.color.widget_range_critical_high_contrast else R.color.widget_range_critical) to listOf(
                    R.id.progressWChargeCritical,
                    R.id.progressWElectricCritical,
                    R.id.progressWFuelCritical
                )
            )
            tones.forEach { (colorResource, viewIds) ->
                val tint = ColorStateList.valueOf(ContextCompat.getColor(context, colorResource))
                viewIds.forEach { id ->
                    views.setColorStateList(id, "setProgressTintList", tint)
                    views.setColorStateList(id, "setProgressBackgroundTintList", track)
                }
            }
        }

        internal fun hasInstances(context: Context): Boolean {
            val manager = AppWidgetManager.getInstance(context.applicationContext)
            return manager.getAppWidgetIds(
                ComponentName(context.applicationContext, ControlWidget::class.java)
            ).isNotEmpty()
        }


        private const val PERIODIC_WORK_NAME = "widget_status_periodic_sync"
        private const val RAPID_WORK_NAME = "widget_status_rapid_sync"
        private const val COMMAND_SYNC_WORK_NAME = "widget_command_sync"
        private const val POST_PARK_LOCK_SYNC_WORK_NAME = "widget_post_park_lock_sync"
        private const val DRIVING_SYNC_INTERVAL_SECONDS = 10L
    }

    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        schedulePeriodicSync(context)
        enqueueSync(context)
    }

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_WIDGET_COMMAND -> {
                val command = intent.getStringExtra(ControlService.EXTRA_COMMAND)
                if (!command.isNullOrBlank()) {
                    SessionStore(context).setWidgetBusyCommand(command)
                    refreshData(context)
                    val serviceIntent = Intent(context, ControlService::class.java).apply {
                        putExtra(ControlService.EXTRA_COMMAND, command)
                    }
                    try {
                        androidx.core.content.ContextCompat.startForegroundService(context, serviceIntent)
                    } catch (e: Exception) {
                        android.util.Log.e("ControlWidget", "Failed to start ControlService: ${e.message}")
                    }
                }
                return
            }
            Intent.ACTION_CONFIGURATION_CHANGED -> {
                refreshAppearance(context)
                return
            }
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                // Existing launcher instances may retain the old RemoteViews after an APK upgrade.
                // Rebind both providers with full updateAppWidget so updated layout margins/resources apply immediately.
                refreshAppearance(context)
                enqueueSync(context)
                return
            }
        }
        super.onReceive(context, intent)
    }

    override fun onDisabled(context: Context) {
        if (!CompactControlWidget.hasInstances(context)) {
            WorkManager.getInstance(context.applicationContext).cancelUniqueWork(RAPID_WORK_NAME)
            cancelPostParkLockCheck(context)
            cancelPeriodicSync(context)
        }
        super.onDisabled(context)
    }

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        if (SessionStore(context).isWidgetSyncSuppressed()) return
        schedulePeriodicSync(context)
        val views = baseViews(context.applicationContext)
        appWidgetManager.updateAppWidget(appWidgetIds, views)
        enqueueSync(context)
    }
}

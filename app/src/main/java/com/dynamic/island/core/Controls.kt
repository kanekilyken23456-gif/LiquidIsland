package com.dynamic.island.core

import com.dynamic.island.service.CallMonitor
import com.dynamic.island.data.LauncherVisibility

import android.app.ActivityOptions
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Build
import android.provider.Settings
import android.telecom.TelecomManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.os.SystemClock
import android.view.KeyEvent

/** Команды, которые капсула отдаёт системе: плеер, таймер, фонарик, громкость. */
object Controls {
    @Volatile
    var mediaController: MediaController? = null

    // Подставляет IslandService, пока он запущен
    var torchOn: () -> Unit = {}
    var torchOff: () -> Unit = {}
    var torchLevel: (Int) -> Unit = {}

    fun expand(id: String) {
        IslandBus.focus.value = id
        IslandBus.expanded.value = true
    }

    fun collapse() {
        IslandBus.expanded.value = false
        IslandBus.focus.value = null
    }

    // Плеер

    /** Своя кнопка плеера — «Нравится» или «Не нравится». */
    fun playerAction(action: String) {
        mediaController?.transportControls?.sendCustomAction(action, null)
    }

    fun playPause(pkg: String? = null) {
        val controller = mediaController?.takeIf { pkg == null || it.packageName == pkg } ?: return
        runCatching {
            val state = controller.playbackState?.state
            val pause = state == PlaybackState.STATE_PLAYING || state == PlaybackState.STATE_BUFFERING
            val action = if (pause) PlaybackState.ACTION_PAUSE else PlaybackState.ACTION_PLAY
            val key = if (pause) KeyEvent.KEYCODE_MEDIA_PAUSE else KeyEvent.KEYCODE_MEDIA_PLAY
            controller.transportOrKey(action, key) { if (pause) pause() else play() }
        }
    }

    fun next(pkg: String? = null) = track(pkg, PlaybackState.ACTION_SKIP_TO_NEXT, KeyEvent.KEYCODE_MEDIA_NEXT) { skipToNext() }

    fun prev(pkg: String? = null) = track(pkg, PlaybackState.ACTION_SKIP_TO_PREVIOUS, KeyEvent.KEYCODE_MEDIA_PREVIOUS) { skipToPrevious() }

    private fun track(pkg: String?, action: Long, key: Int, command: MediaController.TransportControls.() -> Unit) {
        val controller = mediaController?.takeIf { pkg == null || it.packageName == pkg } ?: return
        runCatching { controller.transportOrKey(action, key, command) }
    }

    private fun MediaController.transportOrKey(action: Long, key: Int, command: MediaController.TransportControls.() -> Unit) {
        val actions = playbackState?.actions ?: 0L
        if (actions and action != 0L) {
            transportControls.command()
        } else if (dispatchMediaButtonEvent(KeyEvent(KeyEvent.ACTION_DOWN, key))) {
            dispatchMediaButtonEvent(KeyEvent(KeyEvent.ACTION_UP, key))
        } else {
            // Some players implement transport commands without advertising action flags.
            transportControls.command()
        }
    }

    fun seekTo(ms: Long) {
        mediaController?.transportControls?.seekTo(ms)
    }

    // Таймер

    fun startTimer(minutes: Int) {
        val total = minutes.coerceIn(1, 99) * 60_000L
        IslandBus.timer.value = TimerState(total, SystemClock.elapsedRealtime() + total)
    }

    fun startTimerSeconds(seconds: Int) {
        val total = seconds * 1000L
        IslandBus.timer.value = TimerState(total, SystemClock.elapsedRealtime() + total)
    }

    fun pauseTimer() {
        val t = IslandBus.timer.value ?: return
        if (t.pausedLeft == null && !t.ringing) {
            IslandBus.timer.value = t.copy(pausedLeft = t.left(SystemClock.elapsedRealtime()))
        }
    }

    fun resumeTimer() {
        val t = IslandBus.timer.value ?: return
        val left = t.pausedLeft ?: return
        if (!t.ringing) IslandBus.timer.value = t.copy(endAt = SystemClock.elapsedRealtime() + left, pausedLeft = null)
    }

    fun cancelTimer() {
        IslandBus.timer.value = null
        if (IslandBus.focus.value == "timer") collapse()
    }

    // Секундомер

    fun startStopwatch() {
        IslandBus.stopwatch.value = StopwatchState(SystemClock.elapsedRealtime(), 0)
    }

    fun toggleStopwatch() {
        val w = IslandBus.stopwatch.value ?: return
        val now = SystemClock.elapsedRealtime()
        IslandBus.stopwatch.value =
            if (w.running) StopwatchState(null, w.elapsed(now)) else StopwatchState(now, w.accumulated)
    }

    fun stopStopwatch() {
        IslandBus.stopwatch.value = null
        if (IslandBus.focus.value == "stopwatch") collapse()
    }

    // Прочее

    fun openApp(context: Context, pkg: String) {
        val intent = if (pkg == context.packageName) LauncherVisibility.settingsIntent(context)
            else context.packageManager.getLaunchIntentForPackage(pkg) ?: return
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        runCatching { context.startActivity(intent) }
        collapse()
    }

    /** Нажать кнопку из уведомления (ответить, отклонить, открыть). */
    fun send(context: Context, intent: PendingIntent?): Boolean {
        intent ?: return false
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val options = ActivityOptions.makeBasic()
                    .setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
                intent.send(context, 0, null, null, null, null, options.toBundle())
            } else {
                intent.send()
            }
        }.isSuccess
    }

    /** Отправить ответ через кнопку «Ответить» из уведомления — так же, как это делает шторка. */
    fun sendReply(context: Context, action: MsgAction, text: String): Boolean {
        val clean = text.trim()
        if (clean.isEmpty() || action.inputs.isEmpty()) return false
        return runCatching {
            val inputs = action.inputs.toTypedArray()
            val results = android.os.Bundle()
            inputs.forEach { results.putCharSequence(it.resultKey, clean) }
            val fill = Intent()
            android.app.RemoteInput.addResultsToIntent(inputs, fill, results)
            action.intent.send(context, 0, fill)
        }.isSuccess
    }

    // Звонки: сначала кнопка из уведомления звонилки, иначе системный сервис звонков

    @Suppress("DEPRECATION", "MissingPermission")
    fun answerCall(context: Context, call: CallInfo) {
        if (call.key == TEST_CALL) {
            IslandBus.calls.value = IslandBus.calls.value + (TEST_CALL to call.copy(incoming = false, base = System.currentTimeMillis()))
            return
        }
        if (send(context, call.answer)) return
        // A VoIP notification must never answer an unrelated cellular call.
        if (call.key != CallMonitor.KEY && call.pkg != runCatching { context.getSystemService(TelecomManager::class.java)?.defaultDialerPackage }.getOrNull()) {
            if (!send(context, call.open)) openApp(context, call.pkg)
            return
        }
        val ok = runCatching { context.getSystemService(TelecomManager::class.java)!!.acceptRingingCall() }.isSuccess
        if (!ok) showCallScreen(context, call)
    }

    @Suppress("DEPRECATION", "MissingPermission")
    fun endCall(context: Context, call: CallInfo) {
        if (call.key == TEST_CALL) {
            IslandBus.calls.value = IslandBus.calls.value - TEST_CALL
            collapse()
            return
        }
        if (send(context, if (call.incoming) call.decline else call.hangUp)) return
        if (call.key != CallMonitor.KEY && call.pkg != runCatching { context.getSystemService(TelecomManager::class.java)?.defaultDialerPackage }.getOrNull()) {
            if (!send(context, call.open)) openApp(context, call.pkg)
            return
        }
        val ok = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            runCatching { context.getSystemService(TelecomManager::class.java)!!.endCall() }.getOrDefault(false)
        if (!ok) showCallScreen(context, call)
    }

    /**
     * Ответить или сбросить из острова не вышло — скорее всего, не дали разрешение «Звонки». Тогда открываем
     * экран звонка телефона: там кнопки работают всегда. Нет и его — звонилку.
     */
    @Suppress("MissingPermission")
    private fun showCallScreen(context: Context, call: CallInfo) {
        val telecom = context.getSystemService(TelecomManager::class.java)
        if (telecom != null && runCatching { telecom.showInCallScreen(false) }.isSuccess) return
        if (send(context, call.open)) return
        val dialer = runCatching { telecom?.defaultDialerPackage }.getOrNull()?.takeIf { it.isNotEmpty() } ?: call.pkg
        if (dialer.isNotEmpty()) openApp(context, dialer)
    }

    /** Смахнули входящий звонок вверх — он уходит из острова (звонок продолжается, ответить можно в звонилке). */
    fun hideIncomingCall() {
        IslandBus.callHidden.value = true
    }

    /** Скриншот без острова — остров на миг прячется, снимок делает Android (9+) */
    fun screenshot() {
        IslandBus.commands.tryEmit(ServiceCommand.SCREENSHOT)
    }

    /** Only a configured, explicit island gesture requests scrolling in the current app. */
    fun scrollToTop() {
        IslandBus.commands.tryEmit(ServiceCommand.SCROLL_TOP)
    }

    fun lockScreen() {
        IslandBus.commands.tryEmit(ServiceCommand.LOCK)
    }

    /** Выключить службу острова, например на время банковского приложения. Включить её снова можно только в настройках */
    fun turnOffIsland() {
        IslandBus.commands.tryEmit(ServiceCommand.TURN_OFF)
    }

    /** Принудительно пересобрать окна острова (если служба ещё жива). */
    fun restoreIsland() {
        IslandBus.commands.tryEmit(ServiceCommand.RESTORE)
    }

    /**
     * Кнопка «Режим звука»: звонок → вибрация → без звука → звонок. «Без звука» Android разрешает только
     * с доступом к «Не беспокоить» — без него кнопка переключает звонок и вибрацию и открывает этот доступ.
     */
    fun cycleRinger(context: Context) {
        val audio = context.getSystemService(AudioManager::class.java) ?: return
        val next = when (audio.ringerMode) {
            AudioManager.RINGER_MODE_NORMAL -> AudioManager.RINGER_MODE_VIBRATE
            AudioManager.RINGER_MODE_VIBRATE -> AudioManager.RINGER_MODE_SILENT
            else -> AudioManager.RINGER_MODE_NORMAL
        }
        val ok = runCatching { audio.ringerMode = next }.isSuccess
        if (!ok) {
            runCatching { audio.ringerMode = AudioManager.RINGER_MODE_NORMAL }
            openPolicyAccess(context)
        }
        IslandBus.ringer.value = audio.ringerMode
    }

    /** Кнопка «Не беспокоить»: включить или выключить. Без доступа открывает экран, где его дают. */
    fun toggleDnd(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        if (!nm.isNotificationPolicyAccessGranted) {
            openPolicyAccess(context)
            return
        }
        val on = nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL
        runCatching {
            nm.setInterruptionFilter(if (on) NotificationManager.INTERRUPTION_FILTER_ALL else NotificationManager.INTERRUPTION_FILTER_PRIORITY)
        }
        IslandBus.dnd.value = nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL
    }

    private fun openPolicyAccess(context: Context) {
        collapse()
        runCatching {
            context.startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    fun openCamera(context: Context) {
        runCatching {
            context.startActivity(Intent(android.provider.MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    @Suppress("MissingPermission")
    fun openCall(context: Context, call: CallInfo) {
        if (call.key == TEST_CALL) return
        if (send(context, call.open)) return
        val telecom = context.getSystemService(TelecomManager::class.java)
        if (call.key != CallMonitor.KEY && call.pkg != runCatching { telecom?.defaultDialerPackage }.getOrNull()) {
            if (call.pkg.isNotEmpty()) openApp(context, call.pkg)
            return
        }
        if (runCatching { telecom?.showInCallScreen(false) }.isSuccess && telecom != null) return
        if (call.pkg.isNotEmpty()) openApp(context, call.pkg)
    }

    /**
     * Пробный звонок из приложения: кнопки работают, через 20 секунд он пропадает сам.
     * [incoming] = false — уже идущий разговор: время растёт, есть «Положить трубку».
     */
    fun showTestCall(incoming: Boolean = true) {
        val now = System.currentTimeMillis()
        IslandBus.calls.value = IslandBus.calls.value +
            (TEST_CALL to CallInfo(TEST_CALL, "", tr("Анна", "Anna"), null, incoming, now, now, null, null, null, null))
        IslandBus.scope.launch {
            delay(20_000)
            IslandBus.calls.value = IslandBus.calls.value - TEST_CALL
        }
    }

    const val TEST_CALL = "test-call"

    /**
     * Пробная живая активность ([kind]: навигатор, такси или доставка): широкая плашка, потом капсула;
     * через 10 секунд пропадает сама, даже если выйти из приложения.
     */
    fun showTestLive(context: Context, kind: LiveKind = LiveKind.NAV) {
        val now = System.currentTimeMillis()
        val icon = com.dynamic.island.service.NotificationParser.icon(context, context.packageName)
        val live = when (kind) {
            LiveKind.NAV -> LiveInfo(
                key = TEST_LIVE, pkg = context.packageName, kind = kind,
                title = tr("300 м", "300 m"), text = tr("Поверните направо на Тверскую улицу", "Turn right onto Main Street"), sub = "",
                icon = icon, art = null, postTime = now, open = null,
                distance = tr("300 м", "300 m"), eta = tr("Прибытие в 18:42 · 12 мин · 4,2 км", "Arrive 18:42 · 12 min · 4.2 km"), turn = Turn.RIGHT,
                expiresAt = now + TEST_LIVE_MS,
            )
            LiveKind.RIDE -> LiveInfo(
                key = TEST_LIVE, pkg = context.packageName, kind = kind,
                title = tr("Такси · 3 мин", "Taxi · 3 min"), text = tr("Водитель подъедет через 3 минуты", "Your driver arrives in 3 minutes"),
                sub = "Toyota Camry · A 123 BC",
                icon = icon, art = null, postTime = now, open = null,
                eta = tr("Прибытие через 3 мин", "Arriving in 3 min"),
                expiresAt = now + TEST_LIVE_MS,
            )
            LiveKind.DELIVERY -> LiveInfo(
                key = TEST_LIVE, pkg = context.packageName, kind = kind,
                title = tr("Курьер · 12 мин", "Courier · 12 min"), text = tr("Курьер несёт ваш заказ", "Your courier is on the way"),
                sub = tr("Заказ №1042", "Order #1042"),
                icon = icon, art = null, postTime = now, open = null,
                eta = tr("Прибытие в 18:42", "Arriving 18:42"),
                expiresAt = now + TEST_LIVE_MS,
            )
        }
        IslandBus.live.value = IslandBus.live.value + (TEST_LIVE to live)
        IslandBus.post(com.dynamic.island.service.LiveParser.banner(context, live))
        IslandBus.scope.launch {
            delay(TEST_LIVE_MS)
            if (IslandBus.live.value[TEST_LIVE] === live) IslandBus.live.value = IslandBus.live.value - TEST_LIVE
        }
    }

    private const val TEST_LIVE_MS = 10_000L
    const val TEST_LIVE = "test-live"

    /** Куда выводится звук: системная панель громкости с выбором устройства. */
    fun openOutput(context: Context) {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Intent(Settings.Panel.ACTION_VOLUME)
        } else {
            Intent(Settings.ACTION_SOUND_SETTINGS)
        }
        runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        collapse()
    }

}

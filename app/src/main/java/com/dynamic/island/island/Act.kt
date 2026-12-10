package com.dynamic.island.island

import com.dynamic.island.core.AlarmInfo
import com.dynamic.island.core.InboxItem
import com.dynamic.island.core.BatteryInfo
import com.dynamic.island.core.CallInfo
import com.dynamic.island.core.ChronoInfo
import com.dynamic.island.core.LiveInfo
import com.dynamic.island.core.MediaInfo
import com.dynamic.island.core.Notice
import com.dynamic.island.core.PayReady
import com.dynamic.island.core.ProgressInfo
import com.dynamic.island.core.StopwatchState
import com.dynamic.island.core.TimerState
import com.dynamic.island.core.PrivacyUsage
import com.dynamic.island.core.TorchState

/** То, что сейчас может показывать остров. Короткие (transient) не раскрываются и не уходят в пузырь. */
sealed class Act(val id: String, val transient: Boolean = false) {
    open val pkg: String? get() = null

    data object Idle : Act("idle")
    data class HotspotA(val status: com.dynamic.island.service.HotspotStatus) : Act("hotspot")
    data class NoticeA(val n: Notice) : Act("notice", transient = true)
    data class TimerA(val t: TimerState) : Act("timer")
    data class StopwatchA(val w: StopwatchState) : Act("stopwatch")
    data class TorchA(val t: TorchState) : Act("torch")
    data class ChronoA(val c: ChronoInfo) : Act("chrono") {
        override val pkg: String get() = c.pkg
    }
    data class MediaA(val m: MediaInfo) : Act("media") {
        override val pkg: String get() = m.pkg
    }
    data class ProgressA(val p: ProgressInfo) : Act("progress") {
        override val pkg: String get() = p.pkg
    }
    data class CallA(val c: CallInfo) : Act("call") {
        override val pkg: String get() = c.pkg
    }
    data class LiveA(val l: LiveInfo) : Act("live") {
        override val pkg: String get() = l.pkg
    }
    data class ChargingA(val b: BatteryInfo) : Act("charging")
    /** Оплата телефоном: ждём терминал. Не раскрывается и не уходит в пузырь */
    data class PayA(val p: PayReady) : Act("pay", transient = true) {
        override val pkg: String get() = p.pkg
    }
    data class AlarmA(val a: AlarmInfo) : Act("alarm") {
        override val pkg: String? get() = a.pkg
    }
    /** «История уведомлений»: прочитать позже — значки приложений в капсуле, список при раскрытии */
    data class InboxA(val items: List<InboxItem>) : Act("inbox")
    /** Active privacy sensors (camera / mic / location). Compact indicator only. */
    data class PrivacyA(val usages: List<PrivacyUsage>) : Act("privacy") {
        override val pkg: String? get() = usages.firstOrNull()?.packageName
    }
}

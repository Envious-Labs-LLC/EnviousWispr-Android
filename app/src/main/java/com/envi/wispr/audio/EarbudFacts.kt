package com.envi.wispr.audio

import android.media.AudioDeviceInfo
import android.media.AudioManager
import java.util.Locale

/**
 * Which earbuds a take asked for, as a family and never a name (#656). Android's product name can hold the
 * owner's name ("Sam's AirPods"), so it is read once here, in the capture process, and only the family crosses
 * the binder. The first match in declaration order wins, so a narrower family stands above its brand.
 */
internal enum class EarbudFamily(private val pattern: String? = null) {
    /** Android gave no name, or the phone's own model in its place. */
    UNNAMED,
    AIRPODS_PRO("airpods? pro"),
    AIRPODS_MAX("airpods? max"),
    AIRPODS("airpods?"),
    BEATS("beats"),
    GALAXY_BUDS("galaxy buds|buds ?(fe|live|2 pro|3 pro|4 pro)"),
    PIXEL_BUDS("pixel buds"),
    WATCH("watch|wear ?os|garmin|forerunner|fenix|epix|venu|instinct|amazfit (?:gtr|gts|bip|t-rex|balance|active|cheetah|falcon|stratos|pace|verge|neo|band)|ticwatch|fitbit|suunto (?:race|vertical|ocean|run|spartan|ambit|core|[3579])|polar|coros|mi band|galaxy fit"),
    SONY("sony|linkbuds|w[fh]-[a-z0-9]+"),
    BOSE("bose"),
    JBL("jbl"),
    JABRA("jabra"),
    SOUNDCORE("soundcore|anker"),
    NOTHING("nothing|cmf"),
    ONEPLUS("oneplus|nord buds"),
    OPPO("oppo|enco"),
    REALME("realme"),
    VIVO("vivo|iqoo"),
    XIAOMI("xiaomi|redmi|poco"),
    BOAT("boat|airdopes|rockerz"),
    SENNHEISER("sennheiser|momentum"),
    POLY("plantronics|poly|voyager"),
    SHOKZ("shokz|aftershokz|opencomm"),
    SMART_GLASSES("ray-ban|meta|glasses"),
    CAR("car|handsfree|hands-free|toyota|honda|ford|bmw|audi|hyundai|kia|nissan|mazda|tesla|uconnect"),
    OTHER;

    private val regex = pattern?.let { Regex("(?<![a-z0-9])($it)(?![a-z])") }

    companion object {
        fun of(productName: String, phoneModel: String): EarbudFamily {
            val name = productName.trim().lowercase(Locale.ROOT)
            if (name.isEmpty() || name == phoneModel.trim().lowercase(Locale.ROOT)) return UNNAMED
            return entries.firstOrNull { it.regex?.containsMatchIn(name) == true } ?: OTHER
        }

        /** The one test for "this input is a watch", by product name alone (#656). */
        fun isWatch(productName: String): Boolean = of(productName, phoneModel = "") == WATCH
    }
}

/** How the earbuds' microphone reaches the phone. */
internal enum class EarbudLink {
    CLASSIC, LE, LE_BROADCAST, HEARING_AID;

    companion object {
        fun of(type: Int): EarbudLink? = when (type) {
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> CLASSIC
            AudioDeviceInfo.TYPE_BLE_HEADSET -> LE
            AudioDeviceInfo.TYPE_BLE_BROADCAST -> LE_BROADCAST
            AudioDeviceInfo.TYPE_HEARING_AID -> HEARING_AID
            else -> null
        }
    }
}

/** What Android answered when the take asked for the earbuds' link. */
internal enum class EarbudRequest { ADOPTED, ACCEPTED, DECLINED, NO_SINK, THREW }

/** What the phone's audio was doing: a call holds the link this take wants. */
internal enum class AudioModeKind {
    NORMAL, RINGTONE, IN_CALL, IN_COMMUNICATION, OTHER;

    companion object {
        fun of(mode: Int): AudioModeKind = when (mode) {
            AudioManager.MODE_NORMAL -> NORMAL
            AudioManager.MODE_RINGTONE -> RINGTONE
            AudioManager.MODE_IN_CALL -> IN_CALL
            AudioManager.MODE_IN_COMMUNICATION -> IN_COMMUNICATION
            else -> OTHER
        }
    }
}

/** Where Android had the communication device when the live deadline passed without sound. */
internal enum class CommDeviceKind { EARBUDS, PHONE, OTHER, NONE }

/** The loudest sample a forced take's route gave while the app waited for it (#656). Never audio. */
internal enum class WaitPeak {
    ZERO, BELOW_BAR, OVER_BAR;

    companion object {
        fun of(peak: Int): WaitPeak? = when {
            peak < 0 -> null
            peak == 0 -> ZERO
            peak < LiveGate.LIVE_PEAK -> BELOW_BAR
            else -> OVER_BAR
        }
    }
}

/**
 * Everything one earbud take can say about why its link worked or did not (#656): closed values only. A null is
 * "not measured"; [commDevice] and [resetDone] exist only once the live deadline has passed. It crosses the
 * binder as [encode]'s codes, so this class alone owns their order.
 */
internal data class EarbudFacts(
    val family: EarbudFamily? = null,
    val link: EarbudLink? = null,
    val request: EarbudRequest? = null,
    val audioMode: AudioModeKind? = null,
    val otherRecorder: Boolean? = null,
    val commDevice: CommDeviceKind? = null,
    val resetDone: Boolean? = null,
    /** The route Android reported last, which a take that never went live has nowhere else to say. */
    val route: InputRouteKind? = null,
    val left: Boolean? = null,
    /** Set only on a take that went ahead without sound. */
    val waitPeak: WaitPeak? = null,
) {
    fun encode(): IntArray = intArrayOf(
        code(family), code(link), code(request), code(audioMode), code(otherRecorder),
        code(commDevice), code(resetDone), code(route), code(left),
        code(waitPeak),
    )

    companion object {
        private const val ABSENT = -1

        private fun code(value: Enum<*>?): Int = value?.ordinal ?: ABSENT
        private fun code(value: Boolean?): Int = when (value) { null -> ABSENT; false -> 0; true -> 1 }

        /** A short array or an unknown code reads as "not measured", never as a wrong value. */
        fun decode(codes: IntArray): EarbudFacts {
            fun at(index: Int): Int = codes.getOrElse(index) { ABSENT }
            fun flag(index: Int): Boolean? = when (at(index)) { 0 -> false; 1 -> true; else -> null }
            return EarbudFacts(
                family = EarbudFamily.entries.getOrNull(at(0)),
                link = EarbudLink.entries.getOrNull(at(1)),
                request = EarbudRequest.entries.getOrNull(at(2)),
                audioMode = AudioModeKind.entries.getOrNull(at(3)),
                otherRecorder = flag(4),
                commDevice = CommDeviceKind.entries.getOrNull(at(5)),
                resetDone = flag(6),
                route = InputRouteKind.entries.getOrNull(at(7)),
                left = flag(8),
                waitPeak = WaitPeak.entries.getOrNull(at(9)),
            )
        }
    }
}

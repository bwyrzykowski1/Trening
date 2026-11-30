package com.example.ui.util

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.ToneGenerator
import android.os.Build
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

enum class AudioOutputRoute(val code: String, val label: String) {
    AUTO("AUTO", "Auto"),
    HEADPHONES("HEADPHONES", "Słuchawki"),
    SPEAKER("SPEAKER", "Głośnik");

    companion object {
        fun fromCode(code: String?): AudioOutputRoute {
            return entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: AUTO
        }
    }
}

data class AudioRoutingPlan(
    val usage: Int,
    val streamType: Int,
    val preferHeadphones: Boolean,
    val preferSpeaker: Boolean,
    val shouldPlay: Boolean,
    val boostGain: Boolean
)

object SoundCueUtil {
    private const val SAMPLE_RATE = 44100
    private val audioExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "workout-sound-cue").apply { isDaemon = true }
    }

    data class ToneSegment(val frequencyHz: Double, val durationMs: Int)

    fun normalizeVolume(volume: Float): Float = volume.coerceIn(0f, 1f)

    /**
     * Deterministic audio routing policy:
     * - HEADPHONES: strictly uses USAGE_MEDIA + setPreferredDevice(headphones) so Android never
     *   leaks cues through the phone speaker (even when Loud Mode boosts PCM gain). If no
     *   headphones are connected, skips speaker output instead of playing randomly from the phone.
     * - SPEAKER: uses USAGE_ALARM + setPreferredDevice(builtinSpeaker) so cues play reliably from
     *   the phone speaker even while Bluetooth/wired headphones are connected.
     * - AUTO: uses headphones (USAGE_MEDIA) whenever connected (preventing alarm dual-routing bleed),
     *   otherwise routes to the phone speaker (USAGE_ALARM when loud mode is enabled).
     */
    fun resolveRoutingPlan(
        route: AudioOutputRoute,
        isLoudModeEnabled: Boolean,
        hasHeadphonesConnected: Boolean
    ): AudioRoutingPlan {
        return when (route) {
            AudioOutputRoute.HEADPHONES -> AudioRoutingPlan(
                usage = AudioAttributes.USAGE_MEDIA,
                streamType = AudioManager.STREAM_MUSIC,
                preferHeadphones = true,
                preferSpeaker = false,
                shouldPlay = hasHeadphonesConnected,
                boostGain = isLoudModeEnabled
            )
            AudioOutputRoute.SPEAKER -> AudioRoutingPlan(
                usage = AudioAttributes.USAGE_ALARM,
                streamType = AudioManager.STREAM_ALARM,
                preferHeadphones = false,
                preferSpeaker = true,
                shouldPlay = true,
                boostGain = isLoudModeEnabled
            )
            AudioOutputRoute.AUTO -> {
                if (hasHeadphonesConnected) {
                    AudioRoutingPlan(
                        usage = AudioAttributes.USAGE_MEDIA,
                        streamType = AudioManager.STREAM_MUSIC,
                        preferHeadphones = true,
                        preferSpeaker = false,
                        shouldPlay = true,
                        boostGain = isLoudModeEnabled
                    )
                } else {
                    AudioRoutingPlan(
                        usage = if (isLoudModeEnabled) AudioAttributes.USAGE_ALARM else AudioAttributes.USAGE_MEDIA,
                        streamType = if (isLoudModeEnabled) AudioManager.STREAM_ALARM else AudioManager.STREAM_MUSIC,
                        preferHeadphones = false,
                        preferSpeaker = true,
                        shouldPlay = true,
                        boostGain = isLoudModeEnabled
                    )
                }
            }
        }
    }

    fun resolveControlStream(
        route: AudioOutputRoute,
        isLoudModeEnabled: Boolean,
        hasHeadphonesConnected: Boolean
    ): Int {
        return resolveRoutingPlan(route, isLoudModeEnabled, hasHeadphonesConnected).streamType
    }

    fun isHeadphoneDeviceType(deviceType: Int): Boolean {
        if (deviceType == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            deviceType == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            deviceType == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            deviceType == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            deviceType == AudioDeviceInfo.TYPE_USB_DEVICE
        ) {
            return true
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            deviceType == AudioDeviceInfo.TYPE_USB_HEADSET
        ) {
            return true
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            deviceType == AudioDeviceInfo.TYPE_HEARING_AID
        ) {
            return true
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            (deviceType == AudioDeviceInfo.TYPE_BLE_HEADSET || deviceType == AudioDeviceInfo.TYPE_BLE_SPEAKER)
        ) {
            return true
        }
        return false
    }

    /**
     * Higher priority wins when multiple headphone/external audio outputs are attached.
     */
    fun headphoneTypePriority(deviceType: Int): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            deviceType == AudioDeviceInfo.TYPE_BLE_HEADSET
        ) {
            return 100
        }
        if (deviceType == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) return 95
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            deviceType == AudioDeviceInfo.TYPE_USB_HEADSET
        ) {
            return 90
        }
        if (deviceType == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            deviceType == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
        ) {
            return 85
        }
        if (deviceType == AudioDeviceInfo.TYPE_USB_DEVICE) return 75
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            deviceType == AudioDeviceInfo.TYPE_HEARING_AID
        ) {
            return 70
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            deviceType == AudioDeviceInfo.TYPE_BLE_SPEAKER
        ) {
            return 60
        }
        if (deviceType == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) return 40
        return 0
    }

    fun findConnectedHeadphoneDevice(context: Context): AudioDeviceInfo? {
        return try {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return null
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .filter { it.isSink && isHeadphoneDeviceType(it.type) }
                .maxByOrNull { headphoneTypePriority(it.type) }
        } catch (_: Exception) {
            null
        }
    }

    fun getConnectedHeadphonesLabel(context: Context): String? {
        val device = findConnectedHeadphoneDevice(context) ?: return null
        val name = device.productName?.toString()?.trim().orEmpty()
        return if (name.isNotEmpty()) {
            name
        } else {
            when (device.type) {
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth"
                AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "Przewodowe"
                else -> "Słuchawki"
            }
        }
    }

    fun findBuiltInSpeakerDevice(context: Context): AudioDeviceInfo? {
        return try {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return null
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .firstOrNull { it.isSink && it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Adjusts the device's Android audio stream volume matching the active route & mode
     * so turning volume up inside the app genuinely increases output loudness.
     */
    fun applySystemStreamVolume(
        context: Context,
        volume: Float,
        useAlarmStream: Boolean,
        outputRoute: AudioOutputRoute = AudioOutputRoute.AUTO
    ) {
        try {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            if (audioManager.isVolumeFixed) return
            val hasHeadphones = findConnectedHeadphoneDevice(context) != null
            val stream = resolveControlStream(outputRoute, useAlarmStream, hasHeadphones)
            val maxVolume = audioManager.getStreamMaxVolume(stream)
            if (maxVolume > 0) {
                val targetIndex = (normalizeVolume(volume) * maxVolume).roundToInt().coerceIn(0, maxVolume)
                audioManager.setStreamVolume(stream, targetIndex, 0)
            }
        } catch (_: Exception) {
            // Safely ignore in unit tests or restricted audio environments
        }
    }

    /**
     * Generates full-scale 16-bit PCM samples with fundamental + 2nd harmonic
     * (significantly louder and clearer on smartphone speakers and earbuds than ToneGenerator).
     */
    internal fun generatePcmSamples(
        segments: List<ToneSegment>,
        volume: Float,
        boostGain: Boolean = false
    ): ShortArray {
        val clampedVol = normalizeVolume(volume)
        val totalSamples = segments.sumOf { (SAMPLE_RATE * it.durationMs) / 1000 }
        if (totalSamples <= 0) return ShortArray(0)

        val buffer = ShortArray(totalSamples)
        if (clampedVol <= 0f) return buffer

        // Rich harmonic mix cuts through gym noise cleanly; boostGain pushes near 0 dBFS peak
        val peakScale = (if (boostGain) 0.98 else 0.85) * clampedVol * Short.MAX_VALUE
        var offset = 0

        for (segment in segments) {
            val count = (SAMPLE_RATE * segment.durationMs) / 1000
            if (segment.frequencyHz <= 0.0 || count <= 0) {
                offset += count
                continue
            }

            val fadeSamples = (SAMPLE_RATE * 0.008).toInt().coerceAtMost(count / 2).coerceAtLeast(1)
            val omega1 = 2.0 * PI * segment.frequencyHz / SAMPLE_RATE
            val omega2 = 2.0 * PI * (segment.frequencyHz * 2.0) / SAMPLE_RATE

            for (i in 0 until count) {
                val envelope = when {
                    i < fadeSamples -> i.toDouble() / fadeSamples
                    i >= count - fadeSamples -> (count - 1 - i).toDouble() / fadeSamples
                    else -> 1.0
                }
                val wave = 0.78 * sin(omega1 * i) + 0.22 * sin(omega2 * i)
                val sample = (wave * envelope * peakScale)
                    .roundToInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                buffer[offset + i] = sample.toShort()
            }
            offset += count
        }

        return buffer
    }

    private fun playToneSegments(
        context: Context?,
        segments: List<ToneSegment>,
        volume: Float,
        useAlarmStream: Boolean,
        outputRoute: AudioOutputRoute,
        fallbackTone: Int,
        fallbackDurationMs: Int
    ) {
        val clampedVol = normalizeVolume(volume)
        if (clampedVol <= 0f) return

        val appContext = context?.applicationContext
        audioExecutor.execute {
            val headphoneDevice = appContext?.let { findConnectedHeadphoneDevice(it) }
            val speakerDevice = appContext?.let { findBuiltInSpeakerDevice(it) }
            val hasHeadphones = headphoneDevice != null

            val plan = resolveRoutingPlan(
                route = outputRoute,
                isLoudModeEnabled = useAlarmStream,
                hasHeadphonesConnected = if (appContext != null) hasHeadphones else (outputRoute == AudioOutputRoute.HEADPHONES)
            )

            // User explicitly selected HEADPHONES while no headphones are connected -> do not blast phone speaker
            if (!plan.shouldPlay) return@execute

            val preferredDevice: AudioDeviceInfo? = when {
                plan.preferHeadphones -> headphoneDevice
                plan.preferSpeaker -> speakerDevice
                else -> null
            }

            val played = playViaAudioTrack(
                segments = segments,
                volume = clampedVol,
                plan = plan,
                preferredDevice = preferredDevice
            )
            if (!played) {
                playViaToneGenerator(fallbackTone, fallbackDurationMs, clampedVol, plan.streamType)
            }
        }
    }

    private fun playViaAudioTrack(
        segments: List<ToneSegment>,
        volume: Float,
        plan: AudioRoutingPlan,
        preferredDevice: AudioDeviceInfo?
    ): Boolean {
        var track: AudioTrack? = null
        return try {
            val samples = generatePcmSamples(segments, volume, boostGain = plan.boostGain)
            if (samples.isEmpty()) return true

            val bufferBytes = samples.size * 2
            val audioAttributes = AudioAttributes.Builder()
                .setUsage(plan.usage)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()

            val audioFormat = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build()

            track = AudioTrack.Builder()
                .setAudioAttributes(audioAttributes)
                .setAudioFormat(audioFormat)
                .setBufferSizeInBytes(bufferBytes)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()

            if (track.state != AudioTrack.STATE_INITIALIZED) {
                track.release()
                return false
            }

            // Explicitly pin the AudioTrack output device so Android doesn't route randomly
            if (preferredDevice != null) {
                track.setPreferredDevice(preferredDevice)
            }

            track.write(samples, 0, samples.size)
            track.play()

            val totalMs = segments.sumOf { it.durationMs }.toLong() + 40L
            Thread.sleep(totalMs)
            true
        } catch (_: Exception) {
            false
        } finally {
            try {
                track?.stop()
                track?.release()
            } catch (_: Exception) {}
        }
    }

    private fun playViaToneGenerator(
        toneType: Int,
        durationMs: Int,
        volume: Float,
        streamType: Int
    ) {
        var generator: ToneGenerator? = null
        try {
            val toneVol = (normalizeVolume(volume) * 100f).roundToInt().coerceIn(1, 100)
            generator = ToneGenerator(streamType, toneVol)
            generator.startTone(toneType, durationMs)
            Thread.sleep(durationMs.toLong() + 40L)
        } catch (_: Exception) {
            // Fallback for devices with audio focus restrictions
        } finally {
            try {
                generator?.release()
            } catch (_: Exception) {}
        }
    }

    /**
     * Quick preview beep when adjusting volume, changing output device, or tapping Test
     */
    fun playVolumePreviewCue(
        context: Context? = null,
        volume: Float = 1.0f,
        useAlarmStream: Boolean = false,
        outputRoute: AudioOutputRoute = AudioOutputRoute.AUTO
    ) {
        playToneSegments(
            context = context,
            segments = listOf(ToneSegment(1046.5, 130)),
            volume = volume,
            useAlarmStream = useAlarmStream,
            outputRoute = outputRoute,
            fallbackTone = ToneGenerator.TONE_PROP_BEEP,
            fallbackDurationMs = 130
        )
    }

    /**
     * Short beep for 3, 2, 1 countdown warnings before interval conclusion
     */
    fun playCountdownTick(
        context: Context? = null,
        volume: Float = 1.0f,
        useAlarmStream: Boolean = false,
        outputRoute: AudioOutputRoute = AudioOutputRoute.AUTO
    ) {
        playToneSegments(
            context = context,
            segments = listOf(ToneSegment(880.0, 95)),
            volume = volume,
            useAlarmStream = useAlarmStream,
            outputRoute = outputRoute,
            fallbackTone = ToneGenerator.TONE_PROP_BEEP,
            fallbackDurationMs = 100
        )
    }

    /**
     * Strong double tone when a work set ends
     */
    fun playSetEndedCue(
        context: Context? = null,
        volume: Float = 1.0f,
        useAlarmStream: Boolean = false,
        outputRoute: AudioOutputRoute = AudioOutputRoute.AUTO
    ) {
        playToneSegments(
            context = context,
            segments = listOf(
                ToneSegment(1046.5, 130),
                ToneSegment(0.0, 60),
                ToneSegment(1318.5, 220)
            ),
            volume = volume,
            useAlarmStream = useAlarmStream,
            outputRoute = outputRoute,
            fallbackTone = ToneGenerator.TONE_CDMA_ALERT_NETWORK_LITE,
            fallbackDurationMs = 350
        )
    }

    /**
     * Crisp upbeat triple chime when a rest interval concludes (time to lift!)
     */
    fun playRestConcludedCue(
        context: Context? = null,
        volume: Float = 1.0f,
        useAlarmStream: Boolean = false,
        outputRoute: AudioOutputRoute = AudioOutputRoute.AUTO
    ) {
        playToneSegments(
            context = context,
            segments = listOf(
                ToneSegment(880.0, 100),
                ToneSegment(0.0, 45),
                ToneSegment(1174.7, 100),
                ToneSegment(0.0, 45),
                ToneSegment(1568.0, 260)
            ),
            volume = volume,
            useAlarmStream = useAlarmStream,
            outputRoute = outputRoute,
            fallbackTone = ToneGenerator.TONE_PROP_ACK,
            fallbackDurationMs = 400
        )
    }

    /**
     * Celebratory chime when the entire workout finishes
     */
    fun playWorkoutCompleteCue(
        context: Context? = null,
        volume: Float = 1.0f,
        useAlarmStream: Boolean = false,
        outputRoute: AudioOutputRoute = AudioOutputRoute.AUTO
    ) {
        playToneSegments(
            context = context,
            segments = listOf(
                ToneSegment(784.0, 100),
                ToneSegment(0.0, 35),
                ToneSegment(987.8, 100),
                ToneSegment(0.0, 35),
                ToneSegment(1174.7, 110),
                ToneSegment(0.0, 35),
                ToneSegment(1568.0, 320)
            ),
            volume = volume,
            useAlarmStream = useAlarmStream,
            outputRoute = outputRoute,
            fallbackTone = ToneGenerator.TONE_CDMA_HIGH_L,
            fallbackDurationMs = 500
        )
    }
}

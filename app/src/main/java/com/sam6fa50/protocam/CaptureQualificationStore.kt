package com.sam6fa50.protocam

import android.content.Context
import android.os.Build
import android.util.Log
import androidx.core.content.edit

/**
 * What is locally known about one camera/backend/source-size/rate mode.
 *
 * `ADVERTISED` is metadata only. `SMOKE_WORKING` means frames arrived at the
 * planned cadence for about a second; it is NOT a zero-loss claim.
 * `TEMPORALLY_QUALIFIED` requires a long gap-free observation.
 */
internal enum class CaptureQualification(val rank: Int, val marker: String) {
    ADVERTISED(1, ""),
    SMOKE_WORKING(2, " ✓"),
    TEMPORALLY_QUALIFIED(3, " ✓✓"),
    FAILED_TRANSIENT(0, " ✕?"),
    FAILED_REPRODUCIBLE(0, " ✕");

    val isFailed: Boolean
        get() = this == FAILED_TRANSIENT || this == FAILED_REPRODUCIBLE
}

internal data class CaptureModeIdentity(
    val backendId: String,
    val backendVersion: Int,
    val cameraId: String,
    val resolution: CaptureResolution,
    val fps: Int
)

/** One stored observation. [state] is the raw state before expiry is applied. */
internal data class QualificationRecord(
    val state: CaptureQualification,
    val reason: String,
    val timestampMs: Long,
    val backendVersion: Int,
    val osBuild: String,
    val observationDurationMs: Long,
    val intervals: Long,
    val missingSlots: Long,
    val failureCount: Int,
    /** When temporal loss was last observed for this mode; 0 = never. */
    val lastLossMs: Long = 0L,
    /** Consecutive gap-free long runs since [lastLossMs]. */
    val cleanLongRunsSinceLoss: Int = 0
) {
    fun encode(): String = listOf(
        state.name,
        timestampMs,
        backendVersion,
        observationDurationMs,
        intervals,
        missingSlots,
        failureCount,
        lastLossMs,
        cleanLongRunsSinceLoss,
        osBuild.replace(SEPARATOR, '/'),
        reason.replace(SEPARATOR, '/').replace('\n', ' ')
    ).joinToString(SEPARATOR.toString())

    companion object {
        private const val SEPARATOR = '|'

        fun decode(text: String): QualificationRecord? = runCatching {
            val parts = text.split(SEPARATOR, limit = 11)
            QualificationRecord(
                state = CaptureQualification.valueOf(parts[0]),
                timestampMs = parts[1].toLong(),
                backendVersion = parts[2].toInt(),
                observationDurationMs = parts[3].toLong(),
                intervals = parts[4].toLong(),
                missingSlots = parts[5].toLong(),
                failureCount = parts[6].toInt(),
                lastLossMs = parts[7].toLong(),
                cleanLongRunsSinceLoss = parts[8].toInt(),
                osBuild = parts[9],
                reason = parts[10]
            )
        }.getOrNull()
    }
}

/** Minimal persistence seam so the state machine is unit-testable. */
internal interface QualificationPersistence {
    fun get(key: String): String?
    fun put(key: String, value: String)
    fun remove(key: String)
    fun keys(): Set<String>
    fun clear()
}

internal class InMemoryQualificationPersistence : QualificationPersistence {
    private val values = HashMap<String, String>()
    override fun get(key: String): String? = values[key]
    override fun put(key: String, value: String) { values[key] = value }
    override fun remove(key: String) { values.remove(key) }
    override fun keys(): Set<String> = values.keys.toSet()
    override fun clear() = values.clear()
}

private class SharedPreferencesPersistence(context: Context) : QualificationPersistence {
    private val preferences =
        context.getSharedPreferences("capture_mode_qualification_v3", Context.MODE_PRIVATE)

    override fun get(key: String): String? = preferences.getString(key, null)
    override fun put(key: String, value: String) = preferences.edit { putString(key, value) }
    override fun remove(key: String) = preferences.edit { remove(key) }
    override fun keys(): Set<String> = preferences.all.keys.toSet()
    override fun clear() = preferences.edit { clear() }
}

/**
 * Device-build-scoped mode observations.
 *
 * Records are keyed by build fingerprint, backend ID and version, camera,
 * source size, and rate, so an OS update or backend change starts clean.
 * Failures expire so a transient HAL wedge cannot blacklist a mode forever;
 * [clear] is the manual rescan.
 */
internal class CaptureQualificationStore(
    private val persistence: QualificationPersistence,
    private val deviceFingerprint: String,
    private val osBuild: String,
    private val clock: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {}
) {
    companion object {
        private const val TAG = "ProtoCam"

        /** Sensor intervals required before a mode may be called temporally qualified. */
        const val TEMPORAL_QUALIFICATION_INTERVALS = 10_000L
        const val TRANSIENT_FAILURE_EXPIRY_MS = 10L * 60L * 1_000L
        const val REPRODUCIBLE_FAILURE_EXPIRY_MS = 7L * 24L * 60L * 60L * 1_000L
        const val REPRODUCIBLE_FAILURE_COUNT = 2

        /**
         * Loss on this project's qualified phone is intermittent: quiet for
         * minutes, then several slots a minute. One clean long run after
         * loss has been seen therefore proves little, so this many
         * consecutive clean long runs are required to (re)qualify.
         */
        const val CLEAN_RUNS_REQUIRED_AFTER_LOSS = 3

        fun create(context: Context): CaptureQualificationStore = CaptureQualificationStore(
            persistence = SharedPreferencesPersistence(context.applicationContext),
            deviceFingerprint = Build.FINGERPRINT,
            osBuild = "${Build.VERSION.RELEASE}/${Build.DISPLAY}",
            log = { message -> Log.d(TAG, message) }
        )
    }

    fun record(identity: CaptureModeIdentity): QualificationRecord? =
        persistence.get(identity.key())?.let(QualificationRecord::decode)

    /** Effective state with failure expiry applied. */
    fun qualification(identity: CaptureModeIdentity): CaptureQualification {
        val record = record(identity) ?: return CaptureQualification.ADVERTISED
        val ageMs = clock() - record.timestampMs
        return when (record.state) {
            CaptureQualification.FAILED_TRANSIENT ->
                if (ageMs > TRANSIENT_FAILURE_EXPIRY_MS) CaptureQualification.ADVERTISED
                else record.state
            CaptureQualification.FAILED_REPRODUCIBLE ->
                if (ageMs > REPRODUCIBLE_FAILURE_EXPIRY_MS) CaptureQualification.ADVERTISED
                else record.state
            else -> record.state
        }
    }

    /** About one second of results at the planned cadence, with no failures. */
    fun markSmokeWorking(identity: CaptureModeIdentity, durationMs: Long, intervals: Long) {
        val existing = record(identity)
        if (existing?.state == CaptureQualification.TEMPORALLY_QUALIFIED ||
            existing?.state == CaptureQualification.SMOKE_WORKING
        ) return
        write(
            identity,
            CaptureQualification.SMOKE_WORKING,
            reason = if (existing?.state?.isFailed == true) {
                "recovered after: ${existing.reason}"
            } else {
                "cadence observed"
            },
            durationMs = durationMs,
            intervals = intervals,
            missingSlots = 0L,
            failureCount = 0,
            lastLossMs = existing?.lastLossMs ?: 0L,
            cleanLongRunsSinceLoss = existing?.cleanLongRunsSinceLoss ?: 0
        )
    }

    /**
     * Records a long observation. A run qualifies only with at least
     * [TEMPORAL_QUALIFICATION_INTERVALS] intervals, zero missing slots, and
     * zero capture failures on every measured point. Any observed loss
     * revokes qualification and is remembered: afterwards
     * [CLEAN_RUNS_REQUIRED_AFTER_LOSS] consecutive clean long runs are
     * needed, because intermittent loss can hide for a whole run.
     */
    fun markTemporalObservation(
        identity: CaptureModeIdentity,
        durationMs: Long,
        intervals: Long,
        missingSlots: Long,
        failures: Long
    ): CaptureQualification {
        val existing = record(identity)
        val clean = missingSlots == 0L && failures == 0L
        val longRun = intervals >= TEMPORAL_QUALIFICATION_INTERVALS
        val lossSeenBefore = (existing?.lastLossMs ?: 0L) > 0L
        val lastLossMs = if (clean) existing?.lastLossMs ?: 0L else clock()
        val cleanRuns = when {
            !clean -> 0
            longRun -> (existing?.cleanLongRunsSinceLoss ?: 0) + 1
            else -> existing?.cleanLongRunsSinceLoss ?: 0
        }
        val requiredRuns = if (lossSeenBefore) CLEAN_RUNS_REQUIRED_AFTER_LOSS else 1
        val wasQualified = existing?.state == CaptureQualification.TEMPORALLY_QUALIFIED
        val state = when {
            !clean -> CaptureQualification.SMOKE_WORKING
            longRun && cleanRuns >= requiredRuns -> CaptureQualification.TEMPORALLY_QUALIFIED
            wasQualified -> CaptureQualification.TEMPORALLY_QUALIFIED
            else -> CaptureQualification.SMOKE_WORKING
        }
        // A short clean run adds nothing to an existing record.
        if (clean && !longRun && existing != null && !existing.state.isFailed) return state
        write(
            identity,
            state,
            reason = when {
                !clean -> "temporal loss: missing=$missingSlots, failures=$failures"
                state == CaptureQualification.TEMPORALLY_QUALIFIED ->
                    "gap-free long run ($cleanRuns consecutive)"
                longRun -> "gap-free long run $cleanRuns of $requiredRuns required after " +
                        "earlier loss"
                else -> "gap-free but shorter than $TEMPORAL_QUALIFICATION_INTERVALS intervals"
            },
            durationMs = durationMs,
            intervals = intervals,
            missingSlots = missingSlots,
            failureCount = 0,
            lastLossMs = lastLossMs,
            cleanLongRunsSinceLoss = cleanRuns
        )
        return state
    }

    /**
     * Records one failed session attempt. The first failure is transient;
     * a repeat without an intervening success becomes reproducible.
     */
    fun markFailed(identity: CaptureModeIdentity, reason: String): CaptureQualification {
        val existing = record(identity)
        val previousFailures = if (existing?.state?.isFailed == true) existing.failureCount else 0
        val failureCount = previousFailures + 1
        val state = if (failureCount >= REPRODUCIBLE_FAILURE_COUNT) {
            CaptureQualification.FAILED_REPRODUCIBLE
        } else {
            CaptureQualification.FAILED_TRANSIENT
        }
        write(
            identity,
            state,
            reason = reason,
            durationMs = 0L,
            intervals = 0L,
            missingSlots = 0L,
            failureCount = failureCount,
            lastLossMs = existing?.lastLossMs ?: 0L,
            cleanLongRunsSinceLoss = 0
        )
        return state
    }

    /** Manual rescan: forget every observation for every build. */
    fun clear() {
        persistence.clear()
        log("> Qualification store cleared (manual rescan)")
    }

    fun dump(): List<String> = persistence.keys().sorted().mapNotNull { key ->
        persistence.get(key)?.let { value -> "$key => $value" }
    }

    private fun write(
        identity: CaptureModeIdentity,
        state: CaptureQualification,
        reason: String,
        durationMs: Long,
        intervals: Long,
        missingSlots: Long,
        failureCount: Int,
        lastLossMs: Long,
        cleanLongRunsSinceLoss: Int
    ) {
        val record = QualificationRecord(
            state = state,
            reason = reason,
            timestampMs = clock(),
            backendVersion = identity.backendVersion,
            osBuild = osBuild,
            observationDurationMs = durationMs,
            intervals = intervals,
            missingSlots = missingSlots,
            failureCount = failureCount,
            lastLossMs = lastLossMs,
            cleanLongRunsSinceLoss = cleanLongRunsSinceLoss
        )
        persistence.put(identity.key(), record.encode())
        log(
            "> Qualification ${state.name}: backend=${identity.backendId} " +
                    "v${identity.backendVersion}, camera=${identity.cameraId}, " +
                    "source=${identity.resolution.label}, fps=${identity.fps}, " +
                    "reason=$reason, durationMs=$durationMs, intervals=$intervals, " +
                    "missing=$missingSlots, failureCount=$failureCount, " +
                    "lastLossMs=$lastLossMs, cleanLongRunsSinceLoss=$cleanLongRunsSinceLoss"
        )
    }

    private fun CaptureModeIdentity.key(): String =
        "$deviceFingerprint;$backendId;v$backendVersion;$cameraId;" +
                "${resolution.width}x${resolution.height};$fps"
}

/**
 * A mode that delivers far below its planned rate does not run at that rate:
 * that is a failure, not "working with loss". On this phone the advertised
 * 240 FPS modes deliver 30 (CODE_REVIEW P2-C4); the worst loss seen from
 * real interference was 17 of 5,971 slots.
 */
internal object RateCollapse {
    /** Below this share of the planned rate, the mode is stored as failed. */
    const val MIN_DELIVERED_SHARE = 0.75

    /** Shorter runs can be dominated by start-up; they never count. */
    const val MIN_ELAPSED_MS = 2_000L

    fun detected(measuredFps: Double, plannedFps: Double, elapsedMs: Long): Boolean =
        elapsedMs >= MIN_ELAPSED_MS && plannedFps > 0.0 && measuredFps > 0.0 &&
                measuredFps < plannedFps * MIN_DELIVERED_SHARE
}

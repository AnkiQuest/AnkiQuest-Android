// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import timber.log.Timber

/**
 * Whether a long replay holds [BackgroundWork]: kept as one state, so the service runs exactly
 * while a replay is under way and never outlives the watch.
 */
internal sealed interface RwkvRebuild {
    /** No replay worth holding the app for: the service is stopped. */
    data object Idle : RwkvRebuild

    /** The backend replays [done] of [total] reviews; the service runs and shows them. */
    data class Rebuilding(
        val done: Long,
        val total: Long,
    ) : RwkvRebuild

    /** The state after the backend reported [progress]. A short replay finishes before the service would help. */
    fun next(progress: RwkvProgress): RwkvRebuild =
        when (progress) {
            is RwkvProgress.Replaying ->
                if (this is Rebuilding || progress.total >= MIN_REPLAY) {
                    Rebuilding(progress.done, progress.total)
                } else {
                    Idle
                }
            RwkvProgress.Running, RwkvProgress.Unavailable -> Idle
        }

    /** The watch ended: running, given up, failed or cancelled. */
    fun end(): RwkvRebuild = Idle

    /** What the service does to go from this state to [next]. */
    fun effect(next: RwkvRebuild): RwkvRebuildEffect =
        when {
            next == this -> RwkvRebuildEffect.None
            next is Rebuilding && this is Idle -> RwkvRebuildEffect.Start(next.done, next.total)
            next is Rebuilding -> RwkvRebuildEffect.Update(next.done, next.total)
            else -> RwkvRebuildEffect.Stop
        }

    companion object {
        /** Replays shorter than this finish in a second or two: no service, as kuma3's `TOAST_AFTER_REPLAYED`. */
        const val MIN_REPLAY = 200L
    }
}

/** A change to the replay's hold on [BackgroundWork] and its notification. */
internal sealed interface RwkvRebuildEffect {
    data class Start(
        val done: Long,
        val total: Long,
    ) : RwkvRebuildEffect

    data class Update(
        val done: Long,
        val total: Long,
    ) : RwkvRebuildEffect

    data object Stop : RwkvRebuildEffect

    data object None : RwkvRebuildEffect
}

/** Carries out [RwkvRebuildEffect]s. A refused start leaves the watch idle so it can try again. */
internal fun interface RwkvRebuildHost {
    fun apply(effect: RwkvRebuildEffect): Boolean
}

/** How [awaitRunning] ended. */
internal enum class RwkvWatch {
    RUNNING,
    FAILED,
    TIMED_OUT,
}

/** Poll twice a second and give a replay ten minutes to advance. */
private const val POLL_MS = 500L
internal const val RWKV_POLLS = 1200

/** Polls without a replay under way after which [awaitRunning] stops: the build did not start, or failed. */
private const val IDLE_POLLS = 60

/**
 * Polls until the model state is installed; no replay for [IDLE_POLLS] polls, or an error from the
 * backend, is a failure. A long replay holds [host]'s service until the watch ends, however it ends.
 */
internal suspend fun RwkvEngine.awaitRunning(
    host: RwkvRebuildHost,
    polls: Int = RWKV_POLLS,
): RwkvWatch {
    var rebuild: RwkvRebuild = RwkvRebuild.Idle

    // Every change goes through here, so the service follows the state
    fun move(next: RwkvRebuild) {
        val effect = rebuild.effect(next)
        if (effect != RwkvRebuildEffect.None && host.apply(effect)) {
            rebuild = next
        }
    }

    try {
        var idle = 0
        var highestDone = -1L
        var pollsLeft = polls
        while (pollsLeft > 0) {
            pollsLeft--
            delay(POLL_MS)
            val progress =
                try {
                    progress()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.w(e, "RWKV: the backend failed while replaying")
                    return RwkvWatch.FAILED
                }
            move(rebuild.next(progress))
            when (progress) {
                RwkvProgress.Running -> return RwkvWatch.RUNNING
                is RwkvProgress.Replaying -> {
                    idle = 0
                    if (progress.done > highestDone) {
                        if (highestDone >= 0) pollsLeft = polls
                        highestDone = progress.done
                    }
                }
                RwkvProgress.Unavailable -> {
                    if (++idle >= IDLE_POLLS) {
                        return RwkvWatch.FAILED
                    }
                }
            }
        }
        return RwkvWatch.TIMED_OUT
    } finally {
        move(rebuild.end())
    }
}

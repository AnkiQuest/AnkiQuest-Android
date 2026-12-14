// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals

class AnkiquestRwkvRebuildTest {
    private val long = RwkvRebuild.MIN_REPLAY

    /** Answers [answers] in order, then repeats the last one; an exception is thrown instead of answered. */
    private class ScriptedEngine(
        private vararg val answers: Any,
    ) : RwkvEngine {
        private var next = 0

        override suspend fun prepare(models: RwkvModels): Long = 0

        override suspend fun progress(): RwkvProgress {
            val answer = answers[minOf(next++, answers.lastIndex)]
            if (answer is Exception) {
                throw answer
            }
            return answer as RwkvProgress
        }

        override suspend fun unload() = Unit
    }

    /** Records what the service was asked to do. */
    private class RecordingHost : RwkvRebuildHost {
        val effects = mutableListOf<RwkvRebuildEffect>()

        override fun apply(effect: RwkvRebuildEffect): Boolean = effects.add(effect)
    }

    @Test
    fun `a short replay keeps the service off`() {
        assertEquals(RwkvRebuild.Idle, RwkvRebuild.Idle.next(RwkvProgress.Replaying(0, long - 1)))
    }

    @Test
    fun `a long replay starts the service`() {
        val next = RwkvRebuild.Idle.next(RwkvProgress.Replaying(0, long))
        assertEquals(RwkvRebuild.Rebuilding(0, long), next)
        assertEquals(RwkvRebuildEffect.Start(0, long), RwkvRebuild.Idle.effect(next))
    }

    @Test
    fun `progress updates the notification`() {
        val from = RwkvRebuild.Rebuilding(1, long)
        val next = from.next(RwkvProgress.Replaying(long / 2, long))
        assertEquals(RwkvRebuild.Rebuilding(long / 2, long), next)
        assertEquals(RwkvRebuildEffect.Update(long / 2, long), from.effect(next))
    }

    @Test
    fun `unchanged progress does nothing`() {
        val from = RwkvRebuild.Rebuilding(5, long)
        assertEquals(RwkvRebuildEffect.None, from.effect(from.next(RwkvProgress.Replaying(5, long))))
        assertEquals(RwkvRebuildEffect.None, RwkvRebuild.Idle.effect(RwkvRebuild.Idle))
    }

    @Test
    fun `running, unavailable and the end of watching stop the service`() {
        val from = RwkvRebuild.Rebuilding(5, long)
        assertEquals(RwkvRebuild.Idle, from.next(RwkvProgress.Running))
        assertEquals(RwkvRebuild.Idle, from.next(RwkvProgress.Unavailable))
        assertEquals(RwkvRebuild.Idle, from.end())
        assertEquals(RwkvRebuildEffect.Stop, from.effect(RwkvRebuild.Idle))
    }

    @Test
    fun `a finished replay starts, updates and stops the service`() =
        runTest {
            val engine =
                ScriptedEngine(
                    RwkvProgress.Unavailable,
                    RwkvProgress.Replaying(0, long),
                    RwkvProgress.Replaying(long / 2, long),
                    RwkvProgress.Running,
                )
            val host = RecordingHost()
            assertEquals(RwkvWatch.RUNNING, engine.awaitRunning(host))
            assertEquals(
                listOf(RwkvRebuildEffect.Start(0, long), RwkvRebuildEffect.Update(long / 2, long), RwkvRebuildEffect.Stop),
                host.effects,
            )
        }

    @Test
    fun `a build that never starts gives up without the service`() =
        runTest {
            val host = RecordingHost()
            assertEquals(RwkvWatch.FAILED, ScriptedEngine(RwkvProgress.Unavailable).awaitRunning(host))
            assertEquals(emptyList<RwkvRebuildEffect>(), host.effects)
        }

    @Test
    fun `giving up on a long replay stops the service`() =
        runTest {
            val host = RecordingHost()
            val engine = ScriptedEngine(RwkvProgress.Replaying(1, long))
            assertEquals(RwkvWatch.TIMED_OUT, engine.awaitRunning(host, polls = 3))
            assertEquals(listOf(RwkvRebuildEffect.Start(1, long), RwkvRebuildEffect.Stop), host.effects)
        }

    @Test
    fun `a replay making progress for more than ten minutes stays protected until it finishes`() =
        runTest {
            val host = RecordingHost()
            val history = List(RWKV_POLLS) { done -> RwkvProgress.Replaying(done.toLong(), RWKV_POLLS.toLong()) }
            val engine = ScriptedEngine(*(history + RwkvProgress.Running).toTypedArray())
            assertEquals(RwkvWatch.RUNNING, engine.awaitRunning(host))
            assertEquals(RwkvRebuildEffect.Stop, host.effects.last())
            assertEquals(1, host.effects.count { it == RwkvRebuildEffect.Stop })
        }

    @Test
    fun `returning to the same review count does not extend a stalled replay`() =
        runTest {
            val host = RecordingHost()
            val engine =
                ScriptedEngine(
                    RwkvProgress.Replaying(2, long),
                    RwkvProgress.Replaying(1, long),
                    RwkvProgress.Replaying(2, long),
                    RwkvProgress.Running,
                )
            assertEquals(RwkvWatch.TIMED_OUT, engine.awaitRunning(host, polls = 3))
            assertEquals(RwkvRebuildEffect.Stop, host.effects.last())
        }

    @Test
    fun `a backend error during a replay stops the service`() =
        runTest {
            val host = RecordingHost()
            val engine = ScriptedEngine(RwkvProgress.Replaying(1, long), IllegalStateException("build died"))
            assertEquals(RwkvWatch.FAILED, engine.awaitRunning(host))
            assertEquals(listOf(RwkvRebuildEffect.Start(1, long), RwkvRebuildEffect.Stop), host.effects)
        }

    @Test
    fun `a replay that stops stops the service at once`() =
        runTest {
            val host = RecordingHost()
            val engine = ScriptedEngine(RwkvProgress.Replaying(1, long), RwkvProgress.Unavailable)
            assertEquals(RwkvWatch.FAILED, engine.awaitRunning(host))
            assertEquals(listOf(RwkvRebuildEffect.Start(1, long), RwkvRebuildEffect.Stop), host.effects)
        }
}

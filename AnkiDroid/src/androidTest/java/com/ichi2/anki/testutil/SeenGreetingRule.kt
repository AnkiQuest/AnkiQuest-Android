// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.testutil

import com.ichi2.anki.ankiquest.AnkiquestGreeting
import org.junit.rules.ExternalResource

/** Navigation tests start on the deck list as a returning player. */
internal class SeenGreetingRule : ExternalResource() {
    private lateinit var previous: AnkiquestGreeting.State

    override fun before() {
        previous = AnkiquestGreeting.state()
        AnkiquestGreeting.remember(AnkiquestGreeting.State.SHOWN)
    }

    override fun after() {
        AnkiquestGreeting.remember(previous)
    }
}

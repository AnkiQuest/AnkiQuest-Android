// SPDX-License-Identifier: AGPL-3.0-or-later
// TODO(quest-29): remove all but the widget providers and launcher icons; quest-26 compatibility
// quest-25's receivers and workers under the names it registered: widgets placed, notifications
// shown and work queued by quest-25 name these classes. See org.ankiquest.AnkiquestQuest25.

package com.ichi2.anki.ankiquest // ankiquest-packages: keep

import android.content.Context
import androidx.work.WorkerParameters

class AnkiquestWidget : org.ankiquest.AnkiquestWidget()

class AnkiquestTransparentWidget : org.ankiquest.AnkiquestTransparentWidget()

class AnkiquestStreakWidget : org.ankiquest.AnkiquestStreakWidget()

class AnkiquestClearStreakWidget : org.ankiquest.AnkiquestClearStreakWidget()

class AnkiquestWidgetRefreshReceiver : org.ankiquest.AnkiquestWidgetRefreshReceiver()

class AnkiquestReplyReceiver : org.ankiquest.AnkiquestReplyReceiver()

class AnkiquestReplyWorker(
    context: Context,
    params: WorkerParameters,
) : org.ankiquest.AnkiquestReplyWorker(context, params)

class AnkiquestPollWorker(
    context: Context,
    params: WorkerParameters,
) : org.ankiquest.AnkiquestPollWorker(context, params)

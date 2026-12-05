// SPDX-License-Identifier: AGPL-3.0-or-later
const { randomUUID } = require("node:crypto");
const fs = require("node:fs");
const { constants } = require("node:http2");
const { setTimeout: delay } = require("node:timers/promises");

const DOWNLOAD_ATTEMPTS = 2;
const RETRY_DELAY_MS = 1_000;
// This deadline covers the whole attempt, including the response body.
const ATTEMPT_DEADLINE_MS = 60_000;
// GitHub returns 618 when a cached release redirect leads to an expired ticket.
const EXPIRED_REDIRECT = 618;
const LAST_SERVER_ERROR = 599;
const RETRY_STATUSES = new Set([EXPIRED_REDIRECT, constants.HTTP_STATUS_REQUEST_TIMEOUT, constants.HTTP_STATUS_TOO_MANY_REQUESTS]);

// The repository of a pin that names none: AnkiQuest-Art published every release before the pin
// named its repository.
const DEFAULT_REPOSITORY = "AnkiQuest/AnkiQuest-Art";
// AnkiQuest/<name>, so the pin can't point a download anywhere else.
const REPOSITORY = /^AnkiQuest\/[A-Za-z0-9_-][A-Za-z0-9._-]*$/;

/** The repository that published the release `pin` (the parsed ankiquest-art.json) names. */
function releaseRepository(pin) {
    const repository = pin.repository ?? DEFAULT_REPOSITORY;
    if (typeof repository !== "string" || !REPOSITORY.test(repository)) {
        throw new Error(`ankiquest-art.json names an invalid repository ${repository}`);
    }
    return repository;
}

/** The download URL of asset `name` of the release `pin` names. */
function releaseUrl(pin, name) {
    return `https://github.com/${releaseRepository(pin)}/releases/download/${pin.tag}/${name}`;
}

// A wrong pin fails at once. Transient errors have one retry across all callers.
async function downloadBytes(url) {
    let requestUrl = url;
    for (let attempt = 1; attempt <= DOWNLOAD_ATTEMPTS; attempt++) {
        if (attempt > 1) {
            await delay(RETRY_DELAY_MS);
        }
        let response;
        try {
            response = await globalThis.fetch(requestUrl, { signal: AbortSignal.timeout(ATTEMPT_DEADLINE_MS) });
            if (response.ok) {
                return Buffer.from(await response.arrayBuffer());
            }
        } catch (error) {
            if (attempt === DOWNLOAD_ATTEMPTS) {
                throw error;
            }
            continue;
        }
        await response.body?.cancel();
        const status = response.status;
        const serverError = status >= constants.HTTP_STATUS_INTERNAL_SERVER_ERROR && status <= LAST_SERVER_ERROR;
        if (attempt === DOWNLOAD_ATTEMPTS || (!serverError && !RETRY_STATUSES.has(status))) {
            throw new Error(`download failed: HTTP ${status} ${url}`);
        }
        if (status === EXPIRED_REDIRECT) {
            const fresh = new URL(url);
            fresh.searchParams.set("refresh", randomUUID());
            requestUrl = fresh.href;
        }
    }
}

if (require.main === module) {
    const [url, file] = process.argv.slice(2);
    downloadBytes(url)
        .then(bytes => fs.writeFileSync(file, bytes))
        .catch(error => {
            console.error(error.message);
            process.exitCode = 1;
        });
}

module.exports = { downloadBytes, releaseRepository, releaseUrl };

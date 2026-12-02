// SPDX-License-Identifier: AGPL-3.0-or-later
const { randomUUID } = require("node:crypto");
const fs = require("node:fs");
const { constants } = require("node:http2");

const DOWNLOAD_ATTEMPTS = 2;
const DOWNLOAD_TIMEOUT_MS = 60_000;
// GitHub returns 618 when a cached release redirect leads to an expired ticket.
const EXPIRED_REDIRECT = 618;
const LAST_SERVER_ERROR = 599;

// Retry a dropped connection, a 5xx or an expired redirect once. A 4xx for a wrong pin fails at once.
async function downloadBytes(url, retryStatuses = []) {
    let requestUrl = url;
    for (let attempt = 1; attempt <= DOWNLOAD_ATTEMPTS; attempt++) {
        let response;
        try {
            response = await globalThis.fetch(requestUrl, { signal: AbortSignal.timeout(DOWNLOAD_TIMEOUT_MS) });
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
        if (attempt === DOWNLOAD_ATTEMPTS || (status !== EXPIRED_REDIRECT && !serverError && !retryStatuses.includes(status))) {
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
    // The cache action also retried HTTP timeouts and rate limits when it used curl.
    const [url, file] = process.argv.slice(2);
    downloadBytes(url, [constants.HTTP_STATUS_REQUEST_TIMEOUT, constants.HTTP_STATUS_TOO_MANY_REQUESTS])
        .then(bytes => fs.writeFileSync(file, bytes))
        .catch(error => {
            console.error(error.message);
            process.exitCode = 1;
        });
}

module.exports = { downloadBytes };

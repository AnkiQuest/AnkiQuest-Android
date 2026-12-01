/**
 * @author
 * AnkiDroid Open Source Team
 *
 * @license
 * Copyright (c) AnkiDroid. All rights reserved.
 * Licensed under the GPL-3.0 license. See LICENSE file in the project root for details.
 *
 * @description
 * buildAndDownload() will build zip file on Crowdin server and download it as ankidroid.zip file.
 * It's expected to be called through 'yarn start download'.
 *
 * extractZip() will extract downloaded ankidroid.zip file.
 * It's expected to be called through 'yarn start extract'.
 */

import fs from "fs";
import { lstat, mkdir, mkdtemp, open, rename, rm } from "node:fs/promises";
import path from "node:path";
import { WritableStream } from "node:stream/web";
import { BlobReader, ZipReader } from "@zip.js/zip.js";
import axios from "axios";
import crowdin from "@crowdin/crowdin-api-client";
import { PROJECT_ID, credentialsConst, I18N_FILES, LANGUAGES } from "./constants";

// initialization of crowdin client
const { translationsApi } = new crowdin(credentialsConst);

/**
 * Build ankidroid.zip file on Crowdin server and download it
 */
export async function buildAndDownload() {
    try {
        // build
        console.log("Sending project build request...");
        const buildId = await translationsApi.buildProject(PROJECT_ID);
        console.log("Build request sent.");

        // run it for every 10 seconds
        const buildProgress = setInterval(async () => {
            console.log("Fetching build status...");
            const progress = await translationsApi.checkBuildStatus(
                PROJECT_ID,
                buildId.data.id,
            );
            console.log("Build progress ", progress.data.progress);

            // if project is built, then clear the interval and download the built project files
            if (progress.data.progress === 100 && progress.data.status === "finished") {
                clearInterval(buildProgress);
                console.log("ZIP Built.");

                // download
                console.log("Downloading Crowdin file");
                const downloadLink = await translationsApi.downloadTranslations(
                    PROJECT_ID,
                    buildId.data.id,
                );

                axios({
                    method: "get",
                    url: downloadLink.data.url,
                    responseType: "stream",
                }).then(function (response) {
                    response.data.pipe(fs.createWriteStream("ankidroid.zip"));
                });
            }
        }, 10_000);
    } catch (error) {
        console.error(error);
    }
}

async function ensureDirectory(directory: string) {
    await mkdir(directory, { recursive: true, mode: 0o700 });
    if (!(await lstat(directory)).isDirectory()) {
        throw new Error(`Expected a directory at ${directory}`);
    }
}

async function stageTranslations(source: string, staging: string, target: string) {
    await using reader = new ZipReader(new BlobReader(await fs.openAsBlob(source)));
    const entries = new Map(
        (await reader.getEntries()).map((entry) => [entry.filename, entry]),
    );
    const files: { staged: string; destination: string }[] = [];

    // Archive names are lookup keys. Only configured names become filesystem paths.
    for (const language of LANGUAGES) {
        for (const filename of I18N_FILES) {
            const key = `${language}/${filename}`;
            const entry = entries.get(key);
            if (!entry) continue;
            if (entry.directory || entry.symlink) {
                throw new Error(`Expected a regular translation file for ${key}`);
            }

            const staged = path.join(staging, String(files.length));
            await using file = await open(staged, "wx");
            const output = new WritableStream<Uint8Array>({
                write: (chunk) => file.writeFile(chunk),
            });
            await entry.getData(output, { checkSignature: true });
            files.push({ staged, destination: path.join(target, language, filename) });
        }
    }
    return files;
}

/** Extract the configured translation files from a Crowdin ZIP into the staging area. */
export async function extractZip(source: string, target: string) {
    await ensureDirectory(target);
    const staging = await mkdtemp(path.join(target, ".crowdin-"));
    try {
        const files = await stageTranslations(source, staging, target);
        // Validate the destination directories before replacing any complete files.
        for (const dir of new Set(
            files.map(({ destination }) => path.dirname(destination)),
        )) {
            await ensureDirectory(dir);
        }
        for (const { staged, destination } of files) {
            await rename(staged, destination);
        }
    } finally {
        await rm(staging, { recursive: true, force: true });
    }
    console.log("Extraction complete");
}

#!/usr/bin/env node
// Starts the native command of the platform this is installed on, with transparent win32-arm64 -> win32-x64 emulation fallback.
"use strict";
const { spawn } = require("node:child_process");
const fs = require("node:fs");
const path = require("node:path");

const platform = `${process.platform}-${process.arch}`;
const candidates = process.platform === "win32" && process.arch === "arm64"
    ? ["@micronaut-projects/cli-win32-arm64", "@micronaut-projects/cli-win32-x64"]
    : [`@micronaut-projects/cli-${platform}`];
const binaryName = process.platform === "win32" ? "micronaut.exe" : "micronaut";

let executable = null;
for (const pkg of candidates) {
    try {
        const description = require.resolve(`${pkg}/package.json`);
        const candidate = path.join(path.dirname(description), "bin", binaryName);
        if (fs.existsSync(candidate)) {
            executable = candidate;
            break;
        }
    } catch (ignored) {
        // Try remaining fallback candidate packages if available.
    }
}

if (!executable) {
    console.error(`micronaut: no command is packaged for ${platform}. Checked optional dependencies: ${candidates.join(", ")}.`);
    process.exit(9);
}

const command = spawn(executable, process.argv.slice(2), { stdio: "inherit" });
const signals = process.platform === "win32" ? ["SIGINT", "SIGTERM"] : ["SIGINT", "SIGTERM", "SIGHUP"];
const forward = (signal) => {
    try {
        command.kill(signal);
    } catch (ignored) {
        // Child may already be exiting.
    }
};
for (const signal of signals) {
    process.on(signal, forward);
}

let orphaned = null;
if (process.platform !== "win32") {
    const startedBy = process.ppid;
    orphaned = setInterval(() => {
        if (process.ppid !== startedBy) {
            clearInterval(orphaned);
            orphaned = null;
            forward("SIGTERM");
        }
    }, 500);
    orphaned.unref();
}

const cleanup = () => {
    if (orphaned) {
        clearInterval(orphaned);
        orphaned = null;
    }
    for (const signal of signals) {
        process.off(signal, forward);
    }
};

command.on("error", (error) => {
    cleanup();
    console.error(`micronaut: ${error.message}`);
    process.exit(10);
});

command.on("exit", (status, signal) => {
    cleanup();
    if (signal) {
        if (process.platform === "win32") {
            process.exit(1);
        }
        process.kill(process.pid, signal);
    } else {
        process.exit(status === null ? 1 : status);
    }
});

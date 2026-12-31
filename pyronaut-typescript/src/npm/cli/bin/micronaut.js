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
let described = null;
for (const pkg of candidates) {
    try {
        const description = require.resolve(`${pkg}/package.json`);
        const candidate = path.join(path.dirname(description), "bin", binaryName);
        if (fs.existsSync(candidate)) {
            executable = candidate;
            described = description;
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

// A command for Linux is linked against the glibc of the machine that built it, the oldest it runs with, which its
// package names. npm installs it on a machine with an older one all the same, where it could not start: that is said.
if (process.platform === "linux") {
    let minimum;
    try {
        minimum = JSON.parse(fs.readFileSync(described, "utf8")).micronaut?.glibc;
    } catch (ignored) {
        minimum = undefined;
    }
    let runtime;
    try {
        process.report.excludeNetwork = true;
        runtime = process.report.getReport().header.glibcVersionRuntime;
    } catch (ignored) {
        runtime = undefined;
    }
    if (typeof minimum === "string" && typeof runtime === "string" && olderVersion(runtime, minimum)) {
        console.error(`micronaut: the command for ${platform} needs glibc ${minimum} or newer, and this machine has glibc ${runtime}.`);
        process.exit(9);
    }
}

// Whether a version of dotted numbers is older than another
function olderVersion(version, than) {
    const left = version.split(".").map((part) => Number.parseInt(part, 10) || 0);
    const right = than.split(".").map((part) => Number.parseInt(part, 10) || 0);
    for (let i = 0; i < Math.max(left.length, right.length); i++) {
        const a = left[i] ?? 0;
        const b = right[i] ?? 0;
        if (a !== b) {
            return a < b;
        }
    }
    return false;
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

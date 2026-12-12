#!/usr/bin/env node
// Runs `npx @micronaut-projects/cli create ...` via `npm create micronaut <name>`.
"use strict";
const { spawn } = require("node:child_process");
const fs = require("node:fs");
const path = require("node:path");

let launcher;
try {
    const cliPkgJsonPath = require.resolve("@micronaut-projects/cli/package.json");
    const cliRoot = path.dirname(cliPkgJsonPath);
    const cliPkg = JSON.parse(fs.readFileSync(cliPkgJsonPath, "utf8"));
    const binRel = typeof cliPkg.bin === "string" ? cliPkg.bin : cliPkg.bin?.micronaut;
    if (!binRel) {
        throw new Error("missing bin entry in @micronaut-projects/cli/package.json");
    }
    launcher = path.resolve(cliRoot, binRel);
    const relative = path.relative(cliRoot, launcher);
    if (relative.startsWith("..") || path.isAbsolute(relative)) {
        throw new Error(`unsafe bin path in @micronaut-projects/cli: ${binRel}`);
    }
} catch (e) {
    console.error(`create-micronaut: the micronaut command is not installed with this package: ${e.message}`);
    process.exit(9);
}

const create = spawn(process.execPath, [launcher, "create", ...process.argv.slice(2)], { stdio: "inherit" });
const signals = process.platform === "win32" ? ["SIGINT", "SIGTERM"] : ["SIGINT", "SIGTERM", "SIGHUP"];
const forward = (signal) => {
    try {
        create.kill(signal);
    } catch (ignored) {
        // Child may already be exiting.
    }
};
for (const signal of signals) {
    process.on(signal, forward);
}

const cleanup = () => {
    for (const signal of signals) {
        process.off(signal, forward);
    }
};

create.on("error", (error) => {
    cleanup();
    console.error(`create-micronaut: ${error.message}`);
    process.exit(10);
});

create.on("exit", (status, signal) => {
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

#!/usr/bin/env node
// What `npm create micronaut <name>` runs: the create command of the micronaut command, which this package
// depends on. Everything else is that command's to do, so that a project is created by the release of the
// command it is then built with.
"use strict";
const { spawn } = require("node:child_process");

let launcher;
try {
    launcher = require.resolve("@micronaut-projects/cli/bin/micronaut.js");
} catch (e) {
    console.error("create-micronaut: the micronaut command is not installed with this package: " + e.message);
    process.exit(9);
}
const create = spawn(process.execPath, [launcher, "create", ...process.argv.slice(2)], { stdio: "inherit" });
for (const signal of ["SIGINT", "SIGTERM", "SIGHUP"]) {
    process.on(signal, () => create.kill(signal));
}
create.on("error", (error) => {
    console.error(`create-micronaut: ${error.message}`);
    process.exit(10);
});
create.on("exit", (status, signal) => {
    if (signal) {
        process.removeAllListeners(signal);
        process.kill(process.pid, signal);
    } else {
        process.exit(status === null ? 1 : status);
    }
});

#!/usr/bin/env node
// Starts the command of the platform this is installed on. npm runs no install script of a dependency, so the
// executable arrives as a package of its own for each platform, of which npm installs the one that fits.
"use strict";
const { spawn } = require("node:child_process");
const path = require("node:path");

const platform = `${process.platform}-${process.arch}`;
let executable;
try {
    const description = require.resolve(`@micronaut-projects/cli-${platform}/package.json`);
    executable = path.join(path.dirname(description), "bin", process.platform === "win32" ? "micronaut.exe" : "micronaut");
} catch (e) {
    console.error(`micronaut: no command is packaged for ${platform}. It is installed as the optional dependency @micronaut-projects/cli-${platform}.`);
    process.exit(9);
}
const command = spawn(executable, process.argv.slice(2), { stdio: "inherit" });
// what stops this process stops the command: npm, an editor and a process manager signal the script they started
for (const signal of ["SIGINT", "SIGTERM", "SIGHUP"]) {
    process.on(signal, () => command.kill(signal));
}
// And where nothing is signalled: npm that is stopped takes the shell of its script with it and leaves this
// process, which then has another parent. The command is ended with the one that started it.
const startedBy = process.ppid;
const orphaned = setInterval(() => {
    if (process.ppid !== startedBy) {
        clearInterval(orphaned);
        command.kill("SIGTERM");
    }
}, 500);
orphaned.unref();
command.on("error", (error) => {
    console.error(`micronaut: ${error.message}`);
    process.exit(10);
});
command.on("exit", (status, signal) => {
    if (signal) {
        process.removeAllListeners(signal);
        process.kill(process.pid, signal);
    } else {
        process.exit(status === null ? 1 : status);
    }
});

// A local npm registry serving `.tgz` archives from a directory for CI & integration testing.
//   node registry.mjs <directory of .tgz files> <port> [host name in tarball URLs]
import http from "node:http";
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { execFileSync } from "node:child_process";

const [directory, portArg, host = "localhost"] = process.argv.slice(2);
if (!directory || !portArg) {
    console.error("Usage: node registry.mjs <directory> <port> [public-host]");
    process.exit(2);
}
const port = Number(portArg);
const bindHost = process.env.REGISTRY_HOST || "127.0.0.1";

function compareSemver(a, b) {
    const parse = (v) => {
        const [core, pre] = v.split("-", 2);
        return { nums: core.split(".").map((n) => Number(n) || 0), pre: pre ?? "" };
    };
    const left = parse(a);
    const right = parse(b);
    for (let i = 0; i < 3; i++) {
        if (left.nums[i] !== right.nums[i]) {
            return left.nums[i] - right.nums[i];
        }
    }
    if (left.pre === right.pre) {
        return 0;
    }
    if (!left.pre) {
        return 1;
    }
    if (!right.pre) {
        return -1;
    }
    return left.pre.localeCompare(right.pre);
}

const packages = new Map();
const archives = new Map();

for (const file of fs.readdirSync(directory).filter((name) => name.endsWith(".tgz")).sort()) {
    const archive = path.join(directory, file);
    if (!fs.statSync(archive).isFile()) {
        continue;
    }
    const description = JSON.parse(execFileSync("tar", ["-xzOf", archive, "package/package.json"], { encoding: "utf8" }));
    const bytes = fs.readFileSync(archive);
    description.dist = {
        tarball: `http://${host}:${port}/-/archives/${encodeURIComponent(file)}`,
        shasum: crypto.createHash("sha1").update(bytes).digest("hex"),
        integrity: "sha512-" + crypto.createHash("sha512").update(bytes).digest("base64"),
    };
    archives.set(file, { path: archive, size: bytes.length });
    const known = packages.get(description.name) ?? { name: description.name, "dist-tags": {}, versions: {} };
    known.versions[description.version] = description;
    if (!known["dist-tags"].latest || compareSemver(description.version, known["dist-tags"].latest) > 0) {
        known["dist-tags"].latest = description.version;
    }
    packages.set(description.name, known);
}

http.createServer((request, response) => {
    if (request.method !== "GET" && request.method !== "HEAD") {
        response.writeHead(405, { "Content-Type": "application/json" });
        response.end(JSON.stringify({ error: "method not allowed" }));
        return;
    }
    let url;
    try {
        url = decodeURIComponent((request.url || "/").split("?")[0]);
    } catch {
        response.writeHead(400, { "Content-Type": "application/json" });
        response.end(JSON.stringify({ error: "invalid url encoding" }));
        return;
    }
    console.log(`${request.method} ${url}`);
    if (url.startsWith("/-/archives/")) {
        const name = url.slice("/-/archives/".length);
        const entry = !name.includes("/") && !name.includes("\\") ? archives.get(name) : null;
        if (entry) {
            response.writeHead(200, {
                "Content-Type": "application/octet-stream",
                "Content-Length": String(entry.size),
            });
            if (request.method === "HEAD") {
                response.end();
                return;
            }
            const stream = fs.createReadStream(entry.path);
            stream.on("error", () => response.destroy());
            stream.pipe(response);
            return;
        }
    }
    const known = packages.get(url.slice(1));
    if (known) {
        const body = JSON.stringify(known);
        response.writeHead(200, {
            "Content-Type": "application/json",
            "Content-Length": String(Buffer.byteLength(body)),
        });
        response.end(request.method === "HEAD" ? undefined : body);
        return;
    }
    const missing = JSON.stringify({ error: "not found" });
    response.writeHead(404, {
        "Content-Type": "application/json",
        "Content-Length": String(Buffer.byteLength(missing)),
    });
    response.end(request.method === "HEAD" ? undefined : missing);
}).listen(port, bindHost, () => console.log(`serving ${[...packages.keys()].join(", ")} on http://${bindHost}:${port}`));

// A registry of npm packages, as much of one as `npm install` asks of it: the description of a package with its
// versions, and the archive of a version. It serves the archives of a directory, as `npm pack` writes them.
//   node registry.mjs <directory of .tgz files> <port> [host name the archives are fetched by]
import http from "node:http";
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { execFileSync } from "node:child_process";

const [directory, port, host = "localhost"] = process.argv.slice(2);
const packages = new Map();
for (const file of fs.readdirSync(directory).filter((name) => name.endsWith(".tgz"))) {
    const archive = path.join(directory, file);
    const description = JSON.parse(execFileSync("tar", ["-xzOf", archive, "package/package.json"], { encoding: "utf8" }));
    const bytes = fs.readFileSync(archive);
    description.dist = {
        tarball: `http://${host}:${port}/-/archives/${file}`,
        shasum: crypto.createHash("sha1").update(bytes).digest("hex"),
        integrity: "sha512-" + crypto.createHash("sha512").update(bytes).digest("base64"),
    };
    const known = packages.get(description.name) ?? { name: description.name, "dist-tags": {}, versions: {} };
    known.versions[description.version] = description;
    known["dist-tags"].latest = description.version;
    packages.set(description.name, known);
}
http.createServer((request, response) => {
    const url = decodeURIComponent(request.url.split("?")[0]);
    console.log(`${request.method} ${url}`);
    if (url.startsWith("/-/archives/")) {
        const file = path.join(directory, path.basename(url));
        if (fs.existsSync(file)) {
            response.writeHead(200, { "Content-Type": "application/octet-stream" });
            fs.createReadStream(file).pipe(response);
            return;
        }
    }
    const known = packages.get(url.slice(1));
    if (known) {
        response.writeHead(200, { "Content-Type": "application/json" });
        response.end(JSON.stringify(known));
        return;
    }
    response.writeHead(404, { "Content-Type": "application/json" });
    response.end(JSON.stringify({ error: "not found" }));
}).listen(Number(port), "0.0.0.0", () => console.log(`serving ${[...packages.keys()].join(", ")} on ${port}`));

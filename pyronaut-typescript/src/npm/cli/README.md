# @micronaut-projects/cli

The `micronaut` CLI for building, running, developing, and testing Micronaut applications written in TypeScript.

## Quick start

```bash
npm create micronaut my-app
cd my-app
npm install
npm run dev
```

Or add to an existing TypeScript project:

```bash
npm install --save-dev @micronaut-projects/cli
npx micronaut --help
```

## Supported platforms

Native platform binaries are published via optional dependencies for:

- `linux-x64` (glibc 2.35 or newer, as on Ubuntu 22.04 and Debian 12)
- `linux-arm64` (glibc 2.35 or newer, as on Ubuntu 22.04 and Debian 12)
- `darwin-arm64` (Apple Silicon)
- `win32-x64` (also used on `win32-arm64` via Windows x64 emulation)

Requires Node.js >= 20 and Java 25 (automatically provisioned on first use if absent).

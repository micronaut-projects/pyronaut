import { Micronaut } from "java:io.micronaut.runtime";

export default function main(args: string[]): void {
    console.log(`main.ts: ${args.length} argument(s)`);
    Micronaut.build(...args).banner(false).start();
}

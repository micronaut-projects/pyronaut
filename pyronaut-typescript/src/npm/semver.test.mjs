// node --test pyronaut-typescript/src/npm/semver.test.mjs
import test from "node:test";
import assert from "node:assert/strict";
import { compareSemver } from "./semver.mjs";

test("prerelease numbers rank by value, not as text", () => {
    assert.ok(compareSemver("1.0.0-rc.10", "1.0.0-rc.2") > 0);
    assert.ok(compareSemver("1.0.0-rc.2", "1.0.0-rc.10") < 0);
});

test("the order of the SemVer specification", () => {
    const ordered = ["1.0.0-alpha", "1.0.0-alpha.1", "1.0.0-alpha.beta", "1.0.0-beta", "1.0.0-beta.2", "1.0.0-beta.11",
        "1.0.0-rc.1", "1.0.0", "1.0.1", "1.1.0", "2.0.0"];
    for (let i = 1; i < ordered.length; i++) {
        assert.ok(compareSemver(ordered[i - 1], ordered[i]) < 0, `${ordered[i - 1]} < ${ordered[i]}`);
        assert.ok(compareSemver(ordered[i], ordered[i - 1]) > 0, `${ordered[i]} > ${ordered[i - 1]}`);
    }
    assert.equal(compareSemver("1.0.0+build.1", "1.0.0+build.2"), 0);
});

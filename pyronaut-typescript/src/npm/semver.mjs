// SemVer 2.0.0 precedence of two versions, for the local npm registry of the tests: a negative number where the
// first is older, a positive one where it is newer, zero where they rank the same. Build metadata does not count.
export function compareSemver(a, b) {
    const parse = (version) => {
        const withoutBuild = version.split("+", 1)[0];
        const dash = withoutBuild.indexOf("-");
        const core = dash < 0 ? withoutBuild : withoutBuild.slice(0, dash);
        const pre = dash < 0 ? [] : withoutBuild.slice(dash + 1).split(".");
        return { nums: core.split("."), pre };
    };
    // two runs of decimal digits by value, without a Number that loses digits past 2^53: the longer is larger, and
    // of the same length the text decides
    const compareDigits = (l, r) => {
        const ls = l.replace(/^0+(?=.)/, "");
        const rs = r.replace(/^0+(?=.)/, "");
        if (ls.length !== rs.length) {
            return ls.length - rs.length;
        }
        return ls < rs ? -1 : ls > rs ? 1 : 0;
    };
    const left = parse(a);
    const right = parse(b);
    for (let i = 0; i < 3; i++) {
        const l = /^[0-9]+$/.test(left.nums[i] ?? "") ? left.nums[i] : "0";
        const r = /^[0-9]+$/.test(right.nums[i] ?? "") ? right.nums[i] : "0";
        const order = compareDigits(l, r);
        if (order !== 0) {
            return order;
        }
    }
    // a release ranks above its prereleases
    if (left.pre.length === 0 || right.pre.length === 0) {
        return right.pre.length - left.pre.length;
    }
    const numeric = /^(0|[1-9][0-9]*)$/;
    for (let i = 0; i < Math.min(left.pre.length, right.pre.length); i++) {
        const l = left.pre[i];
        const r = right.pre[i];
        if (l === r) {
            continue;
        }
        const ln = numeric.test(l);
        const rn = numeric.test(r);
        if (ln && rn) {
            return compareDigits(l, r);
        }
        if (ln !== rn) {
            // numeric identifiers rank below alphanumeric ones
            return ln ? -1 : 1;
        }
        return l < r ? -1 : 1;
    }
    return left.pre.length - right.pre.length;
}

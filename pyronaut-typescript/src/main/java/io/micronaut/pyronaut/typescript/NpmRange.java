/*
 * Copyright 2017-2026 original authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.micronaut.pyronaut.typescript;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A range of versions as npm reads one in the dependencies of {@code package.json}: sets of comparators joined by
 * {@code ||}, each a hyphen range or comparators joined by spaces, a comparator being a version, a version with
 * {@code <}, {@code <=}, {@code >}, {@code >=} or {@code =}, a tilde or caret range, or a version some of whose parts
 * are {@code x}, {@code X} or {@code *}. A version with a prerelease is in a range only where a comparator of the
 * set names a prerelease of the same major, minor and patch version, as npm has it.
 *
 * <p>What npm installs by other means, a tag, a path, a URL, a Git repository, an alias or a workspace, is no range
 * this reads.</p>
 */
final class NpmRange {

    // identifiers joined by dots, read as one run of their characters that identifiers() checks has no empty one: a
    // repeated group of the expression would recurse once for each identifier
    private static final String IDENTIFIERS = "[0-9A-Za-z.-]++";
    private static final Pattern VERSION = Pattern.compile("v?(\\d+)\\.(\\d+)\\.(\\d+)(?:-(" + IDENTIFIERS + "))?(?:\\+(" + IDENTIFIERS + "))?");
    private static final Pattern PARTIAL = Pattern.compile("v?(\\d+|[xX*])(?:\\.(\\d+|[xX*])(?:\\.(\\d+|[xX*])(?:-(" + IDENTIFIERS + "))?(?:\\+(" + IDENTIFIERS + "))?)?)?");
    private static final Pattern OPERATOR = Pattern.compile("^(<=|>=|<|>|=|~>|~|\\^)");
    private static final Pattern HYPHEN = Pattern.compile("(\\S+)\\s+-\\s+(\\S+)");
    private static final Pattern SPACED_OPERATOR = Pattern.compile("(<=|>=|<|>|=|~>|~|\\^)\\s+");
    // what npm reads between an operator and its version, as in ^=1.2.3 and >=v1.2
    private static final Pattern PLAIN = Pattern.compile("^[v=]*");

    private final List<List<Comparator>> sets;

    private NpmRange(List<List<Comparator>> sets) {
        this.sets = sets;
    }

    // whether a prerelease or build metadata, where there is one, is identifiers joined by dots, none of them empty
    private static boolean identifiers(String text) {
        return text == null || !(text.startsWith(".") || text.endsWith(".") || text.contains(".."));
    }

    /**
     * @param range a range of versions, as a dependency of {@code package.json} names one
     * @return the range, or nothing where it is none npm reads as a range of versions
     */
    static Optional<NpmRange> parse(String range) {
        if (range == null) {
            return Optional.empty();
        }
        List<List<Comparator>> sets = new ArrayList<>();
        for (String set : range.split("\\|\\|", -1)) {
            List<Comparator> comparators = comparators(set.trim());
            if (comparators == null) {
                return Optional.empty();
            }
            sets.add(comparators);
        }
        return Optional.of(new NpmRange(List.copyOf(sets)));
    }

    /**
     * @param version a version an npm package is installed in
     * @return whether the version is in the range, or nothing where it is no version npm would install
     */
    Optional<Boolean> includes(String version) {
        return Version.parse(version).map(installed -> sets.stream().anyMatch(set -> includes(set, installed)));
    }

    /**
     * @param version a version an npm package is installed in
     * @return whether the version is in the range, a prerelease as any other version, as npm matches the key of an
     *     override: or nothing where it is no version npm would install
     */
    Optional<Boolean> includesWithPrereleases(String version) {
        return Version.parse(version).map(installed -> sets.stream().anyMatch(set -> set.stream().allMatch(comparator -> comparator.test(installed))));
    }

    private static boolean includes(List<Comparator> set, Version version) {
        if (!set.stream().allMatch(comparator -> comparator.test(version))) {
            return false;
        }
        // a prerelease is in a range that names a prerelease of its version and in no other
        return version.prerelease().isEmpty() || set.stream()
            .map(Comparator::version)
            .anyMatch(named -> !named.prerelease().isEmpty() && named.major() == version.major() && named.minor() == version.minor() && named.patch() == version.patch());
    }

    // The comparators of a set, none for one that accepts any version, or null where the set is no range
    private static List<Comparator> comparators(String set) {
        Matcher hyphen = HYPHEN.matcher(set);
        if (hyphen.matches()) {
            Partial from = Partial.parse(PLAIN.matcher(hyphen.group(1)).replaceFirst(""));
            Partial to = Partial.parse(PLAIN.matcher(hyphen.group(2)).replaceFirst(""));
            return from == null || to == null ? null : hyphen(from, to);
        }
        List<Comparator> comparators = new ArrayList<>();
        String joined = SPACED_OPERATOR.matcher(set).replaceAll("$1");
        if (joined.isEmpty()) {
            return comparators;
        }
        for (String token : joined.split("\\s+")) {
            Matcher operator = OPERATOR.matcher(token);
            String op = operator.find() ? operator.group(1) : "";
            Partial partial = Partial.parse(PLAIN.matcher(token.substring(op.length())).replaceFirst(""));
            if (partial == null) {
                return null;
            }
            switch (op) {
                case "~", "~>" -> comparators.addAll(tilde(partial));
                case "^" -> comparators.addAll(caret(partial));
                default -> comparators.addAll(primitive(op, partial));
            }
        }
        return comparators;
    }

    // 1.2.3, =1.2, >1, <=1.2.x and the like
    private static List<Comparator> primitive(String op, Partial p) {
        if (p.major() == null) {
            // more or less than any version is none, and at least or at most any version is any
            return op.equals("<") || op.equals(">") ? List.of(new Comparator("<", new Version(0, 0, 0, "0"))) : List.of();
        }
        if (p.complete()) {
            return List.of(new Comparator(op.isEmpty() ? "=" : op, p.version()));
        }
        long major = p.major();
        long minor = p.minor() == null ? 0 : p.minor();
        return switch (op) {
            case ">" -> List.of(new Comparator(">=", p.minor() == null ? new Version(major + 1, 0, 0, "") : new Version(major, minor + 1, 0, "")));
            case ">=" -> List.of(new Comparator(">=", new Version(major, minor, 0, "")));
            case "<" -> List.of(new Comparator("<", new Version(major, minor, 0, "0")));
            case "<=" -> List.of(new Comparator("<", next(p)));
            default -> List.of(new Comparator(">=", new Version(major, minor, 0, "")), new Comparator("<", next(p)));
        };
    }

    // ~1.2.3 is at least 1.2.3 and below 1.3.0; ~1 is any 1.x
    private static List<Comparator> tilde(Partial p) {
        if (p.major() == null) {
            return List.of();
        }
        if (!p.complete()) {
            return primitive("", p);
        }
        return List.of(new Comparator(">=", p.version()), new Comparator("<", new Version(p.major(), p.minor() + 1, 0, "0")));
    }

    // ^1.2.3 is any 1.x from 1.2.3; below 1.0.0 the first part that is not 0 is the one that stays
    private static List<Comparator> caret(Partial p) {
        if (p.major() == null) {
            return List.of();
        }
        long major = p.major();
        if (p.minor() == null) {
            return primitive("", p);
        }
        long minor = p.minor();
        if (p.patch() == null) {
            Version below = major == 0 ? new Version(0, minor + 1, 0, "0") : new Version(major + 1, 0, 0, "0");
            return List.of(new Comparator(">=", new Version(major, minor, 0, "")), new Comparator("<", below));
        }
        Version below;
        if (major != 0) {
            below = new Version(major + 1, 0, 0, "0");
        } else if (minor != 0) {
            below = new Version(0, minor + 1, 0, "0");
        } else {
            below = new Version(0, 0, p.patch() + 1, "0");
        }
        return List.of(new Comparator(">=", p.version()), new Comparator("<", below));
    }

    // 1.2.3 - 2.3.4 is at least the one and at most the other; a part left out of the second is any
    private static List<Comparator> hyphen(Partial from, Partial to) {
        List<Comparator> comparators = new ArrayList<>();
        if (from.major() != null) {
            comparators.add(new Comparator(">=", from.complete() ? from.version()
                : new Version(from.major(), from.minor() == null ? 0 : from.minor(), 0, "")));
        }
        if (to.major() != null) {
            comparators.add(to.complete() ? new Comparator("<=", to.version()) : new Comparator("<", next(to)));
        }
        return comparators;
    }

    // The first version past those a partial version names: 1.2 is below 1.3.0, 1 below 2.0.0, prereleases too
    private static Version next(Partial p) {
        return p.minor() == null ? new Version(p.major() + 1, 0, 0, "0") : new Version(p.major(), p.minor() + 1, 0, "0");
    }

    /**
     * A version some of whose parts may be any: those after the first that is are.
     *
     * @param major      the major version, or null for any
     * @param minor      the minor version, or null for any
     * @param patch      the patch version, or null for any
     * @param prerelease the prerelease, empty for none
     */
    private record Partial(Long major, Long minor, Long patch, String prerelease) {

        static Partial parse(String text) {
            Matcher matcher = PARTIAL.matcher(text);
            if (!matcher.matches() || !identifiers(matcher.group(4)) || !identifiers(matcher.group(5))) {
                return null;
            }
            try {
                Long major = part(matcher.group(1));
                Long minor = major == null ? null : part(matcher.group(2));
                Long patch = minor == null ? null : part(matcher.group(3));
                return new Partial(major, minor, patch, patch == null || matcher.group(4) == null ? "" : matcher.group(4));
            } catch (NumberFormatException _) {
                return null;
            }
        }

        private static Long part(String text) {
            return text == null || text.equals("x") || text.equals("X") || text.equals("*") ? null : Long.parseLong(text);
        }

        boolean complete() {
            return patch != null;
        }

        Version version() {
            return new Version(major, minor, patch, prerelease);
        }
    }

    /**
     * @param op      how a version is compared with the one named: {@code <}, {@code <=}, {@code >}, {@code >=} or
     *                {@code =}
     * @param version the version named
     */
    private record Comparator(String op, Version version) {

        boolean test(Version other) {
            int compared = other.compareTo(version);
            return switch (op) {
                case "<" -> compared < 0;
                case "<=" -> compared <= 0;
                case ">" -> compared > 0;
                case ">=" -> compared >= 0;
                default -> compared == 0;
            };
        }
    }

    /**
     * A version of an npm package, ranked as semantic versioning ranks versions: build metadata does not count.
     *
     * @param major      the major version
     * @param minor      the minor version
     * @param patch      the patch version
     * @param prerelease the prerelease, empty for a release
     */
    record Version(long major, long minor, long patch, String prerelease) implements Comparable<Version> {

        /**
         * @param text a version
         * @return the version, or nothing where the text is none
         */
        static Optional<Version> parse(String text) {
            Matcher matcher = text == null ? null : VERSION.matcher(text.trim());
            if (matcher == null || !matcher.matches() || !identifiers(matcher.group(4)) || !identifiers(matcher.group(5))) {
                return Optional.empty();
            }
            try {
                return Optional.of(new Version(Long.parseLong(matcher.group(1)), Long.parseLong(matcher.group(2)), Long.parseLong(matcher.group(3)),
                    matcher.group(4) == null ? "" : matcher.group(4)));
            } catch (NumberFormatException _) {
                return Optional.empty();
            }
        }

        @Override
        public int compareTo(Version other) {
            int compared = Long.compare(major, other.major);
            if (compared == 0) {
                compared = Long.compare(minor, other.minor);
            }
            if (compared == 0) {
                compared = Long.compare(patch, other.patch);
            }
            if (compared != 0 || prerelease.equals(other.prerelease)) {
                return compared;
            }
            // a release is after its prereleases
            if (prerelease.isEmpty() || other.prerelease.isEmpty()) {
                return prerelease.isEmpty() ? 1 : -1;
            }
            String[] ours = prerelease.split("\\.");
            String[] theirs = other.prerelease.split("\\.");
            for (int i = 0; i < Math.min(ours.length, theirs.length); i++) {
                compared = identifier(ours[i], theirs[i]);
                if (compared != 0) {
                    return compared;
                }
            }
            return Integer.compare(ours.length, theirs.length);
        }

        // Numbers by their value and before words, words by their characters
        private static int identifier(String ours, String theirs) {
            boolean ourNumber = ours.chars().allMatch(Character::isDigit);
            boolean theirNumber = theirs.chars().allMatch(Character::isDigit);
            if (ourNumber && theirNumber) {
                String a = ours.replaceFirst("^0+(?=.)", "");
                String b = theirs.replaceFirst("^0+(?=.)", "");
                return a.length() != b.length() ? Integer.compare(a.length(), b.length()) : a.compareTo(b);
            }
            if (ourNumber != theirNumber) {
                return ourNumber ? -1 : 1;
            }
            return ours.compareTo(theirs);
        }
    }
}

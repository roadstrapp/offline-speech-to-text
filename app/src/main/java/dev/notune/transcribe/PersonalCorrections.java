package dev.notune.transcribe;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.charset.CharacterCodingException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Bounded, app-private exact corrections applied after recognition. */
final class PersonalCorrections {
    static final String FILE_NAME = "personal_corrections";
    static final String DISABLED_FILE_NAME = "personal_corrections_disabled";
    static final int MAX_RULES = 32_768;
    static final int MAX_SIDE_CODE_POINTS = 80;
    static final int MAX_FILE_BYTES = 384 * 1024;

    enum Problem {
        TOO_MANY_RULES,
        MISSING_SEPARATOR,
        EMPTY_SIDE,
        SIDE_TOO_LONG,
        FILE_TOO_LARGE,
        INVALID_CONTROL,
        AMBIGUOUS_SOURCE,
        NUMBER_MISMATCH
    }

    static final class InvalidCorrectionsException extends Exception {
        final Problem problem;

        InvalidCorrectionsException(Problem problem) {
            super(problem.name());
            this.problem = problem;
        }
    }

    static final class Rule {
        final String heard;
        final String written;
        final boolean inactive;

        Rule(String heard, String written) {
            this(heard, written, false);
        }

        private Rule(String heard, String written, boolean inactive) {
            this.heard = heard;
            this.written = written;
            this.inactive = inactive;
        }
    }

    static final class Group {
        final String written;
        final List<String> heard;
        final boolean hasInactiveRules;

        Group(String written, List<String> heard, boolean hasInactiveRules) {
            this.written = written;
            this.heard = Collections.unmodifiableList(heard);
            this.hasInactiveRules = hasInactiveRules;
        }
    }

    static final class Parsed {
        final List<Rule> rules;
        final String storedText;

        Parsed(List<Rule> rules, String storedText) {
            this.rules = Collections.unmodifiableList(rules);
            this.storedText = storedText;
        }
    }

    private PersonalCorrections() {}

    static List<Group> groups(List<Rule> rules) {
        Map<String, List<String>> byWritten = new LinkedHashMap<>();
        Set<String> inactiveTargets = new HashSet<>();
        for (Rule rule : rules) {
            byWritten.computeIfAbsent(rule.written, ignored -> new ArrayList<>()).add(rule.heard);
            if (rule.inactive) inactiveTargets.add(rule.written);
        }
        List<Group> groups = new ArrayList<>(byWritten.size());
        byWritten.forEach((written, heard) ->
                groups.add(new Group(written, heard, inactiveTargets.contains(written))));
        return groups;
    }

    static List<Rule> editGroup(List<Rule> rules, String previousWritten, String heardLines,
            String written) throws InvalidCorrectionsException {
        List<Rule> edited = new ArrayList<>();
        int insertion = -1;
        for (Rule rule : rules) {
            if (rule.written.equals(previousWritten)) {
                if (insertion < 0) insertion = edited.size();
            } else {
                edited.add(rule);
            }
        }
        List<Rule> replacements = new ArrayList<>();
        for (String line : heardLines.split("\\r\\n|\\n|\\r", -1)) {
            if (line.trim().isEmpty()) continue;
            if (edited.size() + replacements.size() == MAX_RULES) {
                throw new InvalidCorrectionsException(Problem.TOO_MANY_RULES);
            }
            replacements.add(new Rule(line, written));
        }
        if (replacements.isEmpty()) throw new InvalidCorrectionsException(Problem.EMPTY_SIDE);
        edited.addAll(insertion < 0 ? edited.size() : insertion, replacements);
        return edited;
    }

    static Parsed parse(String raw) throws InvalidCorrectionsException {
        return parse(raw, false);
    }

    private static Parsed parse(String raw, boolean readingStoredRules)
            throws InvalidCorrectionsException {
        String input = raw == null ? "" : raw;
        List<Rule> pairs = new ArrayList<>();
        for (String line : input.split("\\r\\n|\\n|\\r", -1)) {
            if (containsUnsafeCharacter(line)) {
                throw new InvalidCorrectionsException(Problem.INVALID_CONTROL);
            }
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            int separator = trimmed.indexOf("=>");
            if (separator < 0 || trimmed.indexOf("=>", separator + 2) >= 0) {
                throw new InvalidCorrectionsException(Problem.MISSING_SEPARATOR);
            }
            if (pairs.size() == MAX_RULES) {
                throw new InvalidCorrectionsException(Problem.TOO_MANY_RULES);
            }
            pairs.add(new Rule(
                    trimmed.substring(0, separator),
                    trimmed.substring(separator + 2)));
        }
        return fromPairs(pairs, readingStoredRules, Collections.emptyMap());
    }

    /** Validates UI-owned pairs without exposing the on-disk separator to users. */
    static Parsed fromPairs(List<Rule> pairs) throws InvalidCorrectionsException {
        return fromPairs(pairs, false, Collections.emptyMap());
    }

    private static Parsed fromPairs(List<Rule> pairs, boolean readingStoredRules,
            Map<String, String> storedInactiveRules) throws InvalidCorrectionsException {
        List<Rule> rules = new ArrayList<>();
        Set<String> sources = new HashSet<>();
        List<Rule> input = pairs == null ? Collections.emptyList() : pairs;
        if (input.size() > MAX_RULES) {
            throw new InvalidCorrectionsException(Problem.TOO_MANY_RULES);
        }
        for (Rule pair : input) {
            if (pair == null) {
                throw new InvalidCorrectionsException(Problem.EMPTY_SIDE);
            }
            String heard = DictionaryText.normalize(pair.heard);
            String written = DictionaryText.normalize(pair.written);
            if (heard.isEmpty() || written.isEmpty()) {
                throw new InvalidCorrectionsException(Problem.EMPTY_SIDE);
            }
            if (heard.contains("=>") || written.contains("=>")) {
                throw new InvalidCorrectionsException(Problem.MISSING_SEPARATOR);
            }
            if (heard.codePointCount(0, heard.length()) > MAX_SIDE_CODE_POINTS
                    || written.codePointCount(0, written.length()) > MAX_SIDE_CODE_POINTS) {
                throw new InvalidCorrectionsException(Problem.SIDE_TOO_LONG);
            }
            if (containsUnsafeCharacter(heard) || containsUnsafeCharacter(written)) {
                throw new InvalidCorrectionsException(Problem.INVALID_CONTROL);
            }
            String sourceKey = heard.toLowerCase(Locale.ROOT);
            if (!sources.add(sourceKey)) {
                throw new InvalidCorrectionsException(Problem.AMBIGUOUS_SOURCE);
            }
            Problem inactiveReason = isBlankSide(heard) || isBlankSide(written)
                    ? Problem.EMPTY_SIDE
                    : !numbers(heard).equals(numbers(written)) ? Problem.NUMBER_MISMATCH : null;
            if (inactiveReason != null && !readingStoredRules
                    && !written.equals(storedInactiveRules.get(heard))) {
                throw new InvalidCorrectionsException(inactiveReason);
            }
            rules.add(new Rule(heard, written, inactiveReason != null));
        }

        StringBuilder stored = new StringBuilder();
        for (Rule rule : rules) {
            stored.append(rule.heard).append(" => ").append(rule.written).append('\n');
        }
        String storedText = stored.toString();
        if (storedText.getBytes(StandardCharsets.UTF_8).length > MAX_FILE_BYTES) {
            throw new InvalidCorrectionsException(Problem.FILE_TOO_LARGE);
        }
        return new Parsed(rules, storedText);
    }

    static Parsed read(File filesDir) throws IOException, InvalidCorrectionsException {
        File file = new File(filesDir, FILE_NAME);
        if (!file.isFile()) return parse("");
        if (file.length() > MAX_FILE_BYTES) {
            throw new InvalidCorrectionsException(Problem.FILE_TOO_LARGE);
        }
        return parse(DictionaryFiles.read(file, MAX_FILE_BYTES), true);
    }

    static Parsed write(File filesDir, String raw)
            throws IOException, InvalidCorrectionsException {
        Parsed parsed = parse(raw);
        DictionaryFiles.write(filesDir, FILE_NAME, parsed.storedText);
        return parsed;
    }

    static Parsed writePairs(File filesDir, List<Rule> pairs)
            throws IOException, InvalidCorrectionsException {
        Parsed parsed;
        try {
            parsed = fromPairs(pairs);
        } catch (InvalidCorrectionsException failure) {
            if (failure.problem != Problem.NUMBER_MISMATCH && failure.problem != Problem.EMPTY_SIDE) {
                throw failure;
            }
            // Only unchanged inactive rows from the current file qualify.
            Map<String, String> storedInactiveRules = new LinkedHashMap<>();
            try {
                for (Rule rule : read(filesDir).rules) {
                    if (rule.inactive) storedInactiveRules.put(rule.heard, rule.written);
                }
            } catch (InvalidCorrectionsException | CharacterCodingException ignored) {
                throw failure;
            }
            if (storedInactiveRules.isEmpty()) throw failure;
            parsed = fromPairs(pairs, false, storedInactiveRules);
        }
        DictionaryFiles.write(filesDir, FILE_NAME, parsed.storedText);
        return parsed;
    }

    static void addConfirmed(File filesDir, Rule confirmed)
            throws IOException, InvalidCorrectionsException {
        List<Rule> rules = new ArrayList<>(read(filesDir).rules);
        for (Rule existing : rules) {
            if (existing.heard.equals(confirmed.heard)
                    && existing.written.equals(confirmed.written)) return;
        }
        rules.add(confirmed);
        // The existing validator rejects a source already assigned to a
        // different spelling. Saving a suggestion never replaces a rule.
        writePairs(filesDir, rules);
    }

    static boolean isEnabled(File filesDir) {
        return !new File(filesDir, DISABLED_FILE_NAME).isFile();
    }

    static void setEnabled(File filesDir, boolean enabled) throws IOException {
        if (enabled) {
            Files.deleteIfExists(new File(filesDir, DISABLED_FILE_NAME).toPath());
        } else {
            DictionaryFiles.write(filesDir, DISABLED_FILE_NAME, "1\n");
        }
    }

    private static boolean containsUnsafeCharacter(String value) {
        for (int offset = 0; offset < value.length();) {
            int codePoint = value.codePointAt(offset);
            offset += Character.charCount(codePoint);
            if ((codePoint >= 0xD800 && codePoint <= 0xDFFF) || Character.isISOControl(codePoint)
                    || codePoint == '"' || codePoint == '\''
                    || codePoint == 0x2018 || codePoint == 0x2019
                    || codePoint == 0x201C || codePoint == 0x201D) {
                return true;
            }
        }
        return false;
    }

    private static boolean isBlankSide(String value) {
        // Normalization has already collapsed other spaces and controls are rejected.
        for (int index = 0; index < value.length(); index++) {
            if (!Character.isSpaceChar(value.charAt(index))) return false;
        }
        return true;
    }

    private static String numbers(String value) {
        StringBuilder result = new StringBuilder();
        for (int offset = 0; offset < value.length();) {
            int codePoint = value.codePointAt(offset);
            offset += Character.charCount(codePoint);
            int category = Character.getType(codePoint);
            if (category == Character.DECIMAL_DIGIT_NUMBER
                    || category == Character.LETTER_NUMBER || category == Character.OTHER_NUMBER) {
                result.appendCodePoint(codePoint);
            }
        }
        return result.toString();
    }
}

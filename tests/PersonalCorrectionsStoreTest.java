package dev.notune.transcribe;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

public final class PersonalCorrectionsStoreTest {
    public static void main(String[] args) throws Exception {
        rulesAreNormalizedAndExplicit();
        pairsAreValidatedWithoutUserSyntax();
        normalizationPreservesExistingWhitespaceRules();
        unsafeAmbiguousAndNumericChangesAreRejected();
        defaultOnAndExplicitOffPersistIndependentlyOfRules();
        malformedUtf8IsRejectedWithoutChangingRules();
        legacyRowsCanBeEditedAsOneGroup();
        legacyNonbreakingOnlySidesCanBeEditedOrRemoved();
        legacyNumberMismatchesCanBeRepairedWithoutLosingOtherRules();
        limitsCountEveryAliasAndBoundFileSize();
    }

    private static void normalizationPreservesExistingWhitespaceRules() throws Exception {
        String heard = " \te\u0301clair\u2003 name\t ";
        CustomTerms.Parsed terms = CustomTerms.parse(heard + "\nwhite\u00A0noise");
        assertEquals("éclair name\nwhite\u00A0noise\n", terms.storedText,
                "NFC and Java whitespace rules preserve non-breaking spaces");
        PersonalCorrections.Parsed corrections = PersonalCorrections.fromPairs(Arrays.asList(
                new PersonalCorrections.Rule(heard, "Éclair Name")));
        assertEquals("éclair name => Éclair Name\n", corrections.storedText,
                "both editors share the same canonical entry text");
        PersonalCorrections.Parsed nonbreaking = PersonalCorrections.parse(
                "cedar field => CedarField\ncedar\u00A0field => Cedar\u202FField\n");
        assertEquals(2, nonbreaking.rules.size(), "nonbreaking spaces are distinct");
        assertEquals("cedar field => CedarField\ncedar\u00A0field => Cedar\u202FField\n",
                nonbreaking.storedText, "nonbreaking spaces survive storage");
        assertProblem(PersonalCorrections.Problem.INVALID_CONTROL, "éclair\tname => Éclair Name");
    }

    private static void malformedUtf8IsRejectedWithoutChangingRules() throws Exception {
        Path root = Files.createTempDirectory("ostt-corrections-corrupt");
        Path file = root.resolve(PersonalCorrections.FILE_NAME);
        byte[] corrupt = {(byte) 0xFF};
        PersonalCorrections.setEnabled(root.toFile(), true);
        Files.write(file, corrupt);
        try {
            PersonalCorrections.read(root.toFile());
            throw new AssertionError("malformed correction UTF-8 accepted");
        } catch (java.io.IOException expected) {}
        assertEquals(true, PersonalCorrections.isEnabled(root.toFile()),
                "reading corrupt rules does not change the setting");
        assertEquals(true, Arrays.equals(corrupt, Files.readAllBytes(file)), "corrupt rules retained");
        assertPairProblem(PersonalCorrections.Problem.INVALID_CONTROL, "source", "bad\uD800");
        PersonalCorrections.writePairs(root.toFile(), List.of(
                new PersonalCorrections.Rule("cedar field", "CedarField")));
        assertEquals("cedar field => CedarField\n", Files.readString(file),
                "a valid replacement can recover a corrupt store");
        assertEquals(true, PersonalCorrections.isEnabled(root.toFile()),
                "recovery preserves enabled corrections");
        Files.delete(file);
        Files.delete(root);
    }

    private static void pairsAreValidatedWithoutUserSyntax() throws Exception {
        PersonalCorrections.Parsed parsed = PersonalCorrections.fromPairs(Arrays.asList(
                new PersonalCorrections.Rule("  marmot   protocol ", "Marmot Protocol"),
                new PersonalCorrections.Rule("e\u0301clair", "Éclair")));
        assertEquals(2, parsed.rules.size(), "pair count");
        assertEquals("marmot protocol => Marmot Protocol\néclair => Éclair\n",
                parsed.storedText, "pair UI keeps canonical compatible storage");
        assertPairProblem(PersonalCorrections.Problem.EMPTY_SIDE, "marmot", "");
        assertPairProblem(PersonalCorrections.Problem.EMPTY_SIDE, "cedar", " \u2003 ");
        assertPairProblem(PersonalCorrections.Problem.MISSING_SEPARATOR, "a => b", "c");
    }

    private static void rulesAreNormalizedAndExplicit() throws Exception {
        PersonalCorrections.Parsed parsed = PersonalCorrections.parse(
                "  marmot   protocol => Marmot Protocol  \n"
                        + "e\u0301clair => Éclair\n");
        assertEquals(2, parsed.rules.size(), "rule count");
        assertEquals("marmot protocol => Marmot Protocol\néclair => Éclair\n",
                parsed.storedText, "canonical stored form");
    }

    private static void unsafeAmbiguousAndNumericChangesAreRejected() throws Exception {
        assertProblem(PersonalCorrections.Problem.MISSING_SEPARATOR, "marmot protocol");
        assertProblem(PersonalCorrections.Problem.MISSING_SEPARATOR, "a => b => c");
        assertProblem(PersonalCorrections.Problem.EMPTY_SIDE, " => Marmot");
        assertProblem(PersonalCorrections.Problem.INVALID_CONTROL, "safe => unsafe\u0001");
        assertProblem(PersonalCorrections.Problem.INVALID_CONTROL, "quote => \"quote\"");
        assertProblem(PersonalCorrections.Problem.AMBIGUOUS_SOURCE,
                "marmot => Marmot\nMARMOT => another");
        assertProblem(PersonalCorrections.Problem.NUMBER_MISMATCH, "nip 46 => NIP 47");
        assertPairProblem(PersonalCorrections.Problem.NUMBER_MISMATCH, "roughly ½", "roughly half");
        assertPairProblem(PersonalCorrections.Problem.NUMBER_MISMATCH, "part Ⅳ", "part V");
        assertProblem(PersonalCorrections.Problem.SIDE_TOO_LONG,
                repeat("x", 81) + " => short");
        assertProblem(PersonalCorrections.Problem.TOO_MANY_RULES,
                shortRules(PersonalCorrections.MAX_RULES + 1));
    }

    private static void legacyRowsCanBeEditedAsOneGroup() throws Exception {
        PersonalCorrections.Parsed parsed = PersonalCorrections.parse(
                "cedar feels => Cedar Field\nipf => IPF\ncedar fields => Cedar Field\n");
        var groups = PersonalCorrections.groups(parsed.rules);
        assertEquals(2, groups.size(), "one group per written form");
        assertEquals(Arrays.asList("cedar feels", "cedar fields"), groups.get(0).heard,
                "existing aliases keep their order");
        Path root = Files.createTempDirectory("ostt-correction-groups");
        try {
            PersonalCorrections.writePairs(root.toFile(), PersonalCorrections.editGroup(parsed.rules,
                    "Cedar Field", "cedar felt\r\n\ncedar fields", "Cedar Field"));
            PersonalCorrections.Parsed reopened = PersonalCorrections.read(root.toFile());
            assertEquals("cedar felt => Cedar Field\ncedar fields => Cedar Field\nipf => IPF\n",
                    reopened.storedText, "edits keep compatible storage and unrelated rules");
            try {
                PersonalCorrections.writePairs(root.toFile(), PersonalCorrections.editGroup(
                        reopened.rules, "Cedar Field", "cedar fields\nIPF", "Cedar Field"));
                throw new AssertionError("an alias already in another group was accepted");
            } catch (PersonalCorrections.InvalidCorrectionsException error) {
                assertEquals(PersonalCorrections.Problem.AMBIGUOUS_SOURCE, error.problem,
                        "duplicates still fail across groups");
            }
            assertEquals(reopened.storedText, PersonalCorrections.read(root.toFile()).storedText,
                    "a failed edit leaves the previous rules intact");
        } finally {
            Files.deleteIfExists(root.resolve(PersonalCorrections.FILE_NAME));
            Files.delete(root);
        }
    }

    private static void limitsCountEveryAliasAndBoundFileSize() throws Exception {
        int max = PersonalCorrections.MAX_RULES;
        var full = PersonalCorrections.parse(shortRules(max));
        assertEquals(max, full.rules.size(), "the full correction limit loads");
        try {
            PersonalCorrections.editGroup(full.rules, null, "extra phrase", "Extra phrase");
            throw new AssertionError("an additional alias exceeded the limit");
        } catch (PersonalCorrections.InvalidCorrectionsException error) {
            assertEquals(PersonalCorrections.Problem.TOO_MANY_RULES, error.problem,
                    "each alias uses one slot");
        }
        StringBuilder oversized = new StringBuilder();
        for (int index = 0; index < 1500; index++) {
            oversized.append(repeat("境", 70)).append(index).append(" => ")
                    .append(repeat("鳥", 70)).append(index).append('\n');
        }
        assertProblem(PersonalCorrections.Problem.FILE_TOO_LARGE, oversized.toString());
    }

    private static void legacyNonbreakingOnlySidesCanBeEditedOrRemoved() throws Exception {
        Path root = Files.createTempDirectory("ostt-legacy-nonbreaking-correction");
        Path file = root.resolve(PersonalCorrections.FILE_NAME);
        String legacy = "\u00A0 => Nonbreaking Source\nnonbreaking target => \u2007\u202F\n";
        try {
            Files.writeString(file, legacy + "cedar field => CedarField\n");
            PersonalCorrections.setEnabled(root.toFile(), true);
            var stored = PersonalCorrections.read(root.toFile());
            assertEquals(true, stored.rules.get(0).inactive, "blank heard form is inactive");
            assertEquals(true, stored.rules.get(1).inactive, "blank replacement is inactive");
            assertProblem(PersonalCorrections.Problem.EMPTY_SIDE, "new blank => \u00A0\n");
            assertProblem(PersonalCorrections.Problem.EMPTY_SIDE, "\u202F => New Blank\n");
            try {
                PersonalCorrections.writePairs(root.toFile(), List.of(
                        new PersonalCorrections.Rule("new blank", "\u00A0")));
                throw new AssertionError("an edit introduced a new blank side");
            } catch (PersonalCorrections.InvalidCorrectionsException error) {
                assertEquals(PersonalCorrections.Problem.EMPTY_SIDE, error.problem,
                        "reject a new blank side when legacy rows exist");
            }
            try {
                PersonalCorrections.writePairs(root.toFile(), PersonalCorrections.editGroup(
                        stored.rules, "\u2007\u202F", "nonbreaking target", "\u00A0"));
                throw new AssertionError("an edit replaced one blank side with another");
            } catch (PersonalCorrections.InvalidCorrectionsException error) {
                assertEquals(PersonalCorrections.Problem.EMPTY_SIDE, error.problem,
                        "reject changes to an inactive blank side");
            }
            assertEquals(legacy + "cedar field => CedarField\n", Files.readString(file),
                    "failed edit did not write");
            assertEquals(true, PersonalCorrections.isEnabled(root.toFile()),
                    "failed edit left corrections enabled");
            assertEquals(3, PersonalCorrections.groups(stored.rules).size(),
                    "the editor can show both legacy groups and the valid one");

            var edited = PersonalCorrections.writePairs(root.toFile(), PersonalCorrections.editGroup(
                    stored.rules, "CedarField", "cedar grove", "CedarGrove"));
            assertEquals(legacy + "cedar grove => CedarGrove\n", Files.readString(file),
                    "editing another group leaves the legacy sides intact");

            var repaired = PersonalCorrections.editGroup(edited.rules, "\u2007\u202F",
                    "nonbreaking target", "Nonbreaking Target");
            repaired.removeIf(rule -> rule.written.equals("Nonbreaking Source"));
            PersonalCorrections.writePairs(root.toFile(), repaired);
            assertEquals("nonbreaking target => Nonbreaking Target\ncedar grove => CedarGrove\n",
                    PersonalCorrections.read(root.toFile()).storedText,
                    "an individual edit and removal repair the file");
            assertEquals(true, PersonalCorrections.isEnabled(root.toFile()), "repair keeps corrections enabled");
        } finally {
            PersonalCorrections.setEnabled(root.toFile(), true);
            Files.deleteIfExists(file);
            Files.delete(root);
        }
    }

    private static void legacyNumberMismatchesCanBeRepairedWithoutLosingOtherRules()
            throws Exception {
        Path root = Files.createTempDirectory("ostt-legacy-correction");
        Path file = root.resolve(PersonalCorrections.FILE_NAME);
        String oldRules = "roughly ½ => Roughly Half\ncedar field => CedarField\n";
        try {
            Files.writeString(file, oldRules);
            PersonalCorrections.setEnabled(root.toFile(), true);
            var original = PersonalCorrections.read(root.toFile());
            assertEquals(oldRules, original.storedText, "legacy row retained");
            assertEquals(true, PersonalCorrections.groups(original.rules).get(0).hasInactiveRules,
                    "legacy group is marked inactive");
            assertEquals(true, PersonalCorrections.isEnabled(root.toFile()),
                    "legacy row does not disable corrections");

            var next = PersonalCorrections.editGroup(original.rules,
                    "CedarField", "cedar feels", "CedarField");
            var edited = PersonalCorrections.writePairs(root.toFile(), next);
            String editedRules = "roughly ½ => Roughly Half\ncedar feels => CedarField\n";
            assertEquals(editedRules, Files.readString(file), "unrelated edit preserves legacy row");
            try {
                PersonalCorrections.writePairs(root.toFile(), PersonalCorrections.editGroup(
                        edited.rules, "Roughly Half", "roughly ½", "About Half"));
                throw new AssertionError("an edit introduced another number mismatch");
            } catch (PersonalCorrections.InvalidCorrectionsException error) {
                assertEquals(PersonalCorrections.Problem.NUMBER_MISMATCH, error.problem,
                        "reject a changed mismatch");
            }
            assertEquals(editedRules, Files.readString(file), "failed edit did not write");

            var repaired = PersonalCorrections.writePairs(root.toFile(), PersonalCorrections.editGroup(
                    edited.rules, "Roughly Half", "roughly ½", "Roughly ½"));
            assertEquals(false, repaired.rules.get(0).inactive, "repaired rule is active");
            assertEquals(true, PersonalCorrections.isEnabled(root.toFile()), "repair keeps corrections enabled");
            PersonalCorrections.setEnabled(root.toFile(), false);
            PersonalCorrections.writePairs(root.toFile(), List.of(repaired.rules.get(1)));
            assertEquals(false, PersonalCorrections.isEnabled(root.toFile()), "save preserves explicit off");
            assertEquals("cedar feels => CedarField\n", Files.readString(file), "only deleted rule removed");
        } finally {
            PersonalCorrections.setEnabled(root.toFile(), true);
            Files.deleteIfExists(file);
            Files.delete(root);
        }
    }

    private static void defaultOnAndExplicitOffPersistIndependentlyOfRules() throws Exception {
        Path root = Files.createTempDirectory("ostt-personal-corrections-java");
        PersonalCorrections.write(root.toFile(), "ipf => IPF\n");
        Path file = root.resolve(PersonalCorrections.FILE_NAME);
        assertEquals("ipf => IPF\n",
                new String(Files.readAllBytes(file), StandardCharsets.UTF_8),
                "write publishes normalized complete data");
        PersonalCorrections.writePairs(root.toFile(), Arrays.asList(
                new PersonalCorrections.Rule("ostt", "OSTT")));
        assertEquals("ostt => OSTT\n",
                new String(Files.readAllBytes(file), StandardCharsets.UTF_8),
                "pair write publishes normalized complete data");
        assertEquals(true, PersonalCorrections.isEnabled(root.toFile()),
                "saved corrections default on");
        PersonalCorrections.setEnabled(root.toFile(), false);
        assertEquals(false, PersonalCorrections.isEnabled(root.toFile()),
                "disable persists");
        PersonalCorrections.write(root.toFile(), "");
        assertEquals(false, Files.exists(file), "empty list removes only the rules");
        assertEquals(false, PersonalCorrections.isEnabled(root.toFile()),
                "clear preserves the explicit off setting");
        PersonalCorrections.write(root.toFile(), "ipf => IPF\n");
        assertEquals(false, PersonalCorrections.isEnabled(root.toFile()),
                "adding a first rule preserves the explicit off setting");
        PersonalCorrections.setEnabled(root.toFile(), true);
        assertEquals(true, PersonalCorrections.isEnabled(root.toFile()),
                "turning back on removes the opt-out");
        PersonalCorrections.write(root.toFile(), "");
        assertEquals(true, PersonalCorrections.isEnabled(root.toFile()),
                "clearing the rules preserves enabled corrections");
        Files.delete(root);
    }

    private static void assertProblem(PersonalCorrections.Problem expected, String value)
            throws Exception {
        try {
            PersonalCorrections.parse(value);
            throw new AssertionError("expected " + expected);
        } catch (PersonalCorrections.InvalidCorrectionsException error) {
            assertEquals(expected, error.problem, "validation problem");
        }
    }

    private static void assertPairProblem(PersonalCorrections.Problem expected,
            String original, String replacement) throws Exception {
        try {
            PersonalCorrections.fromPairs(Arrays.asList(
                    new PersonalCorrections.Rule(original, replacement)));
            throw new AssertionError("expected " + expected);
        } catch (PersonalCorrections.InvalidCorrectionsException error) {
            assertEquals(expected, error.problem, "pair validation problem");
        }
    }

    private static String shortRules(int count) {
        StringBuilder result = new StringBuilder();
        for (int index = 0; index < count; index++) {
            int key = index;
            for (int place = 0; place < 4; place++, key /= 26) {
                result.append((char) ('a' + key % 26));
            }
            result.append(" => X\n");
        }
        return result.toString();
    }

    private static String repeat(String value, int count) {
        StringBuilder result = new StringBuilder(value.length() * count);
        for (int index = 0; index < count; index++) result.append(value);
        return result.toString();
    }

    private static void assertEquals(Object expected, Object actual, String message) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(message + ": expected=" + expected + " actual=" + actual);
        }
    }
}

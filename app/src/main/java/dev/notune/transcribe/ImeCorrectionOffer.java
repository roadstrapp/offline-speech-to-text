package dev.notune.transcribe;

import java.util.Collections;

/** Compares a bounded field before and after the user edits one acknowledged insertion. */
final class ImeCorrectionOffer {
    static final int TEXT_LIMIT = 512;

    private final String before;
    private final String inserted;
    private final String after;

    private ImeCorrectionOffer(String before, String inserted, String after) {
        this.before = before;
        this.inserted = inserted;
        this.after = after;
    }

    static ImeCorrectionOffer capture(String field, int cursor, String inserted, boolean hasViewId) {
        if (field == null || field.length() >= TEXT_LIMIT || cursor > field.length()
                || cursor < inserted.length() || !field.startsWith(inserted, cursor - inserted.length())
                || !isPhrase(DictionaryText.normalize(inserted))) return null;

        String before = field.substring(0, cursor - inserted.length());
        String after = field.substring(cursor);
        // A resource ID can be reused by an app. Without a per-view ID, require
        // independent evidence in the unchanged text outside the insertion.
        if (!hasViewId && !before.codePoints().anyMatch(Character::isLetterOrDigit)
                && !after.codePoints().anyMatch(Character::isLetterOrDigit)) return null;
        return new ImeCorrectionOffer(before, inserted, after);
    }

    PersonalCorrections.Rule compare(String field) {
        if (field == null || field.length() >= TEXT_LIMIT
                || field.length() <= before.length() + after.length()
                || !field.startsWith(before) || !field.endsWith(after)) return null;
        String changed = field.substring(before.length(), field.length() - after.length());
        if ((!before.isEmpty() && Character.isWhitespace(inserted.charAt(0))
                && !Character.isWhitespace(changed.charAt(0)))
                || (!after.isEmpty() && Character.isWhitespace(inserted.charAt(inserted.length() - 1))
                && !Character.isWhitespace(changed.charAt(changed.length() - 1)))) return null;

        String heard = DictionaryText.normalize(inserted);
        String written = DictionaryText.normalize(changed);
        if (!isPhrase(written) || heard.equals(written)
                || extendsPhrase(heard, written) || extendsPhrase(written, heard)) return null;
        try {
            return PersonalCorrections.fromPairs(Collections.singletonList(
                    new PersonalCorrections.Rule(heard, written))).rules.get(0);
        } catch (PersonalCorrections.InvalidCorrectionsException invalidPair) {
            return null;
        }
    }

    private static boolean extendsPhrase(String shorter, String longer) {
        return longer.startsWith(shorter + " ") || longer.endsWith(" " + shorter);
    }

    private static boolean isPhrase(String text) {
        return text.codePointCount(0, text.length()) <= PersonalCorrections.MAX_SIDE_CODE_POINTS
                && text.codePoints().anyMatch(Character::isLetter)
                && text.codePoints().noneMatch(character -> Character.getType(character) == Character.FORMAT);
    }
}

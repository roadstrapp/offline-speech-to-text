package dev.notune.transcribe;

import java.io.File;
import java.nio.file.Files;

public final class ImeCorrectionOfferTest {
    public static void main(String[] args) throws Exception {
        String oldField = "The band is white mise tonight";
        ImeCorrectionOffer capture = ImeCorrectionOffer.capture(
                oldField, "The band is white mise ".length(), "white mise ", false);
        check(capture != null, "captured acknowledged insertion");
        PersonalCorrections.Rule pair = capture.compare("The band is White Noise tonight");
        check(pair != null && pair.heard.equals("white mise") && pair.written.equals("White Noise"),
                "offers the exact phrase");
        check(capture.compare(oldField) == null, "no edit");
        check(capture.compare("A different band is White Noise tonight") == null, "prefix changed");
        check(capture.compare("The band is White Noise tomorrow") == null, "suffix changed");
        check(capture.compare("The band is white mise noise tonight") == null, "only appended words");
        check(capture.compare("The band is tonight") == null, "deletion");
        check(capture.compare("The band is White Noise 11 tonight") == null, "numbers changed");
        check(ImeCorrectionOffer.capture(oldField, 3, "white mise ", false) == null,
                "acknowledgment must have matching text and cursor");
        check(ImeCorrectionOffer.capture("white mise ", 11, "white mise ", false) == null,
                "unanchored resource ID");
        check(ImeCorrectionOffer.capture("white mise ", 11, "white mise ", true)
                .compare("White Noise") != null, "stable view ID permits a short empty field");
        check(ImeCorrectionOffer.capture(
                "The band is white mice ", 23, "white mice ", false).compare(
                "The band is white mice ") == null, "ordinary white mice stays unchanged");

        File directory = Files.createTempDirectory("ostt-confirmed-correction").toFile();
        File correctionFile = new File(directory, PersonalCorrections.FILE_NAME);
        try {
            check(!correctionFile.exists(), "an offer alone never writes a file");
            PersonalCorrections.write(directory, "marmot => Marmot\n");
            PersonalCorrections.addConfirmed(directory, pair);
            PersonalCorrections.addConfirmed(directory, pair);
            check(PersonalCorrections.read(directory).storedText.equals(
                    "marmot => Marmot\nwhite mise => White Noise\n"), "append and retry");
            try {
                PersonalCorrections.addConfirmed(directory,
                        new PersonalCorrections.Rule("white mise", "Another spelling"));
                throw new AssertionError("existing source should be protected");
            } catch (PersonalCorrections.InvalidCorrectionsException expected) {
                check(expected.problem == PersonalCorrections.Problem.AMBIGUOUS_SOURCE,
                        "reports an existing source");
            }
            check(PersonalCorrections.read(directory).storedText.contains(
                    "white mise => White Noise"), "failed save preserves existing rules");
        } finally {
            Files.deleteIfExists(correctionFile.toPath());
            Files.delete(directory.toPath());
        }
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}

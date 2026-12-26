package dev.notune.transcribe;

public final class ImePreviewStateTest {
    private static void check(boolean condition, String failure) {
        if (!condition) throw new AssertionError(failure);
    }

    public static void main(String[] args) {
        ImePreviewState state = new ImePreviewState();
        check(!state.accept(0, 1), "final-only capture accepted a preview");
        long first = state.begin();
        check(state.accept(first, 1), "active snapshot lost");
        check(state.accept(first, 3), "newer snapshot lost");
        check(!state.accept(first, 2), "out-of-order snapshot admitted");
        check(!state.accept(first, 3), "duplicate snapshot admitted");
        check(state.end(), "active preview was not cleared");
        check(!state.end(), "repeated clear should leave preview disabled");
        check(!state.accept(first, 4), "snapshot admitted after stop or destination changed");
        long replacement = state.begin();
        check(!state.accept(first, Integer.MAX_VALUE), "old stream can clear a newer preview");
        check(state.accept(replacement, 1), "replacement recording lost its preview");
        check(state.accept(replacement, Integer.MAX_VALUE), "stream end did not clear its preview");
        check(!state.accept(replacement, 2), "snapshot admitted after stream ended");
        System.out.println("ImePreviewStateTest passed");
    }
}

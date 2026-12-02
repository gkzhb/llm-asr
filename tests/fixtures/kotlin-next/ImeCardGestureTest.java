import org.llmasr.minimal.ImeCardGesture;
import org.llmasr.minimal.ImeCardGesture.Result;

/** Production classifier only; Compose and Android pointer delivery are separate. */
public final class ImeCardGestureTest {
    private static void expect(Result actual, Result expected, String message) {
        if (actual != expected) throw new AssertionError(message + ": " + actual);
    }

    private static ImeCardGesture start() { return new ImeCardGesture(8f, 48f); }

    public static void main(String[] args) {
        expect(start().update(8, 8, true), Result.PASS, "tap stays an insert candidate");
        expect(start().update(60, 0, true), Result.CANCEL_UP, "release without classified drag must not delete or insert");
        for (int direction : new int[] { -1, 1 }) {
            ImeCardGesture swipe = start();
            expect(swipe.update(9 * direction, 0, false), Result.DRAG, "both directions move");
            expect(swipe.update(48 * direction, 31, true), Result.REMOVE, "exact delete threshold with horizontal lead");
            ImeCardGesture shortDrag = start();
            shortDrag.update(9 * direction, 0, false);
            expect(shortDrag.update(47 * direction, 0, true), Result.CANCEL_UP, "short swipe may not insert or delete");
            ImeCardGesture turned = start();
            turned.update(15 * direction, 0, false);
            expect(turned.update(60 * direction, 41, true), Result.CANCEL_UP, "release must remain horizontal");
        }
        ImeCardGesture verticalFirst = start();
        expect(verticalFirst.update(0, 9, false), Result.PASS, "vertical scroll remains unowned");
        expect(verticalFirst.update(90, 10, false), Result.PASS, "cannot steal parent after vertical classification");
        expect(verticalFirst.update(90, 10, true), Result.CANCEL_UP, "vertical classification cannot later delete");
        ImeCardGesture densityGuard = new ImeCardGesture(24, 72);
        expect(densityGuard.update(25, 0, false), Result.DRAG, "larger platform slop admitted");
        expect(densityGuard.update(48, 0, true), Result.CANCEL_UP, "platform slop can raise deletion threshold");
        ImeCardGesture multi = start();
        if (multi.cancelPointerSet(1, true) || !multi.cancelPointerSet(2, false) || !multi.cancelPointerSet(1, true))
            throw new AssertionError("multi-touch must revoke this gesture until all fingers are up");
        expect(multi.update(0, 0, true), Result.CANCEL_UP, "two stationary contacts cannot insert on release");
        ImeCardGesture multiDrag = start();
        multiDrag.update(12, 0, false);
        if (!multiDrag.cancelPointerSet(2, false)) throw new AssertionError("second finger revokes an active drag");
        expect(multiDrag.update(80, 0, true), Result.CANCEL_UP, "cancelled drag cannot delete");
        if (!start().cancelPointerSet(1, false)) throw new AssertionError("substitute pointer is not the original contact");
        System.out.println("PASS IME gesture classification: tap, directions, threshold, diagonals, vertical and multiple contacts");
    }
}

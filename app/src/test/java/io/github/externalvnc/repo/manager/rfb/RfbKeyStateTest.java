package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.InputResult;
import io.github.externalvnc.common.KeyboardAppearance;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import static org.junit.Assert.*;

public class RfbKeyStateTest {
    private static final int LEFT = 0xffe1, RIGHT = 0xffe2;

    @Test public void repeatPulseRequiresOneAcceptedRepeatableOwner() {
        var keys = new RfbKeyState();
        RfbKeyState.Sender accepted = (sym, down) -> InputResult.ACCEPTED;
        assertFalse(keys.repeatPulse(0xff08));
        keys.send(LEFT, true, accepted);
        assertFalse(keys.repeatPulse(LEFT));
        keys.send(0xff08, true, accepted);
        assertTrue(keys.repeatPulse(0xff08));
        keys.send(0xff08, false, accepted);
        assertFalse(keys.repeatPulse(0xff08));
        keys.send('a', true, accepted);
        assertTrue(keys.repeatPulse('a'));
        keys.send('A', true, accepted);
        assertFalse(keys.repeatPulse('a'));
        assertFalse(keys.repeatPulse('A'));
        keys.clear();
        assertFalse(keys.repeatPulse('a'));
    }

    @Test public void shiftedLettersAndSymbolsUseSameKeyOnReleaseEvenAfterShiftReleased() {
        var keys = new RfbKeyState();
        var events = new ArrayList<Integer>();
        RfbKeyState.Sender wire = (sym, down) -> {
            events.add(down ? sym : -sym);
            return InputResult.ACCEPTED;
        };
        keys.send(LEFT, true, wire);
        keys.send('a', true, wire);
        keys.send('a', true, wire);
        keys.send('1', true, wire);
        keys.send(LEFT, false, wire);
        keys.send('a', false, wire);
        keys.send('1', false, wire);
        keys.send('a', true, wire);
        keys.send('a', false, wire);
        assertEquals(List.of(LEFT, (int) 'A', (int) 'A', (int) '!', -LEFT,
                -(int) 'A', -(int) '!', (int) 'a', -(int) 'a'), events);
        assertTrue(keys.isEmpty());
    }

    @Test public void bothShiftsAndAllAnsiPunctuationAndShortcuts() {
        var keys = new RfbKeyState();
        RfbKeyState.Sender accepted = (sym, down) -> InputResult.ACCEPTED;
        keys.send(LEFT, true, accepted);
        keys.send(RIGHT, true, accepted);
        keys.send(LEFT, false, accepted);
        String raw = "`1234567890-=[]\\;',./";
        String expected = "~!@#$%^&*()_+{}|:\"<>?";
        for (int i = 0; i < raw.length(); i++) {
            final int mapped = expected.charAt(i);
            keys.send(raw.charAt(i), true, (sym, down) -> {
                assertEquals(mapped, sym);
                return InputResult.ACCEPTED;
            });
            keys.send(raw.charAt(i), false, accepted);
        }
        keys.send(0xff09, true, accepted);
        assertEquals(List.of(RIGHT, 0xff09), keys.snapshot());
        keys.clear();
        assertTrue(keys.isEmpty());
    }

    @Test public void rejectedKeysDoNotChangeAcceptedIdentityAndUnknownUpIsIgnored() {
        var keys = new RfbKeyState();
        RfbKeyState.Sender reject = (sym, down) -> InputResult.REJECTED;
        RfbKeyState.Sender accepted = (sym, down) -> InputResult.ACCEPTED;
        assertEquals(InputResult.IGNORED, keys.send(0, true, reject));
        assertEquals(InputResult.IGNORED, keys.send('a', false, reject));
        assertEquals(InputResult.REJECTED, keys.send(LEFT, true, reject));
        keys.send('a', true, accepted);
        assertEquals(List.of((int) 'a'), keys.snapshot());
        keys.send('a', false, reject);
        assertFalse(keys.isEmpty());
        keys.send('a', false, accepted);
        assertTrue(keys.isEmpty());
    }

    @Test public void collapsedWireIdentityReleasesOnlyAfterLastRawOwner() {
        var keys = new RfbKeyState();
        var events = new ArrayList<Integer>();
        RfbKeyState.Sender wire = (sym, down) -> {
            events.add(down ? sym : -sym);
            return InputResult.ACCEPTED;
        };
        keys.send(LEFT, true, wire);
        keys.send('a', true, wire);
        keys.send('A', true, wire);
        keys.send('1', true, wire);
        keys.send('!', true, wire);
        assertEquals(List.of(LEFT, (int) 'A', (int) '!'), keys.snapshot());
        keys.send(LEFT, false, wire);
        assertEquals(InputResult.COALESCED, keys.send('a', false, wire));
        assertEquals(InputResult.COALESCED, keys.send('!', false, wire));
        assertEquals(List.of((int) 'A', (int) '!'), keys.snapshot());
        assertEquals(InputResult.REJECTED, keys.send('A', false, (sym, down) -> InputResult.REJECTED));
        assertEquals(List.of((int) 'A', (int) '!'), keys.snapshot());
        keys.send('A', false, wire);
        keys.send('1', false, wire);
        assertTrue(keys.isEmpty());
        assertEquals(List.of(LEFT, (int) 'A', (int) '!', -LEFT,
                -(int) 'A', -(int) '!'), events);
    }

    @Test public void aliasDoesNotTransmitSecondDownAndHeldModifiersDoNotRepeat() {
        var keys = new RfbKeyState();
        var events = new ArrayList<Integer>();
        RfbKeyState.Sender wire = (sym, down) -> {
            events.add(down ? sym : -sym);
            return InputResult.ACCEPTED;
        };
        keys.send(RIGHT, true, wire);
        assertEquals(InputResult.COALESCED, keys.send(RIGHT, true, wire));
        keys.send('a', true, wire);
        assertEquals(InputResult.COALESCED, keys.send('A', true, wire));
        assertEquals(InputResult.COALESCED, keys.send('a', true, wire));
        assertEquals(InputResult.COALESCED, keys.send('a', false, wire));
        assertEquals(InputResult.ACCEPTED, keys.send('A', false, wire));
        assertEquals(List.of(RIGHT, (int) 'A', -(int) 'A'), events);
        assertEquals(List.of(RIGHT), keys.snapshot());
    }

    @Test public void swapOnlyAltAndCommandWithLeftRightIdentityPreserved() {
        var normal = KeyboardAppearance.DEFAULT;
        var swapped = normal.withSwap(true);
        for (int sym : new int[]{0xffe9, 0xffea, 0xffeb, 0xffec, LEFT, RIGHT, 0xffe3, 'a'}) {
            assertEquals(sym, normal.mapKeysym(sym));
            assertEquals(sym, swapped.mapKeysym(swapped.mapKeysym(sym)));
        }
        assertEquals(0xffeb, swapped.mapKeysym(0xffe9));
        assertEquals(0xffec, swapped.mapKeysym(0xffea));
        assertEquals(0xffe9, swapped.mapKeysym(0xffeb));
        assertEquals(0xffea, swapped.mapKeysym(0xffec));
    }
}

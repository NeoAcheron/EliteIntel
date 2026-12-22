package elite.intel.devices;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Linux evdev mouse reader's pure decisions: which nodes are mice, and which button is which.
 */
class LinuxEvdevMouseTest {

    @Test
    void aMouseKeyBitmapIsRecognisedAndAKeyboardIsNot() {
        // Real sysfs capability lines: a Logitech mouse's mouse interface, and a keyboard's.
        assertTrue(LinuxEvdevMouse.hasMouseButtons("ffff0000 0 0 0 0"));
        assertFalse(LinuxEvdevMouse.hasMouseButtons(
                "3f00733fff 0 0 483ffff17aff32d bfd4444600000000 1 130ff38b17d007 "
                        + "ffe77bfad9415fff ffbeffdfffefffff fffffffffffffffe"));
        assertFalse(LinuxEvdevMouse.hasMouseButtons(""));
        assertFalse(LinuxEvdevMouse.hasMouseButtons("not hex"));
    }

    @Test
    void mouseButtonsMapToTheSdlZeroBasedIndices() {
        assertEquals(0, LinuxEvdevMouse.sdlButton(0x110), "left");
        assertEquals(1, LinuxEvdevMouse.sdlButton(0x112), "middle");
        assertEquals(2, LinuxEvdevMouse.sdlButton(0x111), "right");
        assertEquals(3, LinuxEvdevMouse.sdlButton(0x113), "back");
        assertEquals(4, LinuxEvdevMouse.sdlButton(0x114), "forward");
        assertEquals(-1, LinuxEvdevMouse.sdlButton(0x115), "extra keys are not one of the five");
        assertEquals(-1, LinuxEvdevMouse.sdlButton(0x1e), "a keyboard key is ignored");
    }
}

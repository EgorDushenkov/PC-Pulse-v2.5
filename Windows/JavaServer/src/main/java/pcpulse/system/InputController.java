package pcpulse.system;

import com.sun.jna.platform.win32.BaseTSD;
import com.sun.jna.platform.win32.User32;
import com.sun.jna.platform.win32.WinDef;
import com.sun.jna.platform.win32.WinUser;

import java.awt.MouseInfo;
import java.awt.Point;
import java.awt.PointerInfo;
import java.awt.Robot;
import java.awt.Toolkit;
import java.awt.datatransfer.StringSelection;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public class InputController {
    private static final int MOUSEEVENTF_MOVE       = 0x0001;
    private static final int MOUSEEVENTF_LEFTDOWN   = 0x0002;
    private static final int MOUSEEVENTF_LEFTUP     = 0x0004;
    private static final int MOUSEEVENTF_RIGHTDOWN  = 0x0008;
    private static final int MOUSEEVENTF_RIGHTUP    = 0x0010;
    private static final int MOUSEEVENTF_MIDDLEDOWN = 0x0020;
    private static final int MOUSEEVENTF_MIDDLEUP   = 0x0040;
    private static final int MOUSEEVENTF_WHEEL      = 0x0800;
    private static final int MOUSEEVENTF_HWHEEL     = 0x01000;
    private static final int WHEEL_DELTA            = 120;

    private static final int KEYEVENTF_EXTENDEDKEY  = 0x0001;
    private static final int KEYEVENTF_KEYUP        = 0x0002;
    private static final int KEYEVENTF_UNICODE      = 0x0004;

    private static final Map<String, Integer> WIN_VK = new HashMap<>();
    private static final Map<String, Integer> AWT_VK = new HashMap<>();
    private static final Set<String> EXTENDED_KEYS = new HashSet<>();

    static {
        // Special keys (Win32 VK codes)
        WIN_VK.put("backspace", 0x08);
        WIN_VK.put("tab", 0x09);
        WIN_VK.put("enter", 0x0D);
        WIN_VK.put("return", 0x0D);
        WIN_VK.put("shift", 0x10);
        WIN_VK.put("ctrl", 0x11);
        WIN_VK.put("control", 0x11);
        WIN_VK.put("alt", 0x12);
        WIN_VK.put("pause", 0x13);
        WIN_VK.put("capslock", 0x14);
        WIN_VK.put("escape", 0x1B);
        WIN_VK.put("esc", 0x1B);
        WIN_VK.put("space", 0x20);
        WIN_VK.put("pageup", 0x21);
        WIN_VK.put("pagedown", 0x22);
        WIN_VK.put("end", 0x23);
        WIN_VK.put("home", 0x24);
        WIN_VK.put("left", 0x25);
        WIN_VK.put("up", 0x26);
        WIN_VK.put("right", 0x27);
        WIN_VK.put("down", 0x28);
        WIN_VK.put("printscreen", 0x2C);
        WIN_VK.put("insert", 0x2D);
        WIN_VK.put("delete", 0x2E);
        WIN_VK.put("del", 0x2E);
        WIN_VK.put("win", 0x5B);
        WIN_VK.put("lwin", 0x5B);
        WIN_VK.put("rwin", 0x5C);

        // Media & volume keys
        WIN_VK.put("volume_mute", 0xAD);
        WIN_VK.put("volumemute", 0xAD);
        WIN_VK.put("volume_down", 0xAE);
        WIN_VK.put("volumedown", 0xAE);
        WIN_VK.put("volume_up", 0xAF);
        WIN_VK.put("volumeup", 0xAF);
        WIN_VK.put("media_next", 0xB0);
        WIN_VK.put("nexttrack", 0xB0);
        WIN_VK.put("media_prev", 0xB1);
        WIN_VK.put("prevtrack", 0xB1);
        WIN_VK.put("media_stop", 0xB2);
        WIN_VK.put("media_play_pause", 0xB3);
        WIN_VK.put("playpause", 0xB3);

        // Letters A-Z & Digits 0-9
        for (char c = 'a'; c <= 'z'; c++) {
            int code = 0x41 + (c - 'a');
            WIN_VK.put(String.valueOf(c), code);
            AWT_VK.put(String.valueOf(c), KeyEvent.VK_A + (c - 'a'));
        }
        for (char c = '0'; c <= '9'; c++) {
            int code = 0x30 + (c - '0');
            WIN_VK.put(String.valueOf(c), code);
            AWT_VK.put(String.valueOf(c), KeyEvent.VK_0 + (c - '0'));
        }
        // Function keys F1-F12
        for (int i = 1; i <= 12; i++) {
            WIN_VK.put("f" + i, 0x6F + i);
            AWT_VK.put("f" + i, KeyEvent.VK_F1 + (i - 1));
        }

        // AWT fallback keys
        AWT_VK.put("backspace", KeyEvent.VK_BACK_SPACE);
        AWT_VK.put("tab", KeyEvent.VK_TAB);
        AWT_VK.put("enter", KeyEvent.VK_ENTER);
        AWT_VK.put("return", KeyEvent.VK_ENTER);
        AWT_VK.put("shift", KeyEvent.VK_SHIFT);
        AWT_VK.put("ctrl", KeyEvent.VK_CONTROL);
        AWT_VK.put("control", KeyEvent.VK_CONTROL);
        AWT_VK.put("alt", KeyEvent.VK_ALT);
        AWT_VK.put("pause", KeyEvent.VK_PAUSE);
        AWT_VK.put("escape", KeyEvent.VK_ESCAPE);
        AWT_VK.put("esc", KeyEvent.VK_ESCAPE);
        AWT_VK.put("space", KeyEvent.VK_SPACE);
        AWT_VK.put("pageup", KeyEvent.VK_PAGE_UP);
        AWT_VK.put("pagedown", KeyEvent.VK_PAGE_DOWN);
        AWT_VK.put("end", KeyEvent.VK_END);
        AWT_VK.put("home", KeyEvent.VK_HOME);
        AWT_VK.put("left", KeyEvent.VK_LEFT);
        AWT_VK.put("up", KeyEvent.VK_UP);
        AWT_VK.put("right", KeyEvent.VK_RIGHT);
        AWT_VK.put("down", KeyEvent.VK_DOWN);
        AWT_VK.put("printscreen", KeyEvent.VK_PRINTSCREEN);
        AWT_VK.put("insert", KeyEvent.VK_INSERT);
        AWT_VK.put("delete", KeyEvent.VK_DELETE);
        AWT_VK.put("del", KeyEvent.VK_DELETE);
        AWT_VK.put("win", KeyEvent.VK_WINDOWS);
        AWT_VK.put("lwin", KeyEvent.VK_WINDOWS);

        EXTENDED_KEYS.addAll(List.of(
            "up", "down", "left", "right",
            "home", "end", "pageup", "pagedown",
            "insert", "delete", "del", "printscreen",
            "win", "lwin", "rwin",
            "media_play_pause", "playpause",
            "media_next", "nexttrack",
            "media_prev", "prevtrack",
            "media_stop",
            "volume_up", "volumeup",
            "volume_down", "volumedown",
            "volume_mute", "volumemute"
        ));
    }

    private final boolean useWin32;
    private Robot robot;

    // Zero-allocation reusable buffer & dedicated lock for ultra-low-latency mouse_move
    private final Object mouseMoveLock = new Object();
    private final WinUser.INPUT[] mouseMoveBuf;
    private final WinDef.DWORD oneInput;
    private final int inputStructSize;

    public InputController() {
        boolean winAvailable = false;
        String osName = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (osName.contains("win")) {
            try {
                // Verify User32 library loads cleanly
                if (User32.INSTANCE != null) {
                    winAvailable = true;
                }
            } catch (Throwable t) {
                System.err.println("[InputController] JNA User32 unavailable, falling back to AWT Robot: " + t.getMessage());
            }
        }
        this.useWin32 = winAvailable;

        if (this.useWin32) {
            WinUser.INPUT[] buf = (WinUser.INPUT[]) new WinUser.INPUT().toArray(1);
            fillMouse(buf[0], 0, 0, 0, MOUSEEVENTF_MOVE);
            this.mouseMoveBuf = buf;
            this.oneInput = new WinDef.DWORD(1);
            this.inputStructSize = buf[0].size();
        } else {
            this.mouseMoveBuf = null;
            this.oneInput = null;
            this.inputStructSize = 0;
            initRobot();
        }
        System.out.println("[InputController] Backend: " + (useWin32 ? "Win32 SendInput (JNA)" : "AWT Robot fallback"));
    }

    private synchronized void initRobot() {
        if (robot != null) return;
        try {
            robot = new Robot();
            robot.setAutoDelay(0);
        } catch (Throwable t) {
            System.err.println("[InputController] AWT Robot init failed: " + t.getMessage());
        }
    }

    public boolean isUsingWin32() {
        return useWin32;
    }

    public void mouseMove(int dx, int dy) {
        if (dx == 0 && dy == 0) return;
        if (useWin32) {
            synchronized (mouseMoveLock) {
                WinUser.INPUT in = mouseMoveBuf[0];
                in.input.mi.dx.setValue(dx);
                in.input.mi.dy.setValue(dy);
                try {
                    User32.INSTANCE.SendInput(oneInput, mouseMoveBuf, inputStructSize);
                } catch (Throwable t) {
                    System.err.println("[InputController] SendInput mouseMove error: " + t.getMessage());
                }
            }
        } else {
            synchronized (this) {
                initRobot();
                if (robot == null) return;
                try {
                    PointerInfo info = MouseInfo.getPointerInfo();
                    if (info != null) {
                        Point p = info.getLocation();
                        robot.mouseMove(p.x + dx, p.y + dy);
                    }
                } catch (Throwable ignored) {}
            }
        }
    }

    public synchronized void mouseClick(String button, boolean doubleClick) {
        int count = doubleClick ? 2 : 1;
        if (useWin32) {
            int downFlag = getWinDownFlag(button);
            int upFlag = getWinUpFlag(button);
            WinUser.INPUT[] inputs = (WinUser.INPUT[]) new WinUser.INPUT().toArray(count * 2);
            for (int i = 0; i < count; i++) {
                fillMouse(inputs[i * 2], 0, 0, 0, downFlag);
                fillMouse(inputs[i * 2 + 1], 0, 0, 0, upFlag);
            }
            dispatchInputs(inputs);
        } else {
            initRobot();
            if (robot == null) return;
            int mask = getAwtButtonMask(button);
            for (int i = 0; i < count; i++) {
                robot.mousePress(mask);
                robot.mouseRelease(mask);
            }
        }
    }

    public synchronized void mouseDown(String button) {
        if (useWin32) {
            sendMouseInput(0, 0, 0, getWinDownFlag(button));
        } else {
            initRobot();
            if (robot == null) return;
            robot.mousePress(getAwtButtonMask(button));
        }
    }

    public synchronized void mouseUp(String button) {
        if (useWin32) {
            sendMouseInput(0, 0, 0, getWinUpFlag(button));
        } else {
            initRobot();
            if (robot == null) return;
            robot.mouseRelease(getAwtButtonMask(button));
        }
    }

    /**
     * dy < 0 scrolls down, dy > 0 scrolls up.
     * dx > 0 scrolls right, dx < 0 scrolls left.
     */
    public synchronized void mouseScroll(int dx, int dy) {
        if (dx == 0 && dy == 0) return;
        if (useWin32) {
            List<int[]> events = new ArrayList<>(2);
            if (dy != 0) {
                events.add(new int[]{dy * WHEEL_DELTA, MOUSEEVENTF_WHEEL});
            }
            if (dx != 0) {
                events.add(new int[]{dx * WHEEL_DELTA, MOUSEEVENTF_HWHEEL});
            }
            WinUser.INPUT[] inputs = (WinUser.INPUT[]) new WinUser.INPUT().toArray(events.size());
            for (int i = 0; i < events.size(); i++) {
                fillMouse(inputs[i], 0, 0, events.get(i)[0], events.get(i)[1]);
            }
            dispatchInputs(inputs);
        } else {
            initRobot();
            if (robot == null) return;
            if (dy != 0) {
                // AWT mouseWheel: positive = down, negative = up
                robot.mouseWheel(-dy);
            }
        }
    }

    /**
     * Layout-independent Unicode text input (Cyrillic, Latin, emoji, symbols).
     */
    public synchronized void textInput(String text) {
        if (text == null || text.isEmpty()) return;
        if (useWin32) {
            char[] chars = text.toCharArray();
            WinUser.INPUT[] inputs = (WinUser.INPUT[]) new WinUser.INPUT().toArray(chars.length * 2);
            for (int i = 0; i < chars.length; i++) {
                char c = chars[i];
                if (c == '\n') {
                    fillKeyboard(inputs[i * 2], 0x0D, 0, 0);
                    fillKeyboard(inputs[i * 2 + 1], 0x0D, 0, KEYEVENTF_KEYUP);
                } else {
                    fillKeyboard(inputs[i * 2], 0, c, KEYEVENTF_UNICODE);
                    fillKeyboard(inputs[i * 2 + 1], 0, c, KEYEVENTF_UNICODE | KEYEVENTF_KEYUP);
                }
            }
            dispatchInputs(inputs);
        } else {
            initRobot();
            if (robot == null) return;
            try {
                // Fallback via clipboard paste for Unicode support
                StringSelection sel = new StringSelection(text);
                Toolkit.getDefaultToolkit().getSystemClipboard().setContents(sel, null);
                robot.keyPress(KeyEvent.VK_CONTROL);
                robot.keyPress(KeyEvent.VK_V);
                robot.keyRelease(KeyEvent.VK_V);
                robot.keyRelease(KeyEvent.VK_CONTROL);
            } catch (Throwable ignored) {}
        }
    }

    public synchronized void pressKeys(List<String> keys) {
        if (keys == null || keys.isEmpty()) return;
        if (useWin32) {
            List<String> valid = new ArrayList<>(keys.size());
            for (String k : keys) {
                if (k == null) continue;
                String norm = k.trim().toLowerCase(Locale.ROOT);
                if (WIN_VK.containsKey(norm)) {
                    valid.add(norm);
                }
            }
            if (valid.isEmpty()) return;

            WinUser.INPUT[] inputs = (WinUser.INPUT[]) new WinUser.INPUT().toArray(valid.size() * 2);
            int idx = 0;
            for (String k : valid) {
                int vk = WIN_VK.get(k);
                int flags = EXTENDED_KEYS.contains(k) ? KEYEVENTF_EXTENDEDKEY : 0;
                fillKeyboard(inputs[idx++], vk, 0, flags);
            }
            for (int i = valid.size() - 1; i >= 0; i--) {
                String k = valid.get(i);
                int vk = WIN_VK.get(k);
                int flags = KEYEVENTF_KEYUP | (EXTENDED_KEYS.contains(k) ? KEYEVENTF_EXTENDEDKEY : 0);
                fillKeyboard(inputs[idx++], vk, 0, flags);
            }
            dispatchInputs(inputs);
        } else {
            initRobot();
            if (robot == null) return;
            List<Integer> codes = new ArrayList<>(keys.size());
            for (String k : keys) {
                if (k == null) continue;
                Integer code = AWT_VK.get(k.trim().toLowerCase(Locale.ROOT));
                if (code != null) codes.add(code);
            }
            for (int code : codes) {
                try { robot.keyPress(code); } catch (Throwable ignored) {}
            }
            for (int i = codes.size() - 1; i >= 0; i--) {
                try { robot.keyRelease(codes.get(i)); } catch (Throwable ignored) {}
            }
        }
    }

    private void sendMouseInput(int dx, int dy, int mouseData, int flags) {
        WinUser.INPUT[] inputs = (WinUser.INPUT[]) new WinUser.INPUT().toArray(1);
        fillMouse(inputs[0], dx, dy, mouseData, flags);
        dispatchInputs(inputs);
    }

    private void fillMouse(WinUser.INPUT input, int dx, int dy, int mouseData, int flags) {
        input.type = new WinDef.DWORD(WinUser.INPUT.INPUT_MOUSE);
        input.input.setType("mi");
        input.input.mi.dx = new WinDef.LONG(dx);
        input.input.mi.dy = new WinDef.LONG(dy);
        input.input.mi.mouseData = new WinDef.DWORD(mouseData & 0xFFFFFFFFL);
        input.input.mi.dwFlags = new WinDef.DWORD(flags);
        input.input.mi.time = new WinDef.DWORD(0);
        input.input.mi.dwExtraInfo = new BaseTSD.ULONG_PTR(0);
    }

    private void fillKeyboard(WinUser.INPUT input, int vk, int scan, int flags) {
        input.type = new WinDef.DWORD(WinUser.INPUT.INPUT_KEYBOARD);
        input.input.setType("ki");
        input.input.ki.wVk = new WinDef.WORD(vk);
        input.input.ki.wScan = new WinDef.WORD(scan);
        input.input.ki.dwFlags = new WinDef.DWORD(flags);
        input.input.ki.time = new WinDef.DWORD(0);
        input.input.ki.dwExtraInfo = new BaseTSD.ULONG_PTR(0);
    }

    private void dispatchInputs(WinUser.INPUT[] inputs) {
        if (inputs == null || inputs.length == 0) return;
        try {
            User32.INSTANCE.SendInput(new WinDef.DWORD(inputs.length), inputs, inputs[0].size());
        } catch (Throwable t) {
            System.err.println("[InputController] SendInput error: " + t.getMessage());
        }
    }

    private int getWinDownFlag(String button) {
        if (button == null) return MOUSEEVENTF_LEFTDOWN;
        return switch (button.toLowerCase(Locale.ROOT)) {
            case "right" -> MOUSEEVENTF_RIGHTDOWN;
            case "middle" -> MOUSEEVENTF_MIDDLEDOWN;
            default -> MOUSEEVENTF_LEFTDOWN;
        };
    }

    private int getWinUpFlag(String button) {
        if (button == null) return MOUSEEVENTF_LEFTUP;
        return switch (button.toLowerCase(Locale.ROOT)) {
            case "right" -> MOUSEEVENTF_RIGHTUP;
            case "middle" -> MOUSEEVENTF_MIDDLEUP;
            default -> MOUSEEVENTF_LEFTUP;
        };
    }

    private int getAwtButtonMask(String button) {
        if (button == null) return InputEvent.BUTTON1_DOWN_MASK;
        return switch (button.toLowerCase(Locale.ROOT)) {
            case "right" -> InputEvent.BUTTON3_DOWN_MASK;
            case "middle" -> InputEvent.BUTTON2_DOWN_MASK;
            default -> InputEvent.BUTTON1_DOWN_MASK;
        };
    }
}

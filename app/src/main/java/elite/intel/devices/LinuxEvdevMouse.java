package elite.intel.devices;

import com.sun.jna.Native;
import elite.intel.devices.events.DeviceButtonEvent;
import elite.intel.eventbus.DeviceBus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.EOFException;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Reads mouse buttons straight from Linux evdev, for sessions where the display server cannot report them.
 * <p>
 * On a Wayland desktop a client cannot read the pointer outside its own focused surfaces, and a native Wayland
 * game is not an X window at all, so {@code SDL_GetGlobalMouseState} through XWayland reads nothing while the
 * game has the focus. The kernel's {@code /dev/input/eventN} nodes are downstream of the compositor and still
 * report every button transition, whichever window is focused. A node is opened only when its capability bitmap
 * includes the mouse buttons ({@code BTN_LEFT}), so keyboard interfaces and other input devices are left alone.
 * <p>
 * This mirrors {@link DeviceService}'s joystick path: the same five SDL button indices under
 * {@link DeviceService#MOUSE_DEVICE_ID}, published on {@link DeviceBus} on transition only. The readers are
 * daemon threads; the scanner runs every two seconds so a mouse connected after startup is picked up too.
 */
final class LinuxEvdevMouse implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(LinuxEvdevMouse.class);

    private static final Path DEV_INPUT = Path.of("/dev/input");
    private static final Path SYS_INPUT = Path.of("/sys/class/input");
    private static final Pattern EVENT_NODE = Pattern.compile("event\\d+");
    private static final long SCAN_INTERVAL_MS = 2000;

    private static final int EV_KEY = 1;

    /** Linux input event button codes and the SDL 0-based mouse button index each one reports. */
    private static final int BTN_LEFT = 0x110;      // SDL 0
    private static final int BTN_RIGHT = 0x111;     // SDL 2
    private static final int BTN_MIDDLE = 0x112;    // SDL 1
    private static final int BTN_SIDE = 0x113;      // SDL 3, X1 (back)
    private static final int BTN_EXTRA = 0x114;     // SDL 4, X2 (forward)

    /** Size of {@code struct input_event}: two timeval longs and three 32-bit fields. */
    private static final int EVENT_BYTES = Native.LONG_SIZE * 2 + 8;

    private final Map<String, Reader> readers = new ConcurrentHashMap<>();
    private volatile boolean running;
    private Thread scanner;

    /**
     * Opens the mouse devices present now and starts looking for more. False when no mouse device could be
     * opened (none present, or the process lacks permission), leaving the caller to try another source.
     */
    boolean start() {
        running = true;
        scan();
        if (readers.isEmpty()) {
            running = false;
            return false;
        }
        scanner = Thread.ofPlatform().name("evdev-mouse-scan").daemon().start(this::scanLoop);
        return true;
    }

    private void scanLoop() {
        while (running) {
            try {
                Thread.sleep(SCAN_INTERVAL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            scan();
        }
    }

    private synchronized void scan() {
        if (!running) return;
        Set<String> present = new HashSet<>();
        try (Stream<Path> nodes = Files.list(DEV_INPUT)) {
            List<Path> events = new ArrayList<>(nodes
                    .filter(p -> EVENT_NODE.matcher(p.getFileName().toString()).matches())
                    .toList());
            events.sort((a, b) -> a.getFileName().toString().compareTo(b.getFileName().toString()));
            for (Path event : events) {
                String name = event.getFileName().toString();
                present.add(name);
                if (readers.containsKey(name) || !nodeHasMouseButtons(name)) continue;
                open(name, event);
            }
        } catch (IOException e) {
            log.debug("Cannot list {}; keeping existing evdev mouse readers: {}", DEV_INPUT, e.getMessage());
            return;
        }
        for (Map.Entry<String, Reader> entry : new ArrayList<>(readers.entrySet())) {
            if (!present.contains(entry.getKey())) {
                entry.getValue().close();
                readers.remove(entry.getKey(), entry.getValue());
            }
        }
    }

    private void open(String name, Path event) {
        try {
            Reader reader = new Reader(name, event);
            readers.put(name, reader);
            reader.start();
            log.debug("Reading mouse buttons from {} ({})", event, name);
        } catch (IOException e) {
            log.debug("Cannot open evdev mouse {}: {}", event, e.getMessage());
        }
    }

    /**
     * Whether the sysfs key capability bitmap includes {@code BTN_LEFT}. The kernel prints the bitmap as
     * space-separated hex words, highest word first.
     */
    static boolean hasMouseButtons(String capabilityKey) {
        if (capabilityKey == null || capabilityKey.isBlank()) return false;
        String[] chunks = capabilityKey.trim().split("\\s+");
        int word = BTN_LEFT / 64;
        int bit = BTN_LEFT % 64;
        int index = chunks.length - 1 - word;
        if (index < 0 || index >= chunks.length) return false;
        try {
            long value = Long.parseUnsignedLong(chunks[index], 16);
            return ((value >>> bit) & 1L) != 0;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static boolean nodeHasMouseButtons(String eventName) {
        Path caps = SYS_INPUT.resolve(eventName).resolve("device/capabilities/key");
        try {
            return hasMouseButtons(Files.readString(caps, StandardCharsets.US_ASCII));
        } catch (IOException e) {
            return false;
        }
    }

    static int sdlButton(int evdevCode) {
        return switch (evdevCode) {
            case BTN_LEFT -> 0;
            case BTN_MIDDLE -> 1;
            case BTN_RIGHT -> 2;
            case BTN_SIDE -> 3;
            case BTN_EXTRA -> 4;
            default -> -1;
        };
    }

    @Override
    public void close() {
        running = false;
        if (scanner != null) {
            scanner.interrupt();
            scanner = null;
        }
        for (Reader reader : new ArrayList<>(readers.values())) {
            reader.close();
        }
        readers.clear();
    }

    private final class Reader {
        private final String name;
        private final Path event;
        private final InputStream in;
        private volatile boolean active = true;
        private volatile Thread thread;

        Reader(String name, Path event) throws IOException {
            this.name = name;
            this.event = event;
            this.in = new FileInputStream(event.toFile());
        }

        void start() {
            thread = Thread.ofPlatform().name("evdev-mouse-" + name).daemon().start(this::readLoop);
        }

        private void readLoop() {
            byte[] record = new byte[EVENT_BYTES];
            ByteBuffer buffer = ByteBuffer.wrap(record).order(ByteOrder.nativeOrder());
            try {
                while (running && active) {
                    readFully(in, record);
                    if (!active) break;
                    buffer.clear();
                    buffer.position(EVENT_BYTES - 8);
                    int type = Short.toUnsignedInt(buffer.getShort());
                    int code = Short.toUnsignedInt(buffer.getShort());
                    int value = buffer.getInt();
                    if (type != EV_KEY || value == 2) continue;   // 2 is key autorepeat
                    int sdlButton = sdlButton(code);
                    if (sdlButton < 0) continue;
                    DeviceBus.publish(new DeviceButtonEvent(DeviceService.MOUSE_DEVICE_ID, sdlButton, value != 0));
                }
            } catch (IOException e) {
                if (running) log.debug("evdev mouse {} stopped: {}", event, e.getMessage());
            } finally {
                closeQuietly();
                readers.remove(name, this);
            }
        }

        private void readFully(InputStream stream, byte[] target) throws IOException {
            int offset = 0;
            while (offset < target.length) {
                int read = stream.read(target, offset, target.length - offset);
                if (read < 0) throw new EOFException("evdev node closed");
                offset += read;
            }
        }

        void close() {
            active = false;
            closeQuietly();
            Thread t = thread;
            if (t != null && t != Thread.currentThread()) {
                t.interrupt();
                try {
                    t.join(500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        private void closeQuietly() {
            try {
                in.close();
            } catch (IOException ignored) {
                // Already closed or the device vanished; nothing left to release.
            }
        }
    }
}

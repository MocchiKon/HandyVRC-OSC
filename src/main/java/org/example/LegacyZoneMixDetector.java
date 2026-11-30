package org.example;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Notices when the SPS 1/2 parameters the app follows come from several sockets (or penetrators) at the same time.
 * <p>
 * The SPS 1/2 parameters are followed with one pattern ({@code *} stands for the name of the socket by default), and
 * every value that matches it drives the device as if it came from the same socket. That is fine while only one
 * socket is on, which VRCFury makes sure of in most setups: the receivers of a socket with a menu toggle are off while
 * the toggle is off, and turning one socket on turns the others off. Several sockets report at once with "Dual Mode"
 * or "Stealth Mode" on, with "Legacy Compatibility" turned off (SPS 2), or with sockets that have no menu toggle.
 * Their receivers are spheres of 1 m, so they all see the same penetrator, and their values get mixed: the device
 * jumps between them. Naming one socket in a custom avatar parameter avoids that.
 * <p>
 * Thread-safe: values arrive on the OSC thread, the reset comes with the avatar change on the same thread.
 */
final class LegacyZoneMixDetector
{
    /** How long a socket counts as reporting after its last value above 0. */
    static final long ACTIVE_WINDOW_MS = 2_000;

    /** When each socket (by the start of its addresses) last reported a value above 0. */
    private final Map<String, Long> lastActiveMs = new LinkedHashMap<>();
    private boolean reported;

    /**
     * @param address OSC address of a followed parameter, as received (characters OSC forbids replaced)
     * @param value   its value; above 0 while something is in range of the receiver
     * @return the names of the sockets (or penetrators) that report at the same time, the first time this happens
     * since the last {@link #reset}; otherwise an empty list
     */
    synchronized List<String> update(String address, float value, long nowMs)
    {
        int nameEnd = address.lastIndexOf('/');
        if (nameEnd <= 0)
        {
            return List.of();
        }
        String zone = address.substring(0, nameEnd + 1);
        if (!(value > 0))
        {
            lastActiveMs.remove(zone); // Nothing in range of this one any more
            return List.of();
        }
        lastActiveMs.put(zone, nowMs);
        lastActiveMs.values().removeIf(activeMs -> nowMs - activeMs > ACTIVE_WINDOW_MS);
        if (reported || lastActiveMs.size() < 2)
        {
            return List.of();
        }
        reported = true;
        return lastActiveMs.keySet().stream().map(LegacyZoneMixDetector::zoneName).toList();
    }

    /** Forgets everything, used when another avatar was loaded. */
    synchronized void reset()
    {
        lastActiveMs.clear();
        reported = false;
    }

    /** @return whether the address belongs to an SPS 1/2 orifice (socket) rather than a penetrator */
    static boolean isOrificeAddress(String address)
    {
        return address.contains("/OGB/Orf/");
    }

    /** @return the name of the socket of an address like {@code /avatar/parameters/OGB/Orf/<name>/} */
    private static String zoneName(String zone)
    {
        String withoutSlash = zone.substring(0, zone.length() - 1);
        return withoutSlash.substring(withoutSlash.lastIndexOf('/') + 1)
                .replace(OscAddressSanitizer.REPLACEMENT_CHAR, ' ');
    }
}

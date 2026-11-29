package org.example.processor;

import lombok.extern.slf4j.Slf4j;
import org.example.OscAddressPattern;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Calculates the penetration depth from the avatar parameters of SPS 3 (VRCFury), which replaced the
 * {@code OGB/Pen/...} and {@code OGB/Orf/...} parameters of SPS 2 with {@code OGB/Plug/<name>/...} and
 * {@code OGB/Socket/<name>/...}.
 * <p>
 * This is a port of the "advanced depth" calculation of OscGoesBrrr (see
 * {@code OscGoesBrrr/src/plugins/vrchat/main/AvatarZone.ts}). SPS 3 no longer sends a ready penetration amount.
 * Each plug and socket has a {@code DepthSelf} and a {@code DepthOthers} contact instead, and VRChat adds these
 * values to a contact:
 * <ul>
 *     <li>{@code <contact>}: proximity, above 0 while something is in range</li>
 *     <li>{@code <contact>_PointSeparation}: distance (world meters) between the socket and the base of the plug,
 *     -1 while there is no contact</li>
 *     <li>{@code <contact>_SenderLossyScaleZ} (socket only): length of an SPS 3 plug that is in the socket</li>
 *     <li>{@code <contact>_CollisionTag_SPS/Plug/<channel>} (socket only): set while the plug in the socket is
 *     an SPS 3 one</li>
 * </ul>
 * The depth is {@code 1 - separation / plugLength}. The length comes from:
 * <ul>
 *     <li>a plug: {@code LengthMult1 * LengthMult2} of the plug itself</li>
 *     <li>a socket with an SPS 3 plug in it: {@code <contact>_SenderLossyScaleZ}</li>
 *     <li>a socket with an older (SPS 2) plug in it: estimated from the separation, the proximity and the
 *     {@code DepthRadius} of the socket, and remembered while the plug is inside</li>
 * </ul>
 * Several plugs or sockets can be followed at once (the configured patterns may contain wildcards); the deepest
 * one is reported.
 * <p>
 * VRChat only sends a parameter over OSC when it changes, and {@code LengthMult1}, {@code LengthMult2} and
 * {@code DepthRadius} practically never do. Their current values are therefore read through OSCQuery and passed
 * to {@link #seed}. A value received over OSC always wins over a value read through OSCQuery.
 * <p>
 * A depth is only reported when it changed, like VRChat only sends a parameter that changed. The processors rely
 * on that: a value that repeats the one before it tells them that the user stopped moving. VRChat sends many other
 * values of a plug (its proximity, the velocity of the contact, ...) several times per frame, so reporting the
 * depth with each of them stops the device after a few movements. For the same reason a length that only jitters
 * (the scale of the avatar is measured with a contact, which is never perfectly still) does not change the depth.
 * <p>
 * All methods are thread-safe: OSC values arrive on the listener thread and OSCQuery values on the scanner thread.
 * The depth listener is called while the lock is held, so depths are always delivered in the order they were
 * calculated.
 */
@Slf4j
public class Sps3DepthTracker
{
    public static final String PLUG_PREFIX = "/avatar/parameters/OGB/Plug/";
    public static final String SOCKET_PREFIX = "/avatar/parameters/OGB/Socket/";

    public static final String DEPTH_SELF = "DepthSelf";
    public static final String DEPTH_OTHERS = "DepthOthers";
    private static final List<String> CONTACTS = List.of(DEPTH_SELF, DEPTH_OTHERS);

    private static final String POINT_SEPARATION_SUFFIX = "_PointSeparation";
    private static final String SENDER_LENGTH_SUFFIX = "_SenderLossyScaleZ";
    /** Collision tags of SPS 3 plugs; a set tag tells that the plug in the socket is an SPS 3 one. */
    private static final String NATIVE_PLUG_TAG_INFIX = "_CollisionTag_SPS/Plug/";
    private static final String LENGTH_MULTIPLIER_1 = "LengthMult1";
    private static final String LENGTH_MULTIPLIER_2 = "LengthMult2";
    private static final String DEPTH_RADIUS = "DepthRadius";

    /** Estimated lengths of older plugs above this (meters) are measurement errors. */
    private static final float MAX_ESTIMATED_PLUG_LENGTH = 3f;
    /**
     * Part of the plug length it has to change by before the new length is used: a length that jitters would
     * report a depth that (nearly) repeats the one before it, which looks like a stop (see the class comment).
     */
    private static final float LENGTH_JITTER_RATIO = 0.005f;
    /** Change (meters) of a plug length that is worth logging. */
    private static final float LENGTH_LOG_THRESHOLD = 0.005f;
    /** Minimum time between two requests for the values that are missing. */
    private static final long MISSING_VALUES_REQUEST_INTERVAL_MS = 5_000;
    /** The lenient OSC parser replaces characters OSC forbids (mostly spaces) with this one. */
    private static final char SANITIZED_CHARACTER = 0x01;

    private final List<OscAddressPattern> contactPatterns;
    private final Consumer<Float> depthListener;
    private final Runnable missingValuesListener;
    /** Plugs and sockets by the start of their addresses, for example {@code /avatar/parameters/OGB/Plug/Main/}. */
    private final Map<String, Zone> zones = new LinkedHashMap<>();
    /** Addresses of plugs and sockets that none of the patterns follow. */
    private final Set<String> ignoredZones = new HashSet<>();

    private float lastDepth;
    private long lastMissingValuesRequestMs;

    /**
     * @param contactPatterns       OSC patterns of the depth contacts to follow, for example
     *                              {@code /avatar/parameters/OGB/Plug/&#42;/DepthOthers}
     * @param depthListener         called with the penetration depth (0-1) of the followed plugs and sockets
     *                              whenever it changed
     * @param missingValuesListener called (at most every few seconds) while a depth cannot be calculated because
     *                              values that VRChat does not send on its own are missing
     */
    public Sps3DepthTracker(List<String> contactPatterns, Consumer<Float> depthListener, Runnable missingValuesListener)
    {
        this.contactPatterns = contactPatterns.stream().map(OscAddressPattern::new).toList();
        this.depthListener = depthListener;
        this.missingValuesListener = missingValuesListener;
    }

    /** @return whether the address belongs to an SPS 3 plug or socket */
    public static boolean isSps3Address(String address)
    {
        return address != null && (address.startsWith(PLUG_PREFIX) || address.startsWith(SOCKET_PREFIX));
    }

    /**
     * Applies the values that were received in one OSC packet. The depth is calculated after all of them were
     * applied. VRChat sends every parameter in a packet of its own though, so the proximity and the separation of
     * a contact usually arrive one after the other.
     *
     * @param valuesByAddress values by their OSC address; addresses that do not belong to SPS 3 are ignored
     */
    public synchronized void update(Map<String, Float> valuesByAddress)
    {
        apply(valuesByAddress, true, false);
    }

    /**
     * Applies the values that were read through OSCQuery. They only describe the moment they were read, so they
     * never replace a value that was received over OSC.
     */
    public synchronized void seed(Map<String, Float> valuesByAddress)
    {
        // Right after another avatar was loaded VRChat may still report the previous one for a moment. Its plugs
        // and sockets are gone from the next read, and would otherwise keep their last depth forever. One that
        // VRChat sent values for over OSC certainly exists, so it is kept.
        boolean removed = zones.entrySet().removeIf(zone -> zone.getValue().receivedOverOsc.isEmpty()
                && valuesByAddress.keySet().stream().noneMatch(address -> address.startsWith(zone.getKey())));
        apply(valuesByAddress, false, removed);
    }

    /**
     * Forgets everything, used when another avatar was loaded. The depth starts at 0 again; the caller tells the
     * processor, as that applies to the parameters of SPS 2 as well.
     */
    public synchronized void reset()
    {
        zones.clear();
        ignoredZones.clear();
        lastDepth = 0;
    }

    private void apply(Map<String, Float> valuesByAddress, boolean receivedOverOsc, boolean zonesRemoved)
    {
        boolean changed = zonesRemoved;
        for (Map.Entry<String, Float> entry : valuesByAddress.entrySet())
        {
            changed |= apply(entry.getKey(), entry.getValue(), receivedOverOsc);
        }
        if (!changed)
        {
            return;
        }
        float depth = 0;
        for (Zone zone : zones.values())
        {
            depth = Math.max(depth, depth(zone));
        }
        if (depth != lastDepth)
        {
            lastDepth = depth;
            depthListener.accept(depth);
        }
    }

    /** @return whether the value belongs to a followed plug or socket and was applied */
    private boolean apply(String address, Float value, boolean receivedOverOsc)
    {
        if (value == null || !isSps3Address(address))
        {
            return false;
        }
        boolean plug = address.startsWith(PLUG_PREFIX);
        int nameStart = (plug ? PLUG_PREFIX : SOCKET_PREFIX).length();
        int nameEnd = address.indexOf('/', nameStart);
        if (nameEnd <= nameStart || nameEnd == address.length() - 1)
        {
            return false; // Not a parameter of a plug or socket
        }
        Zone zone = zone(address.substring(0, nameEnd + 1), plug, address.substring(nameStart, nameEnd));
        if (zone == null)
        {
            return false;
        }
        String key = address.substring(nameEnd + 1);
        if (receivedOverOsc)
        {
            zone.receivedOverOsc.add(key);
        }
        else if (zone.receivedOverOsc.contains(key))
        {
            return false; // What VRChat sent is newer than what was read through OSCQuery
        }
        zone.values.put(key, value);
        return true;
    }

    /** @return the plug or socket with the given address, or null when none of the patterns follow it */
    private Zone zone(String zoneAddress, boolean plug, String name)
    {
        Zone zone = zones.get(zoneAddress);
        if (zone != null)
        {
            return zone;
        }
        if (ignoredZones.contains(zoneAddress))
        {
            return null;
        }
        List<String> followedContacts = CONTACTS.stream()
                .filter(contact -> contactPatterns.stream().anyMatch(pattern -> pattern.matches(zoneAddress + contact)))
                .toList();
        if (followedContacts.isEmpty())
        {
            ignoredZones.add(zoneAddress);
            return null;
        }
        zone = new Zone(plug, name.replace(SANITIZED_CHARACTER, ' '), followedContacts);
        zones.put(zoneAddress, zone);
        log.info("Found SPS 3 {} '{}', following {}", zone.kind(), zone.name, String.join(" and ", followedContacts));
        return zone;
    }

    private float depth(Zone zone)
    {
        float depth = 0;
        for (String contact : zone.followedContacts)
        {
            depth = Math.max(depth, depth(zone, contact));
        }
        return depth;
    }

    private float depth(Zone zone, String contact)
    {
        // The length of an older plug in a socket is estimated (and forgotten) here, so this has to run even
        // when there is no contact
        Float length = zone.plug ? plugLength(zone) : socketPlugLength(zone, contact);
        if (!zone.inContact(contact))
        {
            return 0;
        }
        if (length == null || !Float.isFinite(length) || length <= 0)
        {
            onLengthUnknown(zone, contact);
            return 0;
        }
        length = steadyLength(zone, contact, length);
        logLength(zone, contact, length);
        return Math.clamp(1 - zone.number(contact + POINT_SEPARATION_SUFFIX) / length, 0f, 1f);
    }

    /** @return the length that was used before unless the given one differs from it by more than its jitter */
    private static float steadyLength(Zone zone, String contact, float length)
    {
        Float used = zone.usedLengths.get(contact);
        if (used != null && Math.abs(length - used) <= used * LENGTH_JITTER_RATIO)
        {
            return used;
        }
        zone.usedLengths.put(contact, length);
        return length;
    }

    /** @return the length (world meters) of the plug, from the two multipliers VRCFury splits it into */
    private static Float plugLength(Zone zone)
    {
        Float multiplier1 = zone.number(LENGTH_MULTIPLIER_1);
        Float multiplier2 = zone.number(LENGTH_MULTIPLIER_2);
        return multiplier1 == null || multiplier2 == null ? null : multiplier1 * multiplier2;
    }

    /** @return the length (world meters) of the plug that is in the socket, or null when it is not known */
    private static Float socketPlugLength(Zone zone, String contact)
    {
        if (!zone.inContact(contact))
        {
            zone.estimatedLengths.remove(contact);
            return null;
        }
        if (zone.isNativePlug(contact))
        {
            // An SPS 3 plug tells its length
            zone.estimatedLengths.remove(contact);
            Float length = zone.number(contact + SENDER_LENGTH_SUFFIX);
            return length != null && length > 0 ? length : null;
        }
        float proximity = zone.number(contact);
        Float cached = zone.estimatedLengths.get(contact);
        if (proximity >= 1 && cached != null)
        {
            return cached; // The proximity is saturated while the plug is inside, nothing can be measured then
        }
        Float receiverRadius = zone.number(DEPTH_RADIUS);
        if (receiverRadius == null || receiverRadius <= 0)
        {
            return cached;
        }
        // An older plug sends a sphere around its base whose radius is its length. The first, saturated contact
        // gives a lower bound, which is kept until a measurement that is not saturated improves it.
        float estimate = zone.number(contact + POINT_SEPARATION_SUFFIX) - receiverRadius * (1 - proximity);
        if (estimate > 0 && estimate <= MAX_ESTIMATED_PLUG_LENGTH)
        {
            zone.estimatedLengths.put(contact, estimate);
            return estimate;
        }
        zone.estimatedLengths.remove(contact);
        return null;
    }

    private void onLengthUnknown(Zone zone, String contact)
    {
        // A value of 0 counts as missing too: right after an avatar was loaded VRChat reports the scale of the
        // avatar as 0 until it was measured, and when that was read too early it has to be read again
        boolean needsOscQueryValues = zone.plug
                ? !isPositive(zone.number(LENGTH_MULTIPLIER_1)) || !isPositive(zone.number(LENGTH_MULTIPLIER_2))
                : !zone.isNativePlug(contact) && !isPositive(zone.number(DEPTH_RADIUS));
        if (!needsOscQueryValues)
        {
            return; // The length is measured as soon as the plug moves
        }
        if (zone.warnedAboutMissingValues.add(contact))
        {
            log.warn("SPS 3 {} '{}' is in contact, but {} is not known yet, so the penetration depth cannot be"
                            + " calculated. VRChat only sends these values when they change, they are read through"
                            + " OSCQuery instead: make sure OSC is enabled in VRChat, or load your avatar again.",
                    zone.kind(), zone.name,
                    zone.plug ? LENGTH_MULTIPLIER_1 + "/" + LENGTH_MULTIPLIER_2 : DEPTH_RADIUS);
        }
        long now = System.currentTimeMillis();
        if (now - lastMissingValuesRequestMs >= MISSING_VALUES_REQUEST_INTERVAL_MS)
        {
            lastMissingValuesRequestMs = now;
            missingValuesListener.run();
        }
    }

    private static boolean isPositive(Float value)
    {
        return value != null && value > 0;
    }

    private static void logLength(Zone zone, String contact, float length)
    {
        Float logged = zone.loggedLengths.get(contact);
        if (logged != null && Math.abs(logged - length) < LENGTH_LOG_THRESHOLD)
        {
            return;
        }
        zone.loggedLengths.put(contact, length);
        zone.warnedAboutMissingValues.remove(contact);
        float centimeters = Math.round(length * 1000) / 10f;
        if (zone.plug)
        {
            log.info("SPS 3 plug '{}': length {}cm", zone.name, centimeters);
        }
        else
        {
            log.info("SPS 3 socket '{}' ({}): length of the plug {}cm ({})", zone.name, contact, centimeters,
                    zone.isNativePlug(contact) ? "SPS 3 plug" : "older plug, estimated");
        }
    }

    /** One plug or socket of the avatar. */
    private static final class Zone
    {
        private final boolean plug;
        private final String name;
        private final List<String> followedContacts;
        /** Newest value of every parameter of the plug or socket, by the part of the address after its name. */
        private final Map<String, Float> values = new HashMap<>();
        private final Set<String> receivedOverOsc = new HashSet<>();
        /** Estimated length of the older plug that is in the socket, by contact. */
        private final Map<String, Float> estimatedLengths = new HashMap<>();
        /** Length the depth of a contact is calculated with (see {@link #steadyLength}), by contact. */
        private final Map<String, Float> usedLengths = new HashMap<>();
        private final Map<String, Float> loggedLengths = new HashMap<>();
        private final Set<String> warnedAboutMissingValues = new HashSet<>();

        private Zone(boolean plug, String name, List<String> followedContacts)
        {
            this.plug = plug;
            this.name = name;
            this.followedContacts = followedContacts;
        }

        private String kind()
        {
            return plug ? "plug" : "socket";
        }

        /** @return the value, or null when it was not received yet or is not a usable number */
        private Float number(String key)
        {
            Float value = values.get(key);
            return value != null && Float.isFinite(value) ? value : null;
        }

        /** The separation is -1 without a contact, and can be 0 until the contact turns on for the first time. */
        private boolean inContact(String contact)
        {
            Float proximity = number(contact);
            Float separation = number(contact + POINT_SEPARATION_SUFFIX);
            return proximity != null && proximity > 0 && separation != null && separation >= 0;
        }

        private boolean isNativePlug(String contact)
        {
            String prefix = contact + NATIVE_PLUG_TAG_INFIX;
            for (Map.Entry<String, Float> entry : values.entrySet())
            {
                if (entry.getKey().startsWith(prefix) && entry.getValue() > 0)
                {
                    return true;
                }
            }
            return false;
        }
    }
}

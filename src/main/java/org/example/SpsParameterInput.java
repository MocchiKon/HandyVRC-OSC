package org.example;

import lombok.extern.slf4j.Slf4j;
import org.example.config.ConfigProperties;
import org.example.oscquery.OscQueryNode;
import org.example.processor.ParameterProcessor;
import org.example.processor.Sps3DepthTracker;
import org.example.processor.SpsType;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Feeds the processor with the SPS avatar parameters VRChat sends, whichever SPS version the avatar was built with.
 * <p>
 * SPS 2 and SPS 3 use different addresses ({@code OGB/Pen} and {@code OGB/Orf} against {@code OGB/Plug} and
 * {@code OGB/Socket}), and an avatar only sends the ones of its version. Both are therefore listened for at the same
 * time, so the user does not have to tell which version the avatar uses, and switching between avatars of both
 * versions just works:
 * <ul>
 *     <li><b>SPS 2</b>: the penetration amount is sent ready to use (PENETRATOR), or is calculated by the processor
 *     from the root and the tip proximity of the penetrator (ORIFICE).</li>
 *     <li><b>SPS 3</b>: the depth is calculated by {@link Sps3DepthTracker} from several parameters of a plug or
 *     socket. Some of them are never sent on their own, their values are read through OSCQuery and passed to
 *     {@link #seed}.</li>
 * </ul>
 */
@Slf4j
final class SpsParameterInput
{
    /** Sent by VRChat (with the avatar ID) when another avatar was loaded. */
    static final String AVATAR_CHANGE_ADDRESS = "/avatar/change";

    private final Sps3DepthTracker sps3Tracker;
    private final ParameterProcessor processor;
    private final Runnable rescanRequest;
    private final List<Runnable> unregisterListeners = new ArrayList<>();
    private final LegacyZoneMixDetector zoneMix = new LegacyZoneMixDetector();

    private SpsParameterInput(Sps3DepthTracker sps3Tracker, ParameterProcessor processor, Runnable rescanRequest)
    {
        this.sps3Tracker = sps3Tracker;
        this.processor = processor;
        this.rescanRequest = rescanRequest;
    }

    /**
     * Registers the listeners for the avatar parameters that drive the app.
     *
     * @param rescanRequest asks for the avatar parameters to be read through OSCQuery again (they are passed to
     *                      {@link #seed} then); called when another avatar was loaded or a value is missing
     */
    static SpsParameterInput register(OscListener osc, ConfigProperties config, ParameterProcessor processor,
                                      Runnable rescanRequest)
    {
        List<String> sps3Parameters = config.sps3Parameters();
        var tracker = sps3Parameters.isEmpty()
                ? null
                : new Sps3DepthTracker(sps3Parameters, processor::actOnValueChange, rescanRequest);
        var input = new SpsParameterInput(tracker, processor, rescanRequest);
        input.registerLegacyListener(osc, config, processor);
        if (tracker != null)
        {
            log.info("Following the SPS 3 depth contact(s) {}", sps3Parameters);
        }
        input.unregisterListeners.add(osc.registerMessageListener(
                address -> AVATAR_CHANGE_ADDRESS.equals(address) || Sps3DepthTracker.isSps3Address(address),
                input::onMessages));
        return input;
    }

    /**
     * VRChat sends the root and the tip proximity of a penetrator in the same OSC packet, so in ORIFICE mode both
     * are passed to the processor together.
     */
    private void registerLegacyListener(OscListener osc, ConfigProperties config, ParameterProcessor processor)
    {
        List<String> rootParameters = config.legacyParameters();
        if (rootParameters.isEmpty())
        {
            return; // A custom avatar parameter that only names SPS 3 contacts
        }
        registerZoneMixCheck(osc, rootParameters);
        if (config.spsType() == SpsType.PENETRATOR)
        {
            log.info("Listening for the SPS 1/2 penetration parameter(s) {}", rootParameters);
            unregisterListeners.add(osc.registerPacketListener(rootParameters, values ->
            {
                Float penetration = firstValue(values, rootParameters);
                if (penetration != null)
                {
                    processor.actOnValueChange(penetration);
                }
            }));
            return;
        }
        List<String> tipParameters = config.legacyTipParameters();
        log.info("SPS 1/2: the penetrator length will be auto-detected from root proximity {} and tip proximity {}",
                rootParameters, tipParameters);
        List<String> parameters = new ArrayList<>(rootParameters);
        parameters.addAll(tipParameters);
        unregisterListeners.add(osc.registerPacketListener(parameters, values ->
                processor.actOnProximityChange(firstValue(values, rootParameters), firstValue(values, tipParameters))));
    }

    /**
     * Warns (once per avatar) when the SPS 1/2 parameters come from several sockets or penetrators at the same time,
     * because their values get mixed then (see {@link LegacyZoneMixDetector}).
     */
    private void registerZoneMixCheck(OscListener osc, List<String> rootParameters)
    {
        List<OscAddressPattern> patterns = rootParameters.stream().map(OscAddressPattern::new).toList();
        // Most of what VRChat sends is ruled out by the fixed start of the patterns, without the costlier matching
        List<String> prefixes = rootParameters.stream().map(SpsParameterInput::literalPrefix).toList();
        unregisterListeners.add(osc.registerMessageListener(address ->
        {
            for (int i = 0; i < patterns.size(); i++)
            {
                if (address.startsWith(prefixes.get(i)) && patterns.get(i).matches(address))
                {
                    return true;
                }
            }
            return false;
        }, this::checkForMixedZones));
    }

    /** Visible for tests. */
    void checkForMixedZones(Map<String, Object> argumentsByAddress)
    {
        long now = System.currentTimeMillis();
        argumentsByAddress.forEach((address, argument) ->
        {
            Float value = toFloat(argument);
            if (value == null)
            {
                return;
            }
            List<String> names = zoneMix.update(address, value, now);
            if (names.isEmpty())
            {
                return;
            }
            boolean orifice = LegacyZoneMixDetector.isOrificeAddress(address);
            log.warn("The SPS 1/2 {} '{}' report at the same time, so their values get mixed and the device can jump"
                            + " between them. Turn on only one {} in the SPS menu of your avatar, or check 'Use a custom"
                            + " avatar parameter' and name one of them, for example {}",
                    orifice ? "sockets" : "penetrators", String.join("', '", names), orifice ? "socket" : "penetrator",
                    address.replace(OscAddressSanitizer.REPLACEMENT_CHAR, ' '));
        });
    }

    /** @return the part of an OSC pattern before its first wildcard, as received addresses spell it */
    private static String literalPrefix(String pattern)
    {
        int end = pattern.length();
        for (char wildcard : new char[]{'*', '?', '[', '{'})
        {
            int index = pattern.indexOf(wildcard);
            if (index >= 0)
            {
                end = Math.min(end, index);
            }
        }
        return OscAddressSanitizer.sanitizeAddress(pattern.substring(0, end));
    }

    /**
     * Passes the values VRChat reports through OSCQuery to the SPS 3 depth calculation. They are only used for the
     * parameters VRChat did not send over OSC yet.
     */
    void seed(Collection<OscQueryNode> parameters)
    {
        if (sps3Tracker == null)
        {
            return;
        }
        Map<String, Float> values = new HashMap<>();
        for (OscQueryNode parameter : parameters)
        {
            if (parameter.value() != null && Sps3DepthTracker.isSps3Address(parameter.path()))
            {
                // The addresses received over OSC have the characters OSC forbids replaced, so these need it too
                values.put(OscAddressSanitizer.sanitizeAddress(parameter.path()), parameter.value());
            }
        }
        sps3Tracker.seed(values); // Also when empty: the avatar may have no plugs and sockets any more
    }

    void unregister()
    {
        unregisterListeners.forEach(Runnable::run);
        unregisterListeners.clear();
    }

    /** Handles the SPS 3 parameters (and the avatar change) of one OSC packet. Visible for tests. */
    void onMessages(Map<String, Object> argumentsByAddress)
    {
        if (argumentsByAddress.containsKey(AVATAR_CHANGE_ADDRESS))
        {
            log.info("Another avatar was loaded in VRChat, reading its parameters");
            zoneMix.reset();
            if (sps3Tracker != null)
            {
                sps3Tracker.reset();
            }
            // The last value of the previous avatar says nothing about the new one, which only sends its values
            // once they change. Without this the device (and the value shown) would stay where they were.
            processor.actOnValueChange(0f);
            rescanRequest.run();
        }
        if (sps3Tracker == null)
        {
            return;
        }
        Map<String, Float> values = new HashMap<>();
        argumentsByAddress.forEach((address, argument) ->
        {
            Float value = toFloat(argument);
            if (value != null)
            {
                values.put(address, value);
            }
        });
        if (!values.isEmpty())
        {
            sps3Tracker.update(values);
        }
    }

    /** VRChat sends bool parameters as OSC true/false, which count as 1 and 0 like they do in the animator. */
    private static Float toFloat(Object argument)
    {
        if (argument instanceof Number number)
        {
            return number.floatValue();
        }
        if (argument instanceof Boolean flag)
        {
            return flag ? 1f : 0f;
        }
        return null;
    }

    private static Float firstValue(Map<String, Float> values, List<String> parameters)
    {
        for (String parameter : parameters)
        {
            Float value = values.get(parameter);
            if (value != null)
            {
                return value;
            }
        }
        return null;
    }
}

package org.example;

import lombok.extern.slf4j.Slf4j;
import org.example.oscquery.OscQueryNode;
import org.example.oscquery.OscQueryServiceProfile;
import org.example.oscquery.OscQueryTreeClient;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * Turns on the haptic contacts that VRCFury keeps switched off until an app asks for them, the same way OscGoesBrrr
 * does.
 * <p>
 * VRCFury adds a bool parameter to avatars with SPS that switches some of their haptic contacts on: they only report
 * anything while it is true (and only for the wearer). It is not synced, starts out false and is false again every
 * time the avatar is loaded, so it is set to true every {@link #SEND_INTERVAL_MS} ms. Which contacts it switches
 * depends on the VRCFury version the avatar was built with:
 * <ul>
 *     <li>{@code OGB_ENABLED} (SPS 2 avatars, built with VRCFury 1.1349 to 1.1442): all contacts of plugs and
 *     sockets, including the {@code OGB/Pen} and {@code OGB/Orf} parameters this app reads. Without it such an avatar
 *     never moves the device.</li>
 *     <li>{@code OGB/Enabled} (SPS 3, VRCFury 1.1443 and newer): only the touch contacts. The depth contacts this
 *     app follows always work.</li>
 * </ul>
 * The parameter is only set when the avatar has it. Which parameters the avatar has is read through OSCQuery
 * ({@link #onAvatarParameters}) or seen in the OSC messages VRChat sends ({@link #onMessages}). The messages go to the
 * OSC input of the VRChat instance the parameters were read from (the {@code HOST_INFO} of its OSCQuery service), or
 * to {@link #DEFAULT_VRCHAT_INPUT} while that is unknown.
 * <p>
 * Everything runs on one daemon thread of its own, so neither the OSC thread nor the OSCQuery scan ever waits for it.
 */
@Slf4j
final class OgbEnabledSender implements AutoCloseable
{
    static final String OGB_ENABLED_ADDRESS = "/avatar/parameters/OGB_ENABLED";
    static final String OGB_SLASH_ENABLED_ADDRESS = "/avatar/parameters/OGB/Enabled";
    /** The parameters that switch the haptic contacts on: the one of SPS 3 and the one of SPS 2. */
    static final List<String> ENABLED_ADDRESSES = List.of(OGB_SLASH_ENABLED_ADDRESS, OGB_ENABLED_ADDRESS);
    private static final Map<String, byte[]> TRUE_MESSAGES = Map.of(
            OGB_SLASH_ENABLED_ADDRESS, trueMessage(OGB_SLASH_ENABLED_ADDRESS),
            OGB_ENABLED_ADDRESS, trueMessage(OGB_ENABLED_ADDRESS));
    static final long SEND_INTERVAL_MS = 5_000;
    /** Where VRChat receives OSC messages unless it was started with another {@code --osc} port. */
    static final InetSocketAddress DEFAULT_VRCHAT_INPUT = new InetSocketAddress("127.0.0.1", 9000);
    private static final Duration HOST_INFO_TIMEOUT = Duration.ofSeconds(3);
    private static final String PARAMETER_PREFIX = "/avatar/parameters/";

    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(runnable ->
    {
        Thread thread = new Thread(runnable, "OGB-Enabled-Sender");
        thread.setDaemon(true);
        return thread;
    });
    private final Function<OscQueryServiceProfile, InetSocketAddress> oscInputResolver;
    private final InetSocketAddress defaultInput;
    private final long intervalMs;
    private Runnable unregisterListener = () -> {};

    // Only used on the executor thread
    /** The parameters of {@link #ENABLED_ADDRESSES} the current avatar has. */
    private final Set<String> presentAddresses = new LinkedHashSet<>();
    /** The service whose OSC input was read, so that it is only read again for another (or restarted) VRChat. */
    private OscQueryServiceProfile resolvedService;
    /** The OSC input of {@link #resolvedService}, or null when it is not known (the default input is used). */
    private InetSocketAddress resolvedInput;
    /** The last service whose OSC input could not be read, so that this is only logged once. */
    private OscQueryServiceProfile unresolvedService;
    /** Sends to whichever VRChat input is current; opened with the first message. */
    private DatagramSocket socket;
    private InetSocketAddress loggedTarget;
    private boolean sendFailureLogged;
    private boolean closed;

    /**
     * @param oscInputResolver reads the OSC input of a VRChat OSCQuery service, null when it cannot be read
     * @param defaultInput     where the messages go while the OSC input of VRChat is not known
     * @param intervalMs       how often the parameters are set to true
     */
    OgbEnabledSender(Function<OscQueryServiceProfile, InetSocketAddress> oscInputResolver,
                     InetSocketAddress defaultInput, long intervalMs)
    {
        this.oscInputResolver = oscInputResolver;
        this.defaultInput = defaultInput;
        this.intervalMs = intervalMs;
        executor.scheduleAtFixedRate(this::sendToPresentParameters, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
    }

    /**
     * Starts keeping the parameters on, learning from the OSC messages VRChat sends to {@code osc} as well. The
     * avatar parameters read through OSCQuery have to be passed to {@link #onAvatarParameters}.
     */
    static OgbEnabledSender register(OscListener osc)
    {
        var treeClient = new OscQueryTreeClient(HOST_INFO_TIMEOUT);
        var sender = new OgbEnabledSender(treeClient::fetchOscInput, DEFAULT_VRCHAT_INPUT, SEND_INTERVAL_MS);
        sender.listenTo(osc);
        return sender;
    }

    /** Learns from the OSC messages VRChat sends to {@code osc} until closed. Visible for tests. */
    void listenTo(OscListener osc)
    {
        unregisterListener = osc.registerMessageListener(
                address -> SpsParameterInput.AVATAR_CHANGE_ADDRESS.equals(address) || ENABLED_ADDRESSES.contains(address),
                this::onMessages);
    }

    /**
     * Takes note of the avatar parameters VRChat reports through OSCQuery. Called with every scan, and sets the
     * parameters right away when they are not on yet.
     *
     * @param service    the OSCQuery service (VRChat) the parameters were read from
     * @param parameters all parameters of the avatar that is currently loaded
     */
    void onAvatarParameters(OscQueryServiceProfile service, Collection<OscQueryNode> parameters)
    {
        Map<String, Float> values = new LinkedHashMap<>();
        for (OscQueryNode parameter : parameters)
        {
            if (ENABLED_ADDRESSES.contains(parameter.path()))
            {
                values.put(parameter.path(), parameter.value());
            }
        }
        runOnSenderThread(() ->
        {
            updatePresentAddresses(values.keySet());
            if (!values.isEmpty() && !service.equals(resolvedService))
            {
                resolveOscInput(service);
            }
            values.forEach((address, value) ->
            {
                if (value == null || value < 0.5f)
                {
                    send(address);
                }
            });
        });
    }

    /**
     * Handles the OSC messages of one packet: another avatar forgets the parameters of the previous one until it
     * was read, and a parameter VRChat reports as false is set to true right away. Visible for tests.
     */
    void onMessages(Map<String, Object> argumentsByAddress)
    {
        Map<String, Object> arguments = Map.copyOf(argumentsByAddress);
        runOnSenderThread(() ->
        {
            if (arguments.containsKey(SpsParameterInput.AVATAR_CHANGE_ADDRESS))
            {
                // Sending to an avatar that does not have the parameter would be harmless, but it is only sent to
                // avatars that have it, like OscGoesBrrr does. The rescan of the new avatar tells soon enough.
                presentAddresses.clear();
            }
            for (String address : ENABLED_ADDRESSES)
            {
                Object argument = arguments.get(address);
                if (argument == null)
                {
                    continue;
                }
                Set<String> present = new LinkedHashSet<>(presentAddresses);
                present.add(address);
                updatePresentAddresses(present);
                if (!isOn(argument))
                {
                    send(address);
                }
            }
        });
    }

    /** Stops sending. The parameters are left as they are, they are false again once the avatar is loaded again. */
    @Override
    public void close()
    {
        unregisterListener.run();
        runOnSenderThread(() ->
        {
            closed = true; // A task queued after this one must not open the socket again
            closeSocket();
        });
        executor.shutdown();
    }

    private void runOnSenderThread(Runnable task)
    {
        try
        {
            executor.execute(task);
        }
        catch (RejectedExecutionException e)
        {
            // Closed: a scan or an OSC packet that arrives while stopping is not needed any more
        }
    }

    private void sendToPresentParameters()
    {
        try
        {
            presentAddresses.forEach(this::send);
        }
        catch (RuntimeException e)
        {
            // Never let an exception escape, the timer would stop for good
            log.error("Could not set the VRCFury haptics parameters", e);
        }
    }

    private void updatePresentAddresses(Set<String> addresses)
    {
        if (presentAddresses.equals(addresses))
        {
            return;
        }
        presentAddresses.clear();
        presentAddresses.addAll(addresses);
        if (!addresses.isEmpty())
        {
            String names = String.join(" and ", addresses.stream()
                    .map(address -> address.substring(PARAMETER_PREFIX.length())).toList());
            log.info("The avatar has {} (VRCFury), which keeps its haptic contacts off until an app turns it on."
                    + " Turning it on every {} seconds.", names, TimeUnit.MILLISECONDS.toSeconds(intervalMs));
        }
    }

    private void resolveOscInput(OscQueryServiceProfile service)
    {
        InetSocketAddress input = oscInputResolver.apply(service);
        if (input == null)
        {
            if (!service.equals(unresolvedService))
            {
                unresolvedService = service;
                log.info("Could not read where VRChat receives OSC messages from its OSCQuery service, sending to"
                        + " {}:{} (VRChat's default)", defaultInput.getHostString(), defaultInput.getPort());
            }
            // Another VRChat (or VRChat restarted): what was read from the previous one may be wrong now
            resolvedService = null;
            resolvedInput = null;
            return; // Read again with the next scan
        }
        resolvedService = service;
        resolvedInput = input;
    }

    private void send(String address)
    {
        if (closed)
        {
            return;
        }
        InetSocketAddress target = Objects.requireNonNullElse(resolvedInput, defaultInput);
        byte[] message = TRUE_MESSAGES.get(address);
        try
        {
            if (socket == null)
            {
                socket = new DatagramSocket();
            }
            socket.send(new DatagramPacket(message, message.length, target));
            if (!target.equals(loggedTarget))
            {
                loggedTarget = target;
                log.info("Sending the VRCFury haptics parameters to VRChat at {}:{}", target.getHostString(),
                        target.getPort());
            }
            sendFailureLogged = false;
        }
        catch (IOException e)
        {
            if (!sendFailureLogged)
            {
                sendFailureLogged = true;
                log.warn("Could not send {} to VRChat at {}:{}: {}", address, target.getHostString(), target.getPort(),
                        e.getMessage());
            }
            closeSocket(); // Opened again with the next attempt
        }
    }

    private void closeSocket()
    {
        if (socket != null)
        {
            socket.close();
            socket = null;
        }
    }

    /**
     * Encodes the OSC message that sets a bool parameter to true. It carries no argument data, the type tag
     * {@code T} alone says true. JavaOSC is not used for it: it builds a new serializer for every message it sends,
     * which logs a stack trace each time (at debug level) because the AWT color type is not available.
     *
     * @param address OSC address of the parameter (ASCII)
     */
    static byte[] trueMessage(String address)
    {
        ByteArrayOutputStream message = new ByteArrayOutputStream();
        writeOscString(message, address);
        writeOscString(message, ",T");
        return message.toByteArray();
    }

    /** Writes an OSC string: the text, terminated by a zero and padded with zeros to a multiple of four bytes. */
    private static void writeOscString(ByteArrayOutputStream message, String text)
    {
        byte[] bytes = text.getBytes(StandardCharsets.US_ASCII);
        message.writeBytes(bytes);
        message.writeBytes(new byte[4 - bytes.length % 4]);
    }

    /** VRChat sends bool parameters as OSC true/false; a number counts as on from 0.5 like in the animator. */
    private static boolean isOn(Object argument)
    {
        if (argument instanceof Boolean flag)
        {
            return flag;
        }
        return argument instanceof Number number && number.floatValue() >= 0.5f;
    }
}

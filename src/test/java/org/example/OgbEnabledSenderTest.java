package org.example;

import com.illposed.osc.BufferBytesReceiver;
import com.illposed.osc.OSCMessage;
import com.illposed.osc.OSCSerializer;
import com.illposed.osc.OSCSerializerAndParserBuilder;
import org.example.oscquery.OscQueryNode;
import org.example.oscquery.OscQueryServiceProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Lets the sender talk to a fake VRChat (an {@link OscListener} on a free port) and checks which parameters it turns
 * on, where it sends them and when it stops.
 */
class OgbEnabledSenderTest
{
    private static final long INTERVAL_MS = 100;
    private static final long RECEIVE_TIMEOUT_MS = 2000;
    private static final OscQueryServiceProfile VRCHAT =
            new OscQueryServiceProfile("VRChat-Client-Test", List.of(InetAddress.getLoopbackAddress()), 1234);
    private static final OscQueryNode SPS2_PENETRATOR =
            new OscQueryNode("/avatar/parameters/OGB/Pen/Main/PenOthers", "f", 3, 0f);

    /** Every message the fake VRChat received, as address and argument. */
    private final List<Map.Entry<String, Object>> received = new CopyOnWriteArrayList<>();
    private OscListener vrchat;
    private InetSocketAddress vrchatInput;
    private OgbEnabledSender sender;

    @BeforeEach
    void setUp() throws IOException
    {
        int port;
        try (DatagramSocket socket = new DatagramSocket(0))
        {
            port = socket.getLocalPort();
        }
        vrchat = new OscListener(port);
        vrchat.registerMessageListener(address -> true,
                arguments -> arguments.forEach((address, argument) -> received.add(Map.entry(address, argument))));
        vrchatInput = new InetSocketAddress("127.0.0.1", port);
    }

    @AfterEach
    void tearDown()
    {
        if (sender != null)
        {
            sender.close();
        }
        vrchat.close();
    }

    @Test
    void turnsOnTheSps2ParameterOfAnAvatarThatHasIt() throws InterruptedException
    {
        sender = new OgbEnabledSender(service -> vrchatInput, unusedInput(), INTERVAL_MS);

        sender.onAvatarParameters(VRCHAT, List.of(SPS2_PENETRATOR, enabledNode(OgbEnabledSender.OGB_ENABLED_ADDRESS, 0f)));

        awaitMessages(OgbEnabledSender.OGB_ENABLED_ADDRESS, 1);
        assertThat(received).allSatisfy(message ->
        {
            assertThat(message.getKey()).isEqualTo(OgbEnabledSender.OGB_ENABLED_ADDRESS);
            assertThat(message.getValue()).isEqualTo(Boolean.TRUE);
        });
    }

    @Test
    void turnsOnTheSps3ParameterOfAnAvatarThatHasIt() throws InterruptedException
    {
        sender = new OgbEnabledSender(service -> vrchatInput, unusedInput(), INTERVAL_MS);

        sender.onAvatarParameters(VRCHAT, List.of(enabledNode(OgbEnabledSender.OGB_SLASH_ENABLED_ADDRESS, 0f)));

        awaitMessages(OgbEnabledSender.OGB_SLASH_ENABLED_ADDRESS, 1);
        assertThat(received).extracting(Map.Entry::getKey).containsOnly(OgbEnabledSender.OGB_SLASH_ENABLED_ADDRESS);
    }

    @Test
    void keepsTheParameterOnBecauseVrchatResetsItWhenTheAvatarIsLoadedAgain() throws InterruptedException
    {
        sender = new OgbEnabledSender(service -> vrchatInput, unusedInput(), INTERVAL_MS);

        // Already on: nothing is sent right away, but it is sent again with every interval
        sender.onAvatarParameters(VRCHAT, List.of(enabledNode(OgbEnabledSender.OGB_ENABLED_ADDRESS, 1f)));

        awaitMessages(OgbEnabledSender.OGB_ENABLED_ADDRESS, 3);
    }

    @Test
    void sendsNothingToAnAvatarWithoutTheParameters() throws InterruptedException
    {
        sender = new OgbEnabledSender(service -> vrchatInput, vrchatInput, INTERVAL_MS);

        sender.onAvatarParameters(VRCHAT, List.of(SPS2_PENETRATOR));

        Thread.sleep(INTERVAL_MS * 4);
        assertThat(received).isEmpty();
    }

    @Test
    void stopsAfterAnotherAvatarWasLoadedUntilItIsKnownToHaveTheParameter() throws InterruptedException
    {
        sender = new OgbEnabledSender(service -> vrchatInput, unusedInput(), INTERVAL_MS);
        sender.onAvatarParameters(VRCHAT, List.of(enabledNode(OgbEnabledSender.OGB_ENABLED_ADDRESS, 0f)));
        awaitMessages(OgbEnabledSender.OGB_ENABLED_ADDRESS, 1);

        sender.onMessages(Map.of(SpsParameterInput.AVATAR_CHANGE_ADDRESS, "avtr_other"));
        awaitQuiet();
        int afterChange = received.size();
        Thread.sleep(INTERVAL_MS * 4);
        assertThat(received).as("messages to the new avatar before it was read").hasSize(afterChange);

        // The rescan of the new avatar finds the parameter again
        sender.onAvatarParameters(VRCHAT, List.of(enabledNode(OgbEnabledSender.OGB_ENABLED_ADDRESS, 0f)));
        awaitMessages(OgbEnabledSender.OGB_ENABLED_ADDRESS, afterChange + 1);
    }

    @Test
    void stopsWhenTheNewAvatarDoesNotHaveTheParameter() throws InterruptedException
    {
        sender = new OgbEnabledSender(service -> vrchatInput, unusedInput(), INTERVAL_MS);
        sender.onAvatarParameters(VRCHAT, List.of(enabledNode(OgbEnabledSender.OGB_ENABLED_ADDRESS, 0f)));
        awaitMessages(OgbEnabledSender.OGB_ENABLED_ADDRESS, 1);

        sender.onAvatarParameters(VRCHAT, List.of(SPS2_PENETRATOR));
        awaitQuiet();
        int afterScan = received.size();
        Thread.sleep(INTERVAL_MS * 4);

        assertThat(received).hasSize(afterScan);
    }

    @Test
    void turnsOnAParameterVrchatReportsAsOffOverOsc() throws InterruptedException
    {
        // Nothing read through OSCQuery (it may be off): the OSC input of VRChat is not known, the default is used
        sender = new OgbEnabledSender(service -> null, vrchatInput, 60_000);

        sender.onMessages(Map.of(OgbEnabledSender.OGB_SLASH_ENABLED_ADDRESS, Boolean.FALSE));

        awaitMessages(OgbEnabledSender.OGB_SLASH_ENABLED_ADDRESS, 1);
        assertThat(received).singleElement().satisfies(message ->
                assertThat(message.getValue()).isEqualTo(Boolean.TRUE));
    }

    @Test
    void doesNotAnswerAParameterVrchatReportsAsOnButKeepsItOn() throws InterruptedException
    {
        sender = new OgbEnabledSender(service -> null, vrchatInput, INTERVAL_MS * 3);

        sender.onMessages(Map.of(OgbEnabledSender.OGB_ENABLED_ADDRESS, Boolean.TRUE));
        Thread.sleep(INTERVAL_MS);
        assertThat(received).as("nothing sent right away for a parameter that is on").isEmpty();

        awaitMessages(OgbEnabledSender.OGB_ENABLED_ADDRESS, 1);
    }

    @Test
    void sendsToTheDefaultInputWhenTheOscInputOfVrchatCannotBeRead() throws InterruptedException
    {
        sender = new OgbEnabledSender(service -> null, vrchatInput, INTERVAL_MS);

        sender.onAvatarParameters(VRCHAT, List.of(enabledNode(OgbEnabledSender.OGB_ENABLED_ADDRESS, 0f)));

        awaitMessages(OgbEnabledSender.OGB_ENABLED_ADDRESS, 1);
    }

    @Test
    void readsTheOscInputOfVrchatOnlyOncePerService() throws InterruptedException
    {
        List<OscQueryServiceProfile> resolved = new CopyOnWriteArrayList<>();
        Function<OscQueryServiceProfile, InetSocketAddress> resolver = service ->
        {
            resolved.add(service);
            return vrchatInput;
        };
        sender = new OgbEnabledSender(resolver, unusedInput(), INTERVAL_MS);
        List<OscQueryNode> parameters = List.of(enabledNode(OgbEnabledSender.OGB_ENABLED_ADDRESS, 0f));

        sender.onAvatarParameters(VRCHAT, parameters);
        sender.onAvatarParameters(VRCHAT, parameters);
        var restartedVrchat = new OscQueryServiceProfile("VRChat-Client-Test", VRCHAT.addresses(), 5678);
        sender.onAvatarParameters(restartedVrchat, parameters);
        awaitMessages(OgbEnabledSender.OGB_ENABLED_ADDRESS, 3);

        assertThat(resolved).containsExactly(VRCHAT, restartedVrchat);
    }

    @Test
    void stopsSendingWhenClosed() throws InterruptedException
    {
        sender = new OgbEnabledSender(service -> vrchatInput, unusedInput(), INTERVAL_MS);
        sender.onAvatarParameters(VRCHAT, List.of(enabledNode(OgbEnabledSender.OGB_ENABLED_ADDRESS, 0f)));
        awaitMessages(OgbEnabledSender.OGB_ENABLED_ADDRESS, 2);

        sender.close();
        awaitQuiet();
        int afterClose = received.size();
        Thread.sleep(INTERVAL_MS * 4);

        assertThat(received).hasSize(afterClose);
        // Scans and OSC packets that arrive after closing are ignored instead of failing
        sender.onAvatarParameters(VRCHAT, List.of(enabledNode(OgbEnabledSender.OGB_ENABLED_ADDRESS, 0f)));
        sender.onMessages(Map.of(OgbEnabledSender.OGB_ENABLED_ADDRESS, Boolean.FALSE));
    }

    @Test
    void learnsFromTheOscMessagesVrchatSendsToTheApp() throws IOException, InterruptedException
    {
        int appPort;
        try (DatagramSocket socket = new DatagramSocket(0))
        {
            appPort = socket.getLocalPort();
        }
        OscListener app = new OscListener(appPort);
        try (DatagramSocket vrchatOutput = new DatagramSocket())
        {
            sender = new OgbEnabledSender(service -> null, vrchatInput, 60_000);
            sender.listenTo(app);

            sendToApp(vrchatOutput, appPort, OscTestPackets.message(OgbEnabledSender.OGB_ENABLED_ADDRESS, false));
            awaitMessages(OgbEnabledSender.OGB_ENABLED_ADDRESS, 1);

            // After closing, the app's OSC port no longer reaches the sender
            sender.close();
            awaitQuiet();
            int afterClose = received.size();
            sendToApp(vrchatOutput, appPort, OscTestPackets.message(OgbEnabledSender.OGB_ENABLED_ADDRESS, false));
            Thread.sleep(INTERVAL_MS * 2);
            assertThat(received).hasSize(afterClose);
        }
        finally
        {
            app.close();
        }
    }

    @Test
    void ignoresOtherParametersVrchatSendsToTheApp() throws IOException, InterruptedException
    {
        int appPort;
        try (DatagramSocket socket = new DatagramSocket(0))
        {
            appPort = socket.getLocalPort();
        }
        OscListener app = new OscListener(appPort);
        try (DatagramSocket vrchatOutput = new DatagramSocket())
        {
            sender = new OgbEnabledSender(service -> null, vrchatInput, INTERVAL_MS);
            sender.listenTo(app);

            sendToApp(vrchatOutput, appPort, OscTestPackets.message("/avatar/parameters/OGB/Enabled2", false));
            sendToApp(vrchatOutput, appPort, OscTestPackets.message("/avatar/parameters/OGB/Pen/Main/PenOthers", 0f));
            Thread.sleep(INTERVAL_MS * 4);

            assertThat(received).isEmpty();
        }
        finally
        {
            app.close();
        }
    }

    private static void sendToApp(DatagramSocket vrchatOutput, int appPort, byte[] packet) throws IOException
    {
        vrchatOutput.send(new DatagramPacket(packet, packet.length, InetAddress.getLoopbackAddress(), appPort));
    }

    @Test
    void encodesTheMessageExactlyLikeJavaOscDoes() throws Exception
    {
        for (String address : OgbEnabledSender.ENABLED_ADDRESSES)
        {
            ByteBuffer expected = ByteBuffer.allocate(256);
            new OSCSerializerAndParserBuilder().buildSerializer(new BufferBytesReceiver(expected))
                    .write(new OSCMessage(address, List.of(Boolean.TRUE)));
            expected.flip();

            assertThat(OgbEnabledSender.trueMessage(address)).as(address).isEqualTo(OSCSerializer.toByteArray(expected));
            var parsed = (OSCMessage) new OSCSerializerAndParserBuilder().buildParser()
                    .convert(ByteBuffer.wrap(OgbEnabledSender.trueMessage(address)));
            assertThat(parsed.getAddress()).isEqualTo(address);
            assertThat(parsed.getArguments()).containsExactly(Boolean.TRUE);
        }
    }

    private static OscQueryNode enabledNode(String address, float value)
    {
        return new OscQueryNode(address, value >= 0.5f ? "T" : "F", 3, value);
    }

    /** An address nothing listens on: a message sent there would never arrive. */
    private static InetSocketAddress unusedInput()
    {
        return new InetSocketAddress("127.0.0.1", 9);
    }

    private void awaitMessages(String address, int count) throws InterruptedException
    {
        long deadline = System.currentTimeMillis() + RECEIVE_TIMEOUT_MS;
        while (countOf(address) < count && System.currentTimeMillis() < deadline)
        {
            Thread.sleep(5);
        }
        assertThat(countOf(address)).as("messages to %s", address).isGreaterThanOrEqualTo(count);
    }

    private long countOf(String address)
    {
        return received.stream().filter(message -> message.getKey().equals(address)).count();
    }

    /** Waits until a message that was already on its way has arrived. */
    private static void awaitQuiet() throws InterruptedException
    {
        Thread.sleep(INTERVAL_MS / 2);
    }
}

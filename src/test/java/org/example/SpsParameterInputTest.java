package org.example;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.example.config.ConfigProperties;
import org.example.config.InteractWith;
import org.example.oscquery.OscQueryNode;
import org.example.processor.ParameterProcessor;
import org.example.processor.SpsType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/** Sends the OSC packets of avatars built with SPS 2 and with SPS 3 and checks what reaches the processor. */
class SpsParameterInputTest
{
    private static final long RECEIVE_TIMEOUT_MS = 2000;
    /** A name with a space, which VRChat sends as it is although OSC forbids it. */
    private static final String PLUG = "/avatar/parameters/OGB/Plug/Big Plug/";
    private static final String SOCKET = "/avatar/parameters/OGB/Socket/Front Socket/";

    private final RecordingProcessor processor = new RecordingProcessor();
    private final AtomicInteger rescanRequests = new AtomicInteger();
    private OscListener listener;
    private int port;
    private SpsParameterInput input;

    @BeforeEach
    void setUp() throws IOException
    {
        try (DatagramSocket socket = new DatagramSocket(0))
        {
            port = socket.getLocalPort();
        }
        listener = new OscListener(port);
    }

    @AfterEach
    void tearDown()
    {
        if (input != null)
        {
            input.unregister();
        }
        listener.close();
    }

    @Test
    void sps2PenetratorStillSendsItsPenetrationAmount() throws Exception
    {
        register(config(SpsType.PENETRATOR, InteractWith.OTHERS));

        send(OscTestPackets.message("/avatar/parameters/OGB/Pen/Big Pen/PenOthers", 0.4f));

        assertThat(awaitValues(1)).containsExactly(0.4f);
    }

    @Test
    void sps2OrificeStillSendsRootAndTipProximity() throws Exception
    {
        register(config(SpsType.ORIFICE, InteractWith.OTHERS));

        send(OscTestPackets.bundle(
                OscTestPackets.message("/avatar/parameters/OGB/Orf/Front Socket/PenOthersNewRoot", 0.5f),
                OscTestPackets.message("/avatar/parameters/OGB/Orf/Front Socket/PenOthersNewTip", 0.9f)));

        await(() -> !processor.proximities.isEmpty());
        assertThat(processor.proximities).containsExactly(List.of(0.5f, 0.9f));
        assertThat(processor.values).isEmpty();
    }

    @Test
    void sps3PlugDepthIsCalculatedWithTheLengthReadThroughOscQuery() throws Exception
    {
        register(config(SpsType.PENETRATOR, InteractWith.OTHERS));
        // VRChat never sends these two on its own, and reports addresses with the characters OSC forbids
        input.seed(List.of(
                new OscQueryNode(PLUG + "LengthMult1", "f", 1, 0.01f),
                new OscQueryNode(PLUG + "LengthMult2", "f", 3, 40f),
                new OscQueryNode("/avatar/parameters/Unrelated", "f", 3, 1f)));

        send(OscTestPackets.bundle(
                OscTestPackets.message(PLUG + "DepthOthers", 1f),
                OscTestPackets.message(PLUG + "DepthOthers_PointSeparation", 0.1f)));

        assertThat(awaitValues(1).getLast()).isCloseTo(0.75f, within(0.0001f));
    }

    @Test
    void sps3PlugAsksForTheMissingLengthAndMovesOnceItWasRead() throws Exception
    {
        register(config(SpsType.PENETRATOR, InteractWith.OTHERS));

        send(OscTestPackets.bundle(
                OscTestPackets.message(PLUG + "DepthOthers", 1f),
                OscTestPackets.message(PLUG + "DepthOthers_PointSeparation", 0.2f)));
        await(() -> rescanRequests.get() == 1);
        assertThat(rescanRequests).hasValue(1);
        assertThat(processor.values).isEmpty(); // The depth is not known, so the device is left where it is

        input.seed(List.of(
                new OscQueryNode(PLUG + "LengthMult1", "f", 1, 0.01f),
                new OscQueryNode(PLUG + "LengthMult2", "f", 3, 40f)));

        assertThat(processor.values.getLast()).isCloseTo(0.5f, within(0.0001f));
    }

    @Test
    void sps3SocketRecognizesAnSps3PlugByItsBooleanTag() throws Exception
    {
        register(config(SpsType.ORIFICE, InteractWith.BOTH));

        send(OscTestPackets.bundle(
                OscTestPackets.message(SOCKET + "DepthSelf", 1f),
                OscTestPackets.message(SOCKET + "DepthSelf_PointSeparation", 0.1f),
                OscTestPackets.message(SOCKET + "DepthSelf_SenderLossyScaleZ", 0.4f),
                OscTestPackets.message(SOCKET + "DepthSelf_CollisionTag_SPS/Plug/_public", true)));

        assertThat(awaitValues(1).getLast()).isCloseTo(0.75f, within(0.0001f));
        assertThat(processor.proximities).isEmpty();
    }

    @Test
    void sps3ContactOfTheOtherPartyIsNotFollowed() throws Exception
    {
        register(config(SpsType.PENETRATOR, InteractWith.SELF));
        input.seed(List.of(
                new OscQueryNode(PLUG + "LengthMult1", "f", 1, 0.01f),
                new OscQueryNode(PLUG + "LengthMult2", "f", 3, 40f)));

        send(OscTestPackets.bundle(
                OscTestPackets.message(PLUG + "DepthOthers", 1f),
                OscTestPackets.message(PLUG + "DepthOthers_PointSeparation", 0.1f)));
        send(OscTestPackets.bundle(
                OscTestPackets.message(PLUG + "DepthSelf", 1f),
                OscTestPackets.message(PLUG + "DepthSelf_PointSeparation", 0.3f)));

        await(() -> !processor.values.isEmpty() && processor.values.getLast() > 0);
        assertThat(processor.values.getLast()).isCloseTo(0.25f, within(0.0001f));
        assertThat(processor.values).doesNotContain(0.75f);
    }

    @Test
    void avatarChangeForgetsTheOldAvatarAndAsksForTheParametersOfTheNewOne() throws Exception
    {
        register(config(SpsType.PENETRATOR, InteractWith.OTHERS));
        input.seed(List.of(
                new OscQueryNode(PLUG + "LengthMult1", "f", 1, 0.01f),
                new OscQueryNode(PLUG + "LengthMult2", "f", 3, 40f)));
        send(OscTestPackets.bundle(
                OscTestPackets.message(PLUG + "DepthOthers", 1f),
                OscTestPackets.message(PLUG + "DepthOthers_PointSeparation", 0.1f)));
        assertThat(awaitValues(1).getLast()).isCloseTo(0.75f, within(0.0001f));

        send(OscTestPackets.message(SpsParameterInput.AVATAR_CHANGE_ADDRESS, "avtr_00000000-0000-0000-0000-000000000000"));

        assertThat(awaitValues(2).getLast()).isZero();
        assertThat(rescanRequests).hasValue(1);
    }

    @Test
    void switchingFromAnSps2ToAnSps3AvatarNeedsNoRestart() throws Exception
    {
        register(config(SpsType.PENETRATOR, InteractWith.OTHERS));
        send(OscTestPackets.message("/avatar/parameters/OGB/Pen/Big Pen/PenOthers", 0.4f));
        assertThat(awaitValues(1)).containsExactly(0.4f);

        send(OscTestPackets.message(SpsParameterInput.AVATAR_CHANGE_ADDRESS, "avtr_00000000-0000-0000-0000-000000000000"));
        // The value of the previous avatar must not stay
        assertThat(awaitValues(2)).containsExactly(0.4f, 0f);
        assertThat(rescanRequests).hasValue(1);

        input.seed(List.of(
                new OscQueryNode(PLUG + "LengthMult1", "f", 1, 0.01f),
                new OscQueryNode(PLUG + "LengthMult2", "f", 3, 40f)));
        // VRChat sends every parameter in a packet of its own
        send(OscTestPackets.message(PLUG + "DepthOthers", 1f));
        send(OscTestPackets.message(PLUG + "DepthOthers_PointSeparation", 0.1f));

        assertThat(awaitValues(3).getLast()).isCloseTo(0.75f, within(0.0001f));
    }

    @Test
    void switchingFromAnSps3ToAnSps2AvatarNeedsNoRestart() throws Exception
    {
        register(config(SpsType.PENETRATOR, InteractWith.OTHERS));
        input.seed(List.of(
                new OscQueryNode(PLUG + "LengthMult1", "f", 1, 0.01f),
                new OscQueryNode(PLUG + "LengthMult2", "f", 3, 40f)));
        send(OscTestPackets.message(PLUG + "DepthOthers", 1f));
        send(OscTestPackets.message(PLUG + "DepthOthers_PointSeparation", 0.1f));
        assertThat(awaitValues(1).getLast()).isCloseTo(0.75f, within(0.0001f));

        send(OscTestPackets.message(SpsParameterInput.AVATAR_CHANGE_ADDRESS, "avtr_00000000-0000-0000-0000-000000000000"));
        assertThat(awaitValues(2).getLast()).isZero();
        // What VRChat still reported for the previous avatar is gone from the next read
        input.seed(List.of(new OscQueryNode("/avatar/parameters/OGB/Pen/Big Pen/PenOthers", "f", 1, 0f)));

        send(OscTestPackets.message("/avatar/parameters/OGB/Pen/Big Pen/PenOthers", 0.4f));

        assertThat(awaitValues(3).getLast()).isEqualTo(0.4f);
    }

    @Test
    void customSps3ParameterIsFollowedInsteadOfTheDefaults() throws Exception
    {
        register(ConfigProperties.defaults().toBuilder()
                .spsType(SpsType.PENETRATOR)
                .avatarParameter("/avatar/parameters/OGB/Plug/Big Plug/DepthOthers")
                .customAvatarParameter(true)
                .build());
        String otherPlug = "/avatar/parameters/OGB/Plug/Other/";
        input.seed(List.of(
                new OscQueryNode(PLUG + "LengthMult1", "f", 1, 0.01f),
                new OscQueryNode(PLUG + "LengthMult2", "f", 3, 40f),
                new OscQueryNode(otherPlug + "LengthMult1", "f", 1, 0.01f),
                new OscQueryNode(otherPlug + "LengthMult2", "f", 3, 40f)));

        send(OscTestPackets.bundle(
                OscTestPackets.message(otherPlug + "DepthOthers", 1f),
                OscTestPackets.message(otherPlug + "DepthOthers_PointSeparation", 0.1f)));
        send(OscTestPackets.message("/avatar/parameters/OGB/Pen/Big Pen/PenOthers", 0.9f));
        send(OscTestPackets.bundle(
                OscTestPackets.message(PLUG + "DepthOthers", 1f),
                OscTestPackets.message(PLUG + "DepthOthers_PointSeparation", 0.2f)));

        await(() -> !processor.values.isEmpty() && processor.values.getLast() > 0);
        assertThat(processor.values.getLast()).isCloseTo(0.5f, within(0.0001f));
        assertThat(processor.values).doesNotContain(0.75f, 0.9f);
    }

    @Test
    void warnsWhenSeveralSps2SocketsReportAtTheSameTime() throws Exception
    {
        ListAppender<ILoggingEvent> logs = captureLogs();
        try
        {
            register(config(SpsType.ORIFICE, InteractWith.OTHERS));

            send(OscTestPackets.message("/avatar/parameters/OGB/Orf/Front Socket/PenOthersNewRoot", 0.5f));
            send(OscTestPackets.message("/avatar/parameters/OGB/Orf/Back/PenOthersNewRoot", 0.4f));
            send(OscTestPackets.message("/avatar/parameters/OGB/Orf/Back/PenOthersNewRoot", 0.45f));

            await(() -> mixWarnings(logs) > 0);
            Thread.sleep(100);
            assertThat(mixWarnings(logs)).as("warned once").isEqualTo(1);
            assertThat(logs.list.stream().filter(event -> event.getLevel() == Level.WARN).findFirst().orElseThrow()
                    .getFormattedMessage())
                    .contains("'Front Socket', 'Back'")
                    .contains("/avatar/parameters/OGB/Orf/Back/PenOthersNewRoot");
        }
        finally
        {
            stopCapturingLogs(logs);
        }
    }

    @Test
    void doesNotWarnAboutOneSocketOrANamedOne() throws Exception
    {
        ListAppender<ILoggingEvent> logs = captureLogs();
        try
        {
            register(ConfigProperties.defaults().toBuilder()
                    .spsType(SpsType.ORIFICE)
                    .avatarParameter("/avatar/parameters/OGB/Orf/Front Socket/PenOthersNewRoot")
                    .customAvatarParameter(true)
                    .build());

            send(OscTestPackets.message("/avatar/parameters/OGB/Orf/Front Socket/PenOthersNewRoot", 0.5f));
            send(OscTestPackets.message("/avatar/parameters/OGB/Orf/Back/PenOthersNewRoot", 0.4f));
            send(OscTestPackets.message("/avatar/parameters/OGB/Orf/Front Socket/PenOthersNewRoot", 0.6f));
            await(() -> processor.proximities.size() >= 2);
            Thread.sleep(100);

            assertThat(mixWarnings(logs)).isZero();
            assertThat(processor.proximities).extracting(List::getFirst).containsExactly(0.5f, 0.6f);
        }
        finally
        {
            stopCapturingLogs(logs);
        }
    }

    private static ListAppender<ILoggingEvent> captureLogs()
    {
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        ((Logger) LoggerFactory.getLogger(SpsParameterInput.class)).addAppender(appender);
        return appender;
    }

    private static void stopCapturingLogs(ListAppender<ILoggingEvent> appender)
    {
        ((Logger) LoggerFactory.getLogger(SpsParameterInput.class)).detachAppender(appender);
    }

    private static long mixWarnings(ListAppender<ILoggingEvent> logs)
    {
        return logs.list.stream()
                .filter(event -> event.getLevel() == Level.WARN && event.getFormattedMessage().contains("at the same time"))
                .count();
    }

    private void register(ConfigProperties config)
    {
        input = SpsParameterInput.register(listener, config, processor, rescanRequests::incrementAndGet);
    }

    private static ConfigProperties config(SpsType spsType, InteractWith interactWith)
    {
        return ConfigProperties.defaults().toBuilder()
                .spsType(spsType)
                .interactWith(interactWith)
                .avatarParameter(ConfigProperties.defaultAvatarParameter(spsType, interactWith))
                .customAvatarParameter(false)
                .build();
    }

    private void send(byte[] packet) throws Exception
    {
        try (DatagramSocket socket = new DatagramSocket())
        {
            socket.send(new DatagramPacket(packet, packet.length, InetAddress.getLoopbackAddress(), port));
        }
    }

    private List<Float> awaitValues(int expectedCount) throws InterruptedException
    {
        await(() -> processor.values.size() >= expectedCount);
        return List.copyOf(processor.values);
    }

    private static void await(BooleanSupplier condition) throws InterruptedException
    {
        long deadline = System.currentTimeMillis() + RECEIVE_TIMEOUT_MS;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < deadline)
        {
            Thread.sleep(10);
        }
    }

    private static class RecordingProcessor implements ParameterProcessor
    {
        private final List<Float> values = new CopyOnWriteArrayList<>();
        private final List<List<Float>> proximities = new CopyOnWriteArrayList<>();

        @Override
        public void actOnValueChange(Float value)
        {
            values.add(value);
        }

        @Override
        public void actOnProximityChange(Float rootProximity, Float tipProximity)
        {
            proximities.add(Arrays.asList(rootProximity, tipProximity));
        }

        @Override
        public void run()
        {
        }

        @Override
        public void stop()
        {
        }

        @Override
        public void setValueChangeListener(Consumer<Integer> onValueChange)
        {
        }
    }
}

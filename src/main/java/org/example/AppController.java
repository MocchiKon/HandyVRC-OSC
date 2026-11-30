package org.example;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.example.config.ConfigProperties;
import org.example.config.ConnectionType;
import org.example.diagnostics.StepResponseCalibration;
import org.example.handy.ble.HandyBleAdapter;
import org.example.handy.ble.HandyClientBle;
import org.example.handy.common.HandyClient;
import org.example.handy.intiface.ButtplugConnection;
import org.example.handy.intiface.GenericLinearDevice;
import org.example.handy.intiface.IntifaceDeviceConnector;
import org.example.handy.wifi.HandyWifiConnector;
import org.example.oscquery.OscQueryService;
import org.example.oscquery.OscQueryServiceProfile;
import org.example.oscquery.VrchatParameterScanner;
import org.example.processor.HdspParameterProcessor;
import org.example.processor.HdspSmoothedParameterProcessor;
import org.example.processor.ParameterProcessor;
import org.example.processor.SpsType;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/**
 * Starts and stops the app on request of the GUI: connects the device (directly over Bluetooth, through the Handy
 * servers over Wi-Fi, or through Intiface Central), opens the OSC port (announced
 * to VRChat over OSCQuery), and runs the processor that turns the avatar parameters into device commands.
 * <p>
 * In test mode the avatar parameters do not come from VRChat but from the GUI ({@link #feedTestInput}), so the
 * mode and the connection to the device can be tried out without VRChat.
 * <p>
 * Every operation runs on one background thread, in the order it was requested, so the GUI never blocks (scanning
 * for the device can take several seconds) and two operations can never interfere with each other. The device
 * connection is kept when the app is stopped or restarted with new settings (unless the connection settings
 * changed), so applying a setting is quick.
 */
@Slf4j
public class AppController implements AutoCloseable
{
    private static final long CONNECTION_CHECK_INTERVAL_MS = 2_000;
    /**
     * Length (in the 0-1 proximity units of SPS) of the penetrator simulated in test mode in ORIFICE mode. Only its
     * root and tip proximity reach the processor, which detects the length from them like it does for a real one.
     */
    static final float TEST_PENETRATOR_LENGTH = 0.1f;

    /** How long the second (and last) Bluetooth scan looks for the Handy after the first one found nothing. */
    private static final long RETRY_SCAN_TIMEOUT_MS = 10_000;

    public enum State
    {
        STOPPED, CONNECTING, RUNNING, STOPPING, ERROR
    }

    /**
     * @param message  what is going on, for the user
     * @param testMode whether the session is (or was being) started in test mode
     * @param warning  a problem the user should know about while the app keeps running, or null
     */
    public record Status(State state, String message, boolean testMode, String warning)
    {
        public Status(State state, String message)
        {
            this(state, message, false, null);
        }

        public Status(State state, String message, boolean testMode)
        {
            this(state, message, testMode, null);
        }
    }

    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(runnable ->
    {
        Thread thread = new Thread(runnable, "app-controller");
        thread.setDaemon(true);
        return thread;
    });
    private final Consumer<Status> statusListener;
    private final IntConsumer positionListener;

    @Getter
    private volatile Status status = new Status(State.STOPPED, "");

    // Only used on the worker thread (volatile for the shutdown hook)
    private volatile HandyClient client;
    /** How the connected device was connected, so that a change of the connection settings reconnects it. */
    private DeviceConnection connectedWith;
    /** Warning shown with the running status, or null when there is nothing to warn about. */
    private String warning;
    /**
     * True when the Bluetooth device connected but did not answer the start-up check. The next Start has to reconnect
     * instead of reusing the connection
     */
    private boolean bluetoothUnresponsive;
    private boolean shutdownHookRegistered;
    private OscEndpoint osc;
    private ParameterProcessor processor;
    private Runnable unregisterParameterListener;
    /** Turns on the haptic contacts VRCFury keeps off until an app asks for them (needed by some SPS 2 avatars). */
    private OgbEnabledSender ogbEnabledSender;
    /** Volatile: the OSC thread asks it for a rescan when another avatar was loaded. */
    private volatile VrchatParameterScanner scanner;
    private Consumer<OscQueryServiceProfile> scannerDiscoveryListener;
    /** True while a test mode session is started or running. */
    private volatile boolean testMode;
    /** The processor of a running test mode session (null otherwise), fed by {@link #feedTestInput}. */
    private volatile ParameterProcessor testProcessor;
    private volatile SpsType testSpsType;
    /** True while the step-response calibration owns the device. */
    private volatile boolean calibrationRunning;
    /** Set by {@link #stop()} / {@link #close()} to abort a running calibration. */
    private volatile boolean calibrationCancelled;

    /**
     * @param statusListener   notified (on a background thread) whenever the status changes
     * @param positionListener notified (on a background thread) with every position (0-100) sent to the device
     */
    public AppController(Consumer<Status> statusListener, IntConsumer positionListener)
    {
        this.statusListener = statusListener;
        this.positionListener = positionListener;
        worker.scheduleWithFixedDelay(this::checkDeviceConnection, CONNECTION_CHECK_INTERVAL_MS,
                CONNECTION_CHECK_INTERVAL_MS, TimeUnit.MILLISECONDS);
    }

    /**
     * Lists the devices Intiface Central knows, for the device dropdown in the settings. When the app already holds
     * a connection to the same Intiface server, that connection is used: Intiface Central may refuse a second client,
     * which made every Refresh fail (until the app was restarted) once a device had been connected.
     */
    public List<ButtplugConnection.Device> discoverIntifaceDevices(URI uri) throws IOException
    {
        return IntifaceDeviceConnector.discover(client, uri);
    }

    /** Connects the device (when it is not connected yet) and starts processing the avatar parameters. */
    public void start(ConfigProperties config)
    {
        worker.execute(() ->
        {
            if (status.state() == State.RUNNING || status.state() == State.CONNECTING)
            {
                return;
            }
            startSession(config, false);
        });
    }

    /**
     * Starts test mode: like {@link #start}, but instead of listening for VRChat the movement is taken from
     * {@link #feedTestInput}. A running session (normal or test) is stopped first.
     *
     * @param config the settings, with the SPS type the user wants to test
     */
    public void startTest(ConfigProperties config)
    {
        worker.execute(() ->
        {
            stopSession(true);
            startSession(config, true);
        });
    }

    /**
     * Moves the device in test mode. Ignored unless a test mode session is running.
     *
     * @param insertion how deep the penetrator is inside the orifice, 0 (outside) to 1 (fully inside)
     */
    public void feedTestInput(float insertion)
    {
        ParameterProcessor processor = testProcessor;
        if (processor == null)
        {
            return;
        }
        float depth = Math.clamp(insertion, 0f, 1f);
        if (testSpsType == SpsType.PENETRATOR)
        {
            processor.actOnValueChange(depth);
            return;
        }
        float rootProximity = testRootProximity(depth);
        processor.actOnProximityChange(rootProximity, rootProximity + TEST_PENETRATOR_LENGTH);
    }

    /**
     * @return the root proximity SPS reports for a penetrator of {@link #TEST_PENETRATOR_LENGTH} that is inserted
     * this deep (0-1); its tip proximity is this plus the length
     */
    static float testRootProximity(float depth)
    {
        return 1f - (1f - depth) * TEST_PENETRATOR_LENGTH;
    }

    /**
     * Applies new settings: a running session is restarted with them. The device connection is kept unless the
     * connection settings changed.
     */
    public void restart(ConfigProperties config)
    {
        worker.execute(() ->
        {
            if (status.state() != State.RUNNING)
            {
                return;
            }
            boolean test = testMode;
            stopSession(false);
            startSession(config, test);
        });
    }

    /**
     * Runs the step-response calibration instead of processing movement. The running session is stopped first (the
     * device stays connected), the calibration writes a CSV file to {@code logs/diagnostics/}, and the session is
     * started again with the same settings afterwards.
     * <p>
     * The calibration sends a series of known full-stroke and short slow moves and reads the slider position as fast as the device
     * answers. It needs a direct Bluetooth connection and a clear device; it takes about four minutes.
     *
     * @param config settings the session is restarted with
     */
    public void runStepResponseCalibration(ConfigProperties config)
    {
        worker.execute(() ->
        {
            if (calibrationRunning)
            {
                return;
            }
            if (status.state() != State.RUNNING)
            {
                setStatus(State.ERROR, "Start the device before running the step-response calibration.");
                return;
            }
            if (connectedWith != null && connectedWith.type() != ConnectionType.DIRECT)
            {
                setStatus(State.ERROR, "The step-response calibration needs a Bluetooth connection. Change Connection"
                        + " to Bluetooth on the Basic tab.");
                return;
            }
            calibrationRunning = true;
            calibrationCancelled = false;
            boolean test = testMode;
            stopSession(false);
            setStatus(State.RUNNING, "Step-response calibration: starting...");
            try
            {
                Path file = StepResponseCalibration.run(client,
                        message ->
                        {
                            if (!calibrationCancelled)
                            {
                                setStatus(State.RUNNING, message);
                            }
                        },
                        () -> calibrationCancelled);
                if (calibrationCancelled)
                {
                    log.info("Step-response calibration cancelled, partial file: {}", file.toAbsolutePath());
                    setStatus(State.STOPPED, "Calibration cancelled. Partial file: " + file.toAbsolutePath());
                    return;
                }
                log.info("Step-response calibration saved to {}", file.toAbsolutePath());
                String profileNote = config.hdspUseDeviceProfile()
                        ? " The measured device limits are used automatically." : "";
                startSession(config, test);
                if (status.state() == State.RUNNING)
                {
                    setStatus(State.RUNNING, "Calibration saved to " + file.toAbsolutePath() + profileNote
                            + (test ? " Test mode is running again." : " Processing is running again."));
                }
            }
            catch (Exception e)
            {
                log.error("Step-response calibration failed", e);
                setStatus(State.ERROR, "Step-response calibration failed: " + describe(e));
            }
            finally
            {
                calibrationRunning = false;
            }
        });
    }

    public void stop()
    {
        if (calibrationRunning)
        {
            calibrationCancelled = true;
        }
        // Stopping the device can take a few seconds, so the status changes right away (the GUI disables the button
        // and shows that the app is working on it) instead of when the worker has finished.
        if (status.state() == State.RUNNING)
        {
            setStatus(State.STOPPING, "Stopping...");
        }
        worker.execute(() ->
        {
            stopSession(true);
            testMode = false;
            setStatus(State.STOPPED, "Stopped");
        });
    }

    /** Stops everything and disconnects the device. Waits (briefly) until that is done. */
    @Override
    public void close()
    {
        if (calibrationRunning)
        {
            calibrationCancelled = true;
        }
        worker.execute(() ->
        {
            stopSession(true);
            disconnectDevice();
        });
        worker.shutdown();
        try
        {
            if (!worker.awaitTermination(5, TimeUnit.SECONDS))
            {
                log.warn("Shutting down took too long, exiting anyway");
            }
        }
        catch (InterruptedException e)
        {
            Thread.currentThread().interrupt();
        }
    }

    private void startSession(ConfigProperties config, boolean test)
    {
        testMode = test;
        String configError = config.validate();
        if (configError != null)
        {
            setStatus(State.ERROR, configError);
            return;
        }
        try
        {
            DeviceConnection connection = DeviceConnection.of(config);
            // A connection that just failed the start-up check is replaced as well: pressing Start is what the
            // user does after power-cycling the Handy, and it has to connect (and check) again to notice.
            if (!isDeviceConnected() || !connection.equals(connectedWith) || bluetoothUnresponsive)
            {
                setStatus(State.CONNECTING, switch (connection.type())
                {
                    case DIRECT -> "Searching for your Handy over Bluetooth...";
                    case WIFI -> "Connecting to your Handy through the Handy servers...";
                    case INTIFACE -> "Connecting to Intiface Central at %s...".formatted(connection.intifaceUri());
                });
                connectDevice(connection);
            }
            setStatus(State.CONNECTING, "Preparing your device...");
            processor = switch (config.processingAlgorithm())
            {
                case HDSP -> new HdspParameterProcessor(client, config);
                case HDSP_SMOOTHED -> new HdspSmoothedParameterProcessor(client, config);
            };
            processor.setValueChangeListener(positionListener::accept);
            if (test)
            {
                processor.run();
                testSpsType = config.spsType();
                testProcessor = processor;
                log.info("Test mode running ({} mode, moving the {})", config.processingAlgorithm().getLabel(),
                        config.spsType() == SpsType.PENETRATOR ? "penetrator" : "orifice");
                setStatus(State.RUNNING, "Test mode: move the %s in the Test mode window to move your Handy."
                        .formatted(config.spsType() == SpsType.PENETRATOR ? "penetrator" : "orifice"), warning);
                return;
            }

            setStatus(State.CONNECTING, "Opening the OSC port...");
            openOscEndpoint(config);
            SpsParameterInput input = SpsParameterInput.register(osc.listener(), config, processor, this::rescanParameters);
            unregisterParameterListener = input::unregister;
            ogbEnabledSender = OgbEnabledSender.register(osc.listener());
            startParameterScanner(config, input, ogbEnabledSender);
            processor.run();
            log.info("Running ({} mode, {})", config.processingAlgorithm().getLabel(), config.spsType());
            setStatus(State.RUNNING, osc.describe(), warning);
        }
        catch (Exception e)
        {
            log.error("Could not start", e);
            // A failure before the processor existed is a failure of the device connection itself (it did not
            // answer, or preparing it failed). Keep that link around and the next Start would retry on it; drop it
            // so that pressing Start again reconnects.
            boolean devicePrepared = processor != null;
            stopSession(true);
            if (!devicePrepared)
            {
                disconnectDevice();
            }
            setStatus(State.ERROR, "Could not start: " + describe(e));
        }
    }

    /**
     * Stops sending commands and stops the move the device is on.
     *
     * @param closeOsc whether the OSC port is closed as well (a restart keeps it when the settings allow it)
     */
    private void stopSession(boolean closeOsc)
    {
        testProcessor = null;
        if (unregisterParameterListener != null)
        {
            unregisterParameterListener.run();
            unregisterParameterListener = null;
        }
        stopParameterScanner();
        if (ogbEnabledSender != null)
        {
            ogbEnabledSender.close();
            ogbEnabledSender = null;
        }
        if (processor != null)
        {
            processor.stop();
            processor = null;
            if (client != null)
            {
                client.hdspStop();
            }
        }
        if (closeOsc && osc != null)
        {
            osc.close();
            osc = null;
        }
        positionListener.accept(100); // The device rests at the top of the stroke
    }

    private void checkDeviceConnection()
    {
        if (status.state() == State.RUNNING && !isDeviceConnected())
        {
            log.error(switch (connectedWith == null ? ConnectionType.DIRECT : connectedWith.type())
            {
                case WIFI -> "Lost the connection to the Handy servers or the device";
                case INTIFACE -> "Lost the connection to Intiface Central or the device";
                case DIRECT -> "Lost the Bluetooth connection to the Handy";
            });
            stopSession(true);
            setStatus(State.ERROR, "Lost the connection to your device. Press Start to reconnect.");
        }
    }

    private boolean isDeviceConnected()
    {
        HandyClient current = client;
        return current != null && current.checkConnectionStatus();
    }

    private void connectDevice(DeviceConnection connection) throws IOException
    {
        disconnectDevice(); // A connection that was lost (or uses other settings) is replaced by a new one
        client = switch (connection.type())
        {
            case DIRECT -> connectBluetooth();
            case WIFI -> HandyWifiConnector.connect(connection.connectionKey(), connection.handyApplicationId());
            case INTIFACE -> IntifaceDeviceConnector.connect(connection.intifaceUri(),
                    connection.intifaceDeviceIndex(), connection.intifaceDeviceName());
        };
        // The actual device is only known now: "First available device" is resolved inside the connector, so this
        // warning works for an explicit choice and for the automatic one.
        if (client instanceof GenericLinearDevice generic && IntifaceDeviceConnector.isHandy(generic.device().name()))
        {
            warning = IntifaceDeviceConnector.HANDY_WARNING;
        }
        connectedWith = connection;
        log.info("Device connected ({})", connection.type().getLabel());
        registerShutdownHook();
    }

    private HandyClient connectBluetooth()
    {
        boolean bluetoothEnabled;
        try
        {
            bluetoothEnabled = HandyBleAdapter.isBluetoothEnabled();
        }
        catch (Throwable e)
        {
            throw new IllegalStateException("Bluetooth is not available on this computer (" + e.getMessage() + ")", e);
        }
        if (!bluetoothEnabled)
        {
            throw new IllegalStateException("Bluetooth is turned off. Turn it on and press Start again.");
        }

        // The scan is the least reliable step (a device that is not advertising at that moment is simply not seen),
        // so it gets one more try with a shorter window before the user is told to press Start again.
        HandyClientBle client = null;
        RuntimeException lastFailure = new IllegalStateException("Could not connect to the Handy over Bluetooth");
        for (int attempt = 1; attempt <= 2 && client == null; attempt++)
        {
            var ble = new HandyBleAdapter();
            try
            {
                ble.connect(attempt == 1 ? HandyBleAdapter.DEFAULT_SCAN_TIMEOUT_MS : RETRY_SCAN_TIMEOUT_MS);
                client = new HandyClientBle(ble);
            }
            catch (RuntimeException e)
            {
                lastFailure = e;
                log.warn("Bluetooth connection attempt {} failed: {}", attempt, e.getMessage());
                ble.disconnect();
                if (attempt == 1)
                {
                    setStatus(State.CONNECTING, "Still searching for your Handy over Bluetooth...");
                }
            }
        }
        if (client == null)
        {
            throw lastFailure;
        }
        log.info("Handy connected via BLE...");

        // A device that connects but does not answer may still move: the movement commands are sent without waiting
        // for a response. So the session is not refused, the problem is carried into the running status instead.
        try
        {
            client.verifyResponsive();
            bluetoothUnresponsive = false;
        }
        catch (RuntimeException e)
        {
            log.error("The Handy did not answer the start-up check, continuing anyway: {}", e.getMessage());
            bluetoothUnresponsive = true;
            warning = "The Handy is connected but does not return responses, so it may not move and slider settings may not apply."
                    + " Power-cycle it and press Start again.";
        }
        return client;
    }

    private void disconnectDevice()
    {
        HandyClient oldClient = client;
        client = null;
        connectedWith = null;
        warning = null;
        bluetoothUnresponsive = false;
        try
        {
            if (oldClient != null)
            {
                oldClient.close();
            }
        }
        catch (Exception e)
        {
            log.warn("Error while disconnecting the device: {}", e.getMessage());
        }
    }

    /** Disconnects the device when the app is ended in another way than by closing the window. */
    private void registerShutdownHook()
    {
        if (shutdownHookRegistered)
        {
            return;
        }
        shutdownHookRegistered = true;
        Runtime.getRuntime().addShutdownHook(new Thread(() ->
        {
            if (client == null)
            {
                return;
            }
            log.info("Shutdown hook: disconnecting the device...");
            disconnectDevice();
        }, "Device-Shutdown-thread"));
    }

    /** Opens the OSC port, or keeps the one that is open when it was opened with the same settings. */
    private void openOscEndpoint(ConfigProperties config) throws IOException
    {
        if (osc != null && osc.matches(config))
        {
            return;
        }
        if (osc != null)
        {
            osc.close();
            osc = null;
        }
        osc = OscEndpoint.open(config);
    }

    /**
     * Reads the avatar parameters VRChat reports through OSCQuery: logs whether the avatar parameter matches one of
     * them (a validation aid), passes their values to the SPS 3 depth calculation, which needs values VRChat does
     * not send on its own, and tells the sender of the VRCFury haptics parameters whether the avatar has them.
     */
    private void startParameterScanner(ConfigProperties config, SpsParameterInput input, OgbEnabledSender ogbSender)
    {
        OscQueryService discoveryService = osc.discoveryService();
        if (discoveryService == null)
        {
            if (!config.sps3Parameters().isEmpty())
            {
                log.warn("VRChat's OSCQuery service cannot be looked for, so the values SPS 3 needs cannot be read."
                        + " An avatar built with SPS 3 will only move the device after it was loaded again.");
            }
            return;
        }
        scanner = VrchatParameterScanner.start(listener ->
        {
            scannerDiscoveryListener = listener;
            discoveryService.addDiscoveryListener(listener);
        }, config, (service, parameters) ->
        {
            input.seed(parameters);
            ogbSender.onAvatarParameters(service, parameters);
        });
    }

    /** Asks for the avatar parameters to be read again soon; called from the OSC thread. */
    private void rescanParameters()
    {
        VrchatParameterScanner currentScanner = scanner;
        if (currentScanner != null)
        {
            currentScanner.rescanSoon();
        }
    }

    private void stopParameterScanner()
    {
        if (scanner == null)
        {
            return;
        }
        scanner.close();
        if (osc != null && osc.discoveryService() != null && scannerDiscoveryListener != null)
        {
            osc.discoveryService().removeDiscoveryListener(scannerDiscoveryListener);
        }
        scanner = null;
        scannerDiscoveryListener = null;
    }

    private void setStatus(State state, String message)
    {
        setStatus(state, message, null);
    }

    private void setStatus(State state, String message, String warning)
    {
        status = new Status(state, message, testMode, warning);
        try
        {
            statusListener.accept(status);
        }
        catch (Exception e)
        {
            log.error("Status listener failed", e);
        }
    }

    private static String describe(Throwable e)
    {
        Throwable cause = e;
        while (cause.getMessage() == null && cause.getCause() != null)
        {
            cause = cause.getCause();
        }
        return cause.getMessage() != null ? cause.getMessage() : cause.getClass().getSimpleName();
    }

    /**
     * The settings a device connection is made with.
     *
     * @param intifaceUri         address of Intiface Central, null for a direct or Wi-Fi connection
     * @param intifaceDeviceIndex Intiface index of the selected device, -1 to use the first movable device
     * @param intifaceDeviceName  display label of the selected device, used to find it again when its index changes
     * @param connectionKey       connection key of the Handy, blank unless the Wi-Fi connection is used
     * @param handyApplicationId  application ID used with the Handy servers, blank unless the Wi-Fi connection is used
     */
    private record DeviceConnection(ConnectionType type, URI intifaceUri, int intifaceDeviceIndex,
                                    String intifaceDeviceName, String connectionKey, String handyApplicationId)
    {
        static DeviceConnection of(ConfigProperties config)
        {
            ConnectionType type = config.connection() != null ? config.connection() : ConnectionType.DIRECT;
            boolean intiface = type == ConnectionType.INTIFACE;
            boolean wifi = type == ConnectionType.WIFI;
            return new DeviceConnection(type,
                    intiface ? ConfigProperties.intifaceUri(config.intifaceAddress()) : null,
                    intiface && config.intifaceDeviceIndex() != null ? config.intifaceDeviceIndex() : -1,
                    intiface && config.intifaceDeviceName() != null ? config.intifaceDeviceName().trim() : "",
                    wifi && config.connectionKey() != null ? config.connectionKey().trim() : "",
                    wifi ? config.effectiveHandyApplicationId() : "");
        }
    }

    /**
     * The OSC port the app receives the avatar parameters on.
     *
     * @param oscQueryService  null when OSCQuery is not used
     * @param discoveryService finds VRChat's own OSCQuery service: {@code oscQueryService} when OSCQuery is used,
     *                         otherwise a service that only looks for others; null when that could not be started
     * @param port             port the listener is bound to
     */
    private record OscEndpoint(OscListener listener, OscQueryService oscQueryService,
                               OscQueryService discoveryService, int port, boolean useOscQuery, int configuredPort)
    {
        static OscEndpoint open(ConfigProperties config) throws IOException
        {
            if (!config.useOscQuery())
            {
                log.info("OSCQuery is disabled, using simple port listening on port {}", config.listenOnPort());
                return plain(config);
            }
            try
            {
                return openWithOscQuery(config);
            }
            catch (IOException e)
            {
                log.error("Could not start OSCQuery ({}), falling back to simple port listening on port {}. VRChat will"
                        + " only reach this app on that port if no other application uses it.", e.getMessage(),
                        config.listenOnPort());
                return plain(config);
            }
        }

        private static OscEndpoint plain(ConfigProperties config) throws IOException
        {
            OscListener oscListener;
            try
            {
                oscListener = new OscListener(config.listenOnPort());
            }
            catch (IOException e)
            {
                throw new IOException("Port %d is already in use by another application. Turn on OSCQuery or choose"
                        .formatted(config.listenOnPort()) + " another port.", e);
            }
            return new OscEndpoint(oscListener, null, startDiscoveryOnly(), config.listenOnPort(),
                    config.useOscQuery(), config.listenOnPort());
        }

        /**
         * VRChat's OSCQuery service can be read without announcing this app, which is all that is needed to read
         * the avatar parameters. Receiving OSC messages never depends on it.
         */
        private static OscQueryService startDiscoveryOnly()
        {
            try
            {
                return OscQueryService.startDiscoveryOnly();
            }
            catch (RuntimeException e)
            {
                log.warn("Could not look for VRChat's OSCQuery service: {}", e.getMessage());
                return null;
            }
        }

        /**
         * Binds the OSC listener to a free port and lets VRChat know about it through OSCQuery. Because VRChat is
         * told where to send messages, this keeps working when another application already listens on
         * 'listenOnPort'.
         */
        private static OscEndpoint openWithOscQuery(ConfigProperties config) throws IOException
        {
            IOException lastError = null;
            for (int attempt = 0; attempt < 5; attempt++)
            {
                int port = OscQueryService.findFreePort();
                OscListener oscListener;
                try
                {
                    oscListener = new OscListener(port);
                }
                catch (IOException e)
                {
                    lastError = e; // The port was taken in the meantime, try another one
                    continue;
                }
                try
                {
                    OscQueryService oscQueryService = OscQueryService.start(port);
                    log.info("OSCQuery is enabled: VRChat will send OSC messages to port {} (the configured port {} is"
                            + " ignored while OSCQuery is used)", port, config.listenOnPort());
                    return new OscEndpoint(oscListener, oscQueryService, oscQueryService, port, true,
                            config.listenOnPort());
                }
                catch (IOException e)
                {
                    lastError = e;
                    oscListener.close();
                }
            }
            throw new IOException("Could not open a free OSC port and announce it through OSCQuery", lastError);
        }

        boolean matches(ConfigProperties config)
        {
            return useOscQuery == config.useOscQuery() && configuredPort == config.listenOnPort();
        }

        String describe()
        {
            return oscQueryService != null
                    ? "Receiving from VRChat on port %d (found through OSCQuery)".formatted(port)
                    : "Receiving from VRChat on port %d".formatted(port);
        }

        void close()
        {
            if (discoveryService != null)
            {
                discoveryService.close(); // The OSCQuery service itself when OSCQuery is used
            }
            listener.close();
        }
    }
}

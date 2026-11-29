package org.example;

import ch.qos.logback.classic.LoggerContext;
import lombok.extern.slf4j.Slf4j;
import org.example.handy.ble.HandyBleAdapter;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * Ends the app once everything was stopped and disconnected.
 * <p>
 * {@code System.exit} is not enough on Windows after the Bluetooth library was used: the Java process then never
 * ends. It stays in the task list (holding the log file and the folder of the app) until it is ended in the Task
 * Manager. The library hangs while Windows unloads it, which is after Java has shut down, so neither a shutdown
 * hook nor {@code Runtime.halt} gets around it (both were tried with a Handy). The process is therefore ended from
 * the outside, with the taskkill command of Windows.
 */
@Slf4j
public final class AppExit
{
    /** How long the forced end may take before the normal exit is tried after all. */
    private static final long FORCED_EXIT_TIMEOUT_MS = 5_000;

    private AppExit()
    {
    }

    /**
     * Ends the process. Everything that has to be stopped or saved must be done before: when the process has to
     * be ended from the outside, the shutdown hooks do not run.
     */
    public static void exit(int status)
    {
        if (needsForcedExit(System.getProperty("os.name", ""), HandyBleAdapter.wasUsed()))
        {
            forceExit();
        }
        System.exit(status);
    }

    /** @return whether {@code System.exit} would leave the process behind */
    static boolean needsForcedExit(String osName, boolean bluetoothUsed)
    {
        return bluetoothUsed && osName.toLowerCase(Locale.ROOT).contains("windows");
    }

    /** Only returns when the process could not be ended. */
    private static void forceExit()
    {
        log.info("Closing (ending the process directly, the Bluetooth library would keep it running otherwise)");
        // Nothing is logged after this point, and what was logged so far is written to the file
        if (LoggerFactory.getILoggerFactory() instanceof LoggerContext loggerContext)
        {
            loggerContext.stop();
        }
        try
        {
            Process taskkill = new ProcessBuilder(taskkillPath(), "/F", "/PID",
                    Long.toString(ProcessHandle.current().pid()))
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start();
            taskkill.waitFor(FORCED_EXIT_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        }
        catch (IOException e)
        {
            // taskkill is part of Windows; without it the normal exit is all that is left
        }
        catch (InterruptedException e)
        {
            Thread.currentThread().interrupt();
        }
    }

    /** The full path, so that no other program called taskkill is started instead. */
    private static String taskkillPath()
    {
        String systemRoot = System.getenv("SystemRoot");
        return systemRoot == null || systemRoot.isBlank()
                ? "taskkill"
                : Path.of(systemRoot, "System32", "taskkill.exe").toString();
    }
}

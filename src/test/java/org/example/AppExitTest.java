package org.example;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class AppExitTest
{
    @Test
    void processIsOnlyEndedFromTheOutsideWhereItWouldStayBehind()
    {
        // The Bluetooth library hangs while Windows unloads it, which keeps the Java process running
        assertThat(AppExit.needsForcedExit("Windows 10", true)).isTrue();
        assertThat(AppExit.needsForcedExit("Windows 11", true)).isTrue();

        assertThat(AppExit.needsForcedExit("Windows 10", false)).isFalse();
        assertThat(AppExit.needsForcedExit("Linux", true)).isFalse();
        assertThat(AppExit.needsForcedExit("Mac OS X", true)).isFalse();
        assertThat(AppExit.needsForcedExit("", true)).isFalse();
    }
}

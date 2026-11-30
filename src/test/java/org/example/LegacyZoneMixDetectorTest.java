package org.example;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class LegacyZoneMixDetectorTest
{
    private static final String FRONT = "/avatar/parameters/OGB/Orf/Front/";
    private static final String BACK = "/avatar/parameters/OGB/Orf/Back/";

    private final LegacyZoneMixDetector detector = new LegacyZoneMixDetector();

    @Test
    void oneSocketIsFine()
    {
        assertThat(detector.update(FRONT + "PenOthersNewRoot", 0.5f, 0)).isEmpty();
        assertThat(detector.update(FRONT + "PenOthersNewRoot", 0.6f, 10)).isEmpty();
        // Self and others of the same socket are still one socket
        assertThat(detector.update(FRONT + "PenSelfNewRoot", 0.7f, 20)).isEmpty();
    }

    @Test
    void reportsTwoSocketsThatReportAtTheSameTimeOnce()
    {
        detector.update(FRONT + "PenOthersNewRoot", 0.5f, 0);

        assertThat(detector.update(BACK + "PenOthersNewRoot", 0.4f, 100)).containsExactly("Front", "Back");
        assertThat(detector.update(FRONT + "PenOthersNewRoot", 0.6f, 200)).isEmpty();
        assertThat(detector.update(BACK + "PenOthersNewRoot", 0.5f, 300)).isEmpty();
    }

    @Test
    void aSocketWithNothingInRangeDoesNotCount()
    {
        detector.update(FRONT + "PenOthersNewRoot", 0.5f, 0);
        detector.update(FRONT + "PenOthersNewRoot", 0f, 50);

        assertThat(detector.update(BACK + "PenOthersNewRoot", 0.4f, 100)).isEmpty();
    }

    @Test
    void aSocketThatReportedLongAgoDoesNotCount()
    {
        // For example the socket that was turned off when another one was turned on
        detector.update(FRONT + "PenOthersNewRoot", 0.5f, 0);

        assertThat(detector.update(BACK + "PenOthersNewRoot", 0.4f, LegacyZoneMixDetector.ACTIVE_WINDOW_MS + 1))
                .isEmpty();
    }

    @Test
    void reportsAgainForTheNextAvatar()
    {
        detector.update(FRONT + "PenOthersNewRoot", 0.5f, 0);
        assertThat(detector.update(BACK + "PenOthersNewRoot", 0.4f, 100)).isNotEmpty();

        detector.reset();
        detector.update(FRONT + "PenOthersNewRoot", 0.5f, 200);

        assertThat(detector.update(BACK + "PenOthersNewRoot", 0.4f, 300)).containsExactly("Front", "Back");
    }

    @Test
    void namesAreShownWithTheCharactersVrchatSent()
    {
        String sanitized = "/avatar/parameters/OGB/Orf/Front" + OscAddressSanitizer.REPLACEMENT_CHAR + "Socket/";
        detector.update(sanitized + "PenOthersNewRoot", 0.5f, 0);

        assertThat(detector.update(BACK + "PenOthersNewRoot", 0.4f, 100)).containsExactly("Front Socket", "Back");
    }

    @Test
    void tellsSocketsFromPenetrators()
    {
        assertThat(LegacyZoneMixDetector.isOrificeAddress(FRONT + "PenOthersNewRoot")).isTrue();
        assertThat(LegacyZoneMixDetector.isOrificeAddress("/avatar/parameters/OGB/Pen/Main/PenOthers")).isFalse();
    }
}

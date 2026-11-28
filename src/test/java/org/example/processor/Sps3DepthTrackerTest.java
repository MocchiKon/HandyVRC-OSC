package org.example.processor;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * The expected depths are the ones OscGoesBrrr calculates for the same values (see the SPS3 tests in
 * {@code OscGoesBrrr/src/plugins/vrchat/main/AvatarZone.test.ts}).
 */
class Sps3DepthTrackerTest
{
    private static final String PLUG = "/avatar/parameters/OGB/Plug/Test/";
    private static final String SOCKET = "/avatar/parameters/OGB/Socket/Test/";
    private static final String ANY_PLUG_OTHERS = "/avatar/parameters/OGB/Plug/*/DepthOthers";
    private static final String ANY_SOCKET_OTHERS = "/avatar/parameters/OGB/Socket/*/DepthOthers";

    private final List<Float> depths = new ArrayList<>();
    private int missingValuesRequests;

    @Test
    void plugDepthUsesTheLengthFromBothMultipliers()
    {
        plugDepthUsesTheLengthFromBothMultipliers("DepthSelf");
        depths.clear();
        plugDepthUsesTheLengthFromBothMultipliers("DepthOthers");
    }

    private void plugDepthUsesTheLengthFromBothMultipliers(String contact)
    {
        var tracker = tracker("/avatar/parameters/OGB/Plug/*/" + contact);

        tracker.update(values(PLUG + "LengthMult1", 0.01f, PLUG + "LengthMult2", 40f,
                PLUG + contact, 1f, PLUG + contact + "_PointSeparation", 0.1f));
        assertDepth(0.75f);

        tracker.update(values(PLUG + "LengthMult1", 0.02f));
        assertDepth(0.875f);
        tracker.update(values(PLUG + contact + "_PointSeparation", 0f));
        assertDepth(1f);
        tracker.update(values(PLUG + contact + "_PointSeparation", 1f));
        assertDepth(0f);
        tracker.update(values(PLUG + contact + "_PointSeparation", -1f));
        assertDepth(0f);
    }

    @Test
    void socketDepthUsesTheLengthAnSps3PlugTells()
    {
        socketDepthUsesTheLengthAnSps3PlugTells("DepthSelf");
        depths.clear();
        socketDepthUsesTheLengthAnSps3PlugTells("DepthOthers");
    }

    private void socketDepthUsesTheLengthAnSps3PlugTells(String contact)
    {
        var tracker = tracker("/avatar/parameters/OGB/Socket/*/" + contact);

        tracker.update(values(SOCKET + contact, 1f, SOCKET + contact + "_PointSeparation", 0.1f,
                SOCKET + contact + "_SenderLossyScaleZ", 0.4f, SOCKET + contact + "_CollisionTag_SPS/Plug/_public", 1f));
        assertDepth(0.75f);

        tracker.update(values(SOCKET + contact + "_SenderLossyScaleZ", 0.8f));
        assertDepth(0.875f);
        tracker.update(values(SOCKET + contact, 0f));
        assertDepth(0f);
        tracker.update(values(SOCKET + contact, 1f, SOCKET + contact + "_PointSeparation", -1f));
        assertDepth(0f);
    }

    @Test
    void plugWithoutAUsableLengthDoesNotMove()
    {
        for (float invalidMultiplier : new float[]{0f, -1f, Float.NaN, Float.POSITIVE_INFINITY})
        {
            depths.clear();
            var tracker = tracker(ANY_PLUG_OTHERS);

            tracker.update(values(PLUG + "LengthMult1", invalidMultiplier, PLUG + "LengthMult2", 40f,
                    PLUG + "DepthOthers", 1f, PLUG + "DepthOthers_PointSeparation", 0f));

            assertDepth(0f);
        }
    }

    @Test
    void lengthOfAnOlderPlugIsEstimatedFromTheSocketRadiusAndKeptWhileItIsInside()
    {
        var tracker = tracker(ANY_SOCKET_OTHERS);

        // Not saturated yet: length = separation - radius * (1 - proximity) = 0.5 - 0.2 * 0.5 = 0.4
        tracker.update(values(SOCKET + "DepthRadius", 0.2f, SOCKET + "DepthOthers", 0.5f,
                SOCKET + "DepthOthers_PointSeparation", 0.5f, SOCKET + "DepthOthers_SenderLossyScaleZ", 99f));
        assertDepth(0f);
        tracker.update(values(SOCKET + "DepthOthers", 1f, SOCKET + "DepthOthers_PointSeparation", 0.2f));
        assertDepth(0.5f);
        tracker.update(values(SOCKET + "DepthOthers_PointSeparation", 0.1f));
        assertDepth(0.75f);

        // The plug left, another (shorter) one enters and is saturated right away: its first contact is a lower bound
        tracker.update(values(SOCKET + "DepthOthers", 0f, SOCKET + "DepthOthers_PointSeparation", -1f));
        assertDepth(0f);
        tracker.update(values(SOCKET + "DepthOthers", 1f, SOCKET + "DepthOthers_PointSeparation", 0.3f));
        assertDepth(0f);
        tracker.update(values(SOCKET + "DepthOthers_PointSeparation", 0.15f));
        assertDepth(0.5f);
    }

    @Test
    void estimatedLengthIsRefreshedWhileThePlugIsNotSaturated()
    {
        var tracker = tracker(ANY_SOCKET_OTHERS);

        tracker.update(values(SOCKET + "DepthRadius", 1f, SOCKET + "DepthOthers", 0.7f,
                SOCKET + "DepthOthers_PointSeparation", 0.7f));
        tracker.update(values(SOCKET + "DepthOthers", 0.8f, SOCKET + "DepthOthers_PointSeparation", 0.8f));
        tracker.update(values(SOCKET + "DepthOthers", 1f, SOCKET + "DepthOthers_PointSeparation", 0.3f));

        assertDepth(0.5f);
    }

    @Test
    void senderScaleIsOnlyTrustedWhileTheTagOfAnSps3PlugIsSet()
    {
        var tracker = tracker(ANY_SOCKET_OTHERS);

        // An older plug that is longer than the socket is wide; the sender scale means nothing for it
        tracker.update(values(SOCKET + "DepthRadius", 0.1f, SOCKET + "DepthOthers", 0.5f,
                SOCKET + "DepthOthers_PointSeparation", 1.25f, SOCKET + "DepthOthers_SenderLossyScaleZ", 5000f));
        tracker.update(values(SOCKET + "DepthOthers", 1f, SOCKET + "DepthOthers_PointSeparation", 0.6f));
        assertDepth(0.5f);

        tracker.update(values(SOCKET + "DepthOthers_CollisionTag_SPS/Plug/private", 1f,
                SOCKET + "DepthOthers_SenderLossyScaleZ", 0.8f));
        assertDepth(0.25f);

        tracker.update(values(SOCKET + "DepthOthers_CollisionTag_SPS/Plug/private", 0f));
        assertDepth(0f);
    }

    @Test
    void depthIsOnlyReportedWhenItChanged()
    {
        var tracker = tracker(ANY_PLUG_OTHERS);
        tracker.update(values(PLUG + "LengthMult1", 0.01f, PLUG + "LengthMult2", 40f,
                PLUG + "DepthOthers", 0.5f, PLUG + "DepthOthers_PointSeparation", 0.1f));
        assertThat(depths).hasSize(1);
        assertDepth(0.75f);

        // What VRChat sends for a plug every frame next to the separation the depth is calculated from. A depth
        // that is reported again looks like the user stopped moving, which stops the device
        tracker.update(values(PLUG + "DepthOthers", 0.52f));
        tracker.update(values(PLUG + "DepthOthers_SenderVelocityMagnitude", 0.3f));
        tracker.update(values(PLUG + "TouchOthers", 0.9f, PLUG + "DepthSelf", 0.2f));
        tracker.update(values(PLUG + "DepthOthers_PointSeparation", 0.1f));
        tracker.seed(values(PLUG + "LengthMult2", 40f, PLUG + "FrotOthers", 0f));
        assertThat(depths).hasSize(1);

        tracker.update(values(PLUG + "DepthOthers_PointSeparation", 0.2f));
        assertThat(depths).hasSize(2);
        assertDepth(0.5f);
    }

    @Test
    void jitterOfThePlugLengthDoesNotChangeTheDepth()
    {
        var tracker = tracker(ANY_PLUG_OTHERS);
        tracker.update(values(PLUG + "LengthMult1", 0.01f, PLUG + "LengthMult2", 40f,
                PLUG + "DepthOthers", 1f, PLUG + "DepthOthers_PointSeparation", 0.1f));

        // The scale of the avatar is measured with a contact, so it is never perfectly still
        tracker.update(values(PLUG + "LengthMult1", 0.010001f));
        tracker.update(values(PLUG + "LengthMult1", 0.009999f));
        assertThat(depths).hasSize(1);
        assertDepth(0.75f);

        // The avatar was scaled up: the plug is longer now
        tracker.update(values(PLUG + "LengthMult1", 0.0125f));
        assertThat(depths).hasSize(2);
        assertDepth(0.8f);
    }

    @Test
    void onlyTheConfiguredContactMovesTheDevice()
    {
        var tracker = tracker(ANY_PLUG_OTHERS);

        tracker.update(values(PLUG + "LengthMult1", 0.01f, PLUG + "LengthMult2", 40f,
                PLUG + "DepthSelf", 1f, PLUG + "DepthSelf_PointSeparation", 0.1f));
        assertDepth(0f);

        tracker.update(values(PLUG + "DepthOthers", 1f, PLUG + "DepthOthers_PointSeparation", 0.2f));
        assertDepth(0.5f);
    }

    @Test
    void theDeepestOfSeveralPlugsIsReported()
    {
        var tracker = tracker(ANY_PLUG_OTHERS);
        String other = "/avatar/parameters/OGB/Plug/Other/";

        tracker.update(values(PLUG + "LengthMult1", 0.01f, PLUG + "LengthMult2", 40f,
                PLUG + "DepthOthers", 1f, PLUG + "DepthOthers_PointSeparation", 0.1f));
        assertDepth(0.75f);

        // Values of a plug that is not in use must not pull the device out
        tracker.update(values(other + "LengthMult1", 0.01f, other + "LengthMult2", 20f, other + "DepthOthers", 0f,
                other + "DepthOthers_PointSeparation", -1f));
        assertDepth(0.75f);
    }

    @Test
    void plugsAndSocketsThatNoPatternFollowsAreIgnored()
    {
        var tracker = tracker("/avatar/parameters/OGB/Plug/Mine/DepthOthers");

        tracker.update(values(PLUG + "LengthMult1", 0.01f, PLUG + "LengthMult2", 40f,
                PLUG + "DepthOthers", 1f, PLUG + "DepthOthers_PointSeparation", 0.1f,
                SOCKET + "DepthOthers", 1f, "/avatar/parameters/OGB/Pen/Test/PenOthers", 0.5f));

        assertThat(depths).isEmpty();
    }

    @Test
    void valuesReadThroughOscQueryCompleteTheOnesVrchatDoesNotSend()
    {
        var tracker = tracker(ANY_PLUG_OTHERS);

        tracker.update(values(PLUG + "DepthOthers", 1f, PLUG + "DepthOthers_PointSeparation", 0.1f));
        assertDepth(0f);
        assertThat(missingValuesRequests).isEqualTo(1);

        tracker.seed(values(PLUG + "LengthMult1", 0.01f, PLUG + "LengthMult2", 40f,
                PLUG + "DepthOthers", 0f, PLUG + "DepthOthers_PointSeparation", -1f));

        // The contact was received over OSC, so the older state read through OSCQuery does not replace it
        assertDepth(0.75f);
    }

    @Test
    void newerValuesReadThroughOscQueryReplaceOlderOnes()
    {
        var tracker = tracker(ANY_PLUG_OTHERS);

        tracker.seed(values(PLUG + "LengthMult1", 0.01f, PLUG + "LengthMult2", 40f,
                PLUG + "DepthOthers", 1f, PLUG + "DepthOthers_PointSeparation", 0.2f));
        assertDepth(0.5f);

        tracker.seed(values(PLUG + "LengthMult2", 80f));
        assertDepth(0.75f);
    }

    @Test
    void plugThatVrchatNoLongerReportsIsForgotten()
    {
        var tracker = tracker(ANY_PLUG_OTHERS);
        String newPlug = "/avatar/parameters/OGB/Plug/New/";

        // Right after an avatar change VRChat still reported the plug of the previous avatar, in contact
        tracker.seed(values(PLUG + "LengthMult1", 0.01f, PLUG + "LengthMult2", 40f,
                PLUG + "DepthOthers", 1f, PLUG + "DepthOthers_PointSeparation", 0.1f));
        assertDepth(0.75f);

        tracker.seed(values(newPlug + "LengthMult1", 0.01f, newPlug + "LengthMult2", 20f));
        assertDepth(0f);
    }

    @Test
    void plugThatSentValuesOverOscIsKeptWhenItIsMissingFromOscQuery()
    {
        var tracker = tracker(ANY_PLUG_OTHERS);
        tracker.update(values(PLUG + "LengthMult1", 0.01f, PLUG + "LengthMult2", 40f,
                PLUG + "DepthOthers", 1f, PLUG + "DepthOthers_PointSeparation", 0.1f));
        assertDepth(0.75f);

        tracker.seed(values());
        tracker.update(values(PLUG + "DepthOthers_PointSeparation", 0.2f));

        assertDepth(0.5f);
    }

    @Test
    void resetForgetsTheAvatar()
    {
        var tracker = tracker(ANY_PLUG_OTHERS);
        tracker.update(values(PLUG + "LengthMult1", 0.01f, PLUG + "LengthMult2", 40f,
                PLUG + "DepthOthers", 1f, PLUG + "DepthOthers_PointSeparation", 0.1f));
        assertThat(depths).hasSize(1);

        tracker.reset();

        // The length of the plug of the previous avatar is gone
        tracker.update(values(PLUG + "DepthOthers", 1f, PLUG + "DepthOthers_PointSeparation", 0.1f));
        assertThat(depths).hasSize(1);

        // The depth starts at 0 again, so the depth it had before the reset is reported again
        tracker.update(values(PLUG + "LengthMult1", 0.01f, PLUG + "LengthMult2", 40f));
        assertThat(depths).hasSize(2);
        assertDepth(0.75f);
    }

    @Test
    void lengthThatWasReadTooEarlyIsAskedForAgain()
    {
        var tracker = tracker(ANY_PLUG_OTHERS);

        // Right after an avatar was loaded VRChat reports its scale as 0 until it was measured
        tracker.seed(values(PLUG + "LengthMult1", 0f, PLUG + "LengthMult2", 40f));
        tracker.update(values(PLUG + "DepthOthers", 1f, PLUG + "DepthOthers_PointSeparation", 0.1f));
        assertThat(depths).isEmpty();
        assertThat(missingValuesRequests).isEqualTo(1);

        tracker.seed(values(PLUG + "LengthMult1", 0.01f, PLUG + "LengthMult2", 40f));
        assertDepth(0.75f);
    }

    private Sps3DepthTracker tracker(String... contactPatterns)
    {
        return new Sps3DepthTracker(List.of(contactPatterns), depths::add, () -> missingValuesRequests++);
    }

    /** Checks the depth the device was told last; it rests at 0 until the first depth is reported. */
    private void assertDepth(float expected)
    {
        float current = depths.isEmpty() ? 0f : depths.getLast();
        assertThat(current).isCloseTo(expected, within(0.0001f));
    }

    private static Map<String, Float> values(Object... addressesAndValues)
    {
        Map<String, Float> values = new LinkedHashMap<>();
        for (int i = 0; i < addressesAndValues.length; i += 2)
        {
            values.put((String) addressesAndValues[i], (Float) addressesAndValues[i + 1]);
        }
        return values;
    }
}

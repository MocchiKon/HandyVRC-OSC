package org.example.oscquery;

import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * Logs the SPS parameters that VRChat currently exposes through OSCQuery and checks the configured avatar
 * parameters against them. Purely informational: receiving and processing of OSC messages never depends on it.
 */
@Slf4j
@NoArgsConstructor(access = lombok.AccessLevel.PRIVATE)
public final class SpsParameterValidator
{
    /** Upper limit for the extra list of SPS-like parameters, just to keep the log readable. */
    private static final int MAX_OTHER_PARAMETERS_LOGGED = 50;
    /** Added by VRCFury (SPS 3) to avatars that were built with haptics turned off. */
    private static final String HAPTICS_DISABLED_PARAMETER = "/avatar/parameters/OGB/HapticsDisabled";
    private static final String LEGACY_PARAMETER = "avatarParameter (SPS 1/2)";
    private static final String TIP_PARAMETER = "tip parameter (SPS 1/2, derived from avatarParameter)";

    /**
     * Logs all penetrator/orifice candidates found in the OSC namespace of VRChat and validates the configured
     * parameters against them.
     * <p>
     * The app listens for the parameters of SPS 2 and of SPS 3 at the same time, while an avatar only has the ones
     * of the version it was built with. Parameters that match nothing are therefore only a problem when none of
     * the configured parameters match.
     *
     * @param parameters        all nodes VRChat exposes below {@code /avatar/parameters}
     * @param legacyParameters  SPS 2 parameters the app listens for (may contain OSC wildcards)
     * @param tipParameters     tip parameters derived from {@code legacyParameters} (ORIFICE only, empty otherwise)
     * @param sps3Parameters    SPS 3 depth contacts the app follows (may contain OSC wildcards)
     */
    public static void logReport(Collection<OscQueryNode> parameters, List<String> legacyParameters,
                                 List<String> tipParameters, List<String> sps3Parameters)
    {
        if (parameters.isEmpty())
        {
            log.info("OSCQuery did not report any avatar parameter yet - is an avatar loaded in VRChat?");
            return;
        }

        SpsParameterDetector.Detection detection = SpsParameterDetector.detect(parameters);
        log.info(buildCandidatesReport(parameters.size(), detection));
        if (parameters.stream().anyMatch(parameter -> HAPTICS_DISABLED_PARAMETER.equals(parameter.path())))
        {
            log.warn("This avatar has the parameter OGB/HapticsDisabled: it was built with haptics turned off in"
                    + " VRCFury, so it does not send the SPS parameters this app needs.");
        }
        logValidation(parameters, legacyParameters, tipParameters, sps3Parameters);
    }

    private static String buildCandidatesReport(int parameterCount, SpsParameterDetector.Detection detection)
    {
        StringBuilder report = new StringBuilder();
        report.append("SPS parameter candidates reported by VRChat OSCQuery (%d avatar parameter(s) in total):"
                .formatted(parameterCount));
        report.append("\n  SPS version of the avatar: ").append(describeVersion(detection));
        appendSps3Candidates(report, "PENETRATOR candidates of SPS 3 (depth contacts of plugs)", detection.sps3PlugContacts());
        appendSps3Candidates(report, "ORIFICE candidates of SPS 3 (depth contacts of sockets)", detection.sps3SocketContacts());
        if (detection.hasLegacySps() || !detection.hasSps3())
        {
            appendOrificeCandidates(report, detection);
            appendPenetratorCandidates(report, detection);
        }
        appendOtherCandidates(report, detection);
        return report.toString();
    }

    private static String describeVersion(SpsParameterDetector.Detection detection)
    {
        if (detection.hasSps3() && detection.hasLegacySps())
        {
            return "SPS 3 (OGB/Plug, OGB/Socket) and SPS 1/2 (OGB/Pen, OGB/Orf) parameters found, both are used";
        }
        if (detection.hasSps3())
        {
            return "SPS 3 (OGB/Plug, OGB/Socket)";
        }
        if (detection.hasLegacySps())
        {
            return "SPS 1/2 (OGB/Pen, OGB/Orf)";
        }
        return "no SPS parameters found";
    }

    private static void appendSps3Candidates(StringBuilder report, String title, List<String> contacts)
    {
        if (contacts.isEmpty())
        {
            return;
        }
        report.append("\n  ").append(title).append(':');
        for (String contact : contacts)
        {
            report.append("\n    ").append(contact);
        }
    }

    private static void appendOrificeCandidates(StringBuilder report, SpsParameterDetector.Detection detection)
    {
        List<SpsParameterDetector.PenetratorPair> pairs = detection.orificePairs();
        List<String> incomplete = detection.incompleteOrificeParameters();
        if (pairs.isEmpty() && incomplete.isEmpty())
        {
            report.append("\n  ORIFICE candidates: none (no *NewRoot/*NewTip proximity parameters)");
            return;
        }
        report.append("\n  ORIFICE candidates (root proximity -> tip proximity):");
        for (SpsParameterDetector.PenetratorPair pair : pairs)
        {
            report.append("\n    ").append(pair.rootParameter());
            report.append("\n      -> ").append(pair.tipParameter());
        }
        for (String parameter : incomplete)
        {
            String missingCounterpart = parameter.endsWith(SpsParameterDetector.NEW_ROOT_SUFFIX)
                    ? SpsParameterDetector.NEW_TIP_SUFFIX
                    : SpsParameterDetector.NEW_ROOT_SUFFIX;
            report.append("\n    ").append(parameter)
                    .append(" (INCOMPLETE: its ").append(missingCounterpart).append(" counterpart is missing)");
        }
    }

    private static void appendPenetratorCandidates(StringBuilder report, SpsParameterDetector.Detection detection)
    {
        List<String> penetrators = detection.penetratorParameters();
        if (penetrators.isEmpty())
        {
            report.append("\n  PENETRATOR candidates: none (no PenOthers/PenSelf parameters)");
            return;
        }
        report.append("\n  PENETRATOR candidates (penetration amount):");
        for (String parameter : penetrators)
        {
            report.append("\n    ").append(parameter);
        }
    }

    private static void appendOtherCandidates(StringBuilder report, SpsParameterDetector.Detection detection)
    {
        List<String> others = detection.otherSpsParameters();
        if (others.isEmpty())
        {
            return;
        }
        int logged = Math.min(others.size(), MAX_OTHER_PARAMETERS_LOGGED);
        report.append("\n  Other SPS-like parameters (%d, showing %d):".formatted(others.size(), logged));
        for (String parameter : others.subList(0, logged))
        {
            report.append("\n    ").append(parameter);
        }
    }

    private static void logValidation(Collection<OscQueryNode> parameters, List<String> legacyParameters,
                                      List<String> tipParameters, List<String> sps3Parameters)
    {
        log.info("Validating configured avatar parameters against the OSCQuery namespace of VRChat:");
        List<ConfiguredParameter> configured = new ArrayList<>();
        legacyParameters.forEach(pattern -> configured.add(new ConfiguredParameter(LEGACY_PARAMETER, pattern)));
        tipParameters.forEach(pattern -> configured.add(new ConfiguredParameter(TIP_PARAMETER, pattern)));
        sps3Parameters.forEach(pattern -> configured.add(new ConfiguredParameter("depth contact (SPS 3)", pattern)));

        boolean anyMatch = false;
        boolean legacyMatch = false;
        List<ConfiguredParameter> unmatched = new ArrayList<>();
        for (ConfiguredParameter parameter : configured)
        {
            List<OscQueryNode> matches = SpsParameterDetector.matchingNodes(parameter.pattern(), parameters);
            if (matches.isEmpty())
            {
                unmatched.add(parameter);
                continue;
            }
            anyMatch = true;
            legacyMatch |= parameter.name().equals(LEGACY_PARAMETER);
            logMatches(parameter, matches);
        }
        for (ConfiguredParameter parameter : unmatched)
        {
            // A tip parameter is needed whenever its root parameter is there
            boolean needed = !anyMatch || legacyMatch && parameter.name().equals(TIP_PARAMETER);
            if (needed)
            {
                log.warn("  {} '{}' does NOT match any parameter exposed by VRChat right now! Check 'SPS type' and"
                                + " the avatar parameter in the settings, and the candidates logged above.",
                        parameter.name(), parameter.pattern());
            }
            else
            {
                log.info("  {} '{}' is not used by this avatar", parameter.name(), parameter.pattern());
            }
        }
    }

    private static void logMatches(ConfiguredParameter parameter, List<OscQueryNode> matches)
    {
        log.info("  {} '{}' matches {} parameter(s):", parameter.name(), parameter.pattern(), matches.size());
        for (OscQueryNode match : matches)
        {
            log.info("    {}", match.describe());
            if (!match.isNumeric())
            {
                log.warn("      Parameter '{}' is not a numeric parameter, so it cannot be used to move the device!",
                        match.path());
            }
        }
    }

    /** A parameter (pattern) the app listens for, with the name it is called in the log. */
    private record ConfiguredParameter(String name, String pattern)
    {
    }
}

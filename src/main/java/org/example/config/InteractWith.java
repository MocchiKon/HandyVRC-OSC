package org.example.config;

/**
 * Whose SPS contacts move the device. Picks the default avatar parameter (see
 * {@link ConfigProperties#defaultAvatarParameter}), so that a custom parameter is only needed for unusual avatars.
 */
public enum InteractWith
{
    /** Only your own body, for example your penetrator in your own orifice (also handy for testing alone). */
    SELF("PenSelf", "DepthSelf"),
    /** Only other players. */
    OTHERS("PenOthers", "DepthOthers"),
    /** Yourself and other players, as an OSC pattern that matches both parameters. */
    BOTH("{PenSelf,PenOthers}", "{DepthSelf,DepthOthers}");

    private final String parameterName;
    private final String sps3ContactName;

    InteractWith(String parameterName, String sps3ContactName)
    {
        this.parameterName = parameterName;
        this.sps3ContactName = sps3ContactName;
    }

    /**
     * @return name of the SPS 2 parameter (or OSC pattern) without the 'NewRoot' suffix of the orifice parameters
     */
    public String parameterName()
    {
        return parameterName;
    }

    /** @return name of the SPS 3 depth contact (or OSC pattern) of a plug or socket */
    public String sps3ContactName()
    {
        return sps3ContactName;
    }
}

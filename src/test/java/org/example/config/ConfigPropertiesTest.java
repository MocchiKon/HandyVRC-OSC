package org.example.config;

import org.example.processor.ParameterProcessorType;
import org.example.processor.SpsType;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ConfigPropertiesTest
{
    @Test
    void defaultsUseSmoothedModeAndTheDefaultAvatarParameter()
    {
        var defaults = ConfigProperties.defaults();

        assertThat(defaults.processingAlgorithm()).isEqualTo(ParameterProcessorType.HDSP_SMOOTHED);
        assertThat(defaults.fullyPenetratedAtValue()).isEqualTo(85f);
        assertThat(defaults.customAvatarParameter()).isFalse();
        assertThat(defaults.avatarParameter()).isEqualTo(ConfigProperties.defaultAvatarParameter(defaults.spsType(), defaults.interactWith()));
        assertThat(defaults.handyApplicationId()).isEqualTo("oscT9zwCSnAKDYMthQ4yY_5m8jMUYY-W");
        assertThat(defaults.validate()).isNull();
    }

    @Test
    void defaultAvatarParameterFollowsInteractWith()
    {
        assertThat(ConfigProperties.defaultAvatarParameter(SpsType.PENETRATOR, InteractWith.OTHERS))
                .isEqualTo(ConfigProperties.DEFAULT_PENETRATOR_PARAMETER);
        assertThat(ConfigProperties.defaultAvatarParameter(SpsType.ORIFICE, InteractWith.OTHERS))
                .isEqualTo(ConfigProperties.DEFAULT_ORIFICE_PARAMETER);
        assertThat(ConfigProperties.defaultAvatarParameter(SpsType.PENETRATOR, InteractWith.SELF))
                .isEqualTo("/avatar/parameters/OGB/Pen/*/PenSelf");
        assertThat(ConfigProperties.defaultAvatarParameter(SpsType.ORIFICE, InteractWith.SELF))
                .isEqualTo("/avatar/parameters/OGB/Orf/*/PenSelfNewRoot");
        assertThat(ConfigProperties.defaultAvatarParameter(SpsType.PENETRATOR, InteractWith.BOTH))
                .isEqualTo("/avatar/parameters/OGB/Pen/*/{PenSelf,PenOthers}");
    }

    @Test
    void orificeParameterForBothHasAMatchingTipParameter()
    {
        String root = ConfigProperties.defaultAvatarParameter(SpsType.ORIFICE, InteractWith.BOTH);

        assertThat(root).isEqualTo("/avatar/parameters/OGB/Orf/*/{PenSelf,PenOthers}NewRoot");
        assertThat(ConfigProperties.penetratorTipParameter(SpsType.ORIFICE, root))
                .isEqualTo("/avatar/parameters/OGB/Orf/*/{PenSelf,PenOthers}NewTip");
        assertThat(ConfigProperties.validateAvatarParameter(SpsType.ORIFICE, root)).isNull();
    }

    @Test
    void tipParameterIsOnlyDerivedForOrifice()
    {
        String root = "/avatar/parameters/OGB/Orf/*/PenOthersNewRoot";

        assertThat(ConfigProperties.penetratorTipParameter(SpsType.ORIFICE, root))
                .isEqualTo("/avatar/parameters/OGB/Orf/*/PenOthersNewTip");
        assertThat(ConfigProperties.penetratorTipParameter(SpsType.PENETRATOR, root)).isNull();
    }

    @Test
    void defaultSps3ParameterFollowsSpsTypeAndInteractWith()
    {
        assertThat(ConfigProperties.defaultSps3Parameter(SpsType.PENETRATOR, InteractWith.OTHERS))
                .isEqualTo(ConfigProperties.DEFAULT_SPS3_PENETRATOR_PARAMETER)
                .isEqualTo("/avatar/parameters/OGB/Plug/*/DepthOthers");
        assertThat(ConfigProperties.defaultSps3Parameter(SpsType.ORIFICE, InteractWith.OTHERS))
                .isEqualTo(ConfigProperties.DEFAULT_SPS3_ORIFICE_PARAMETER)
                .isEqualTo("/avatar/parameters/OGB/Socket/*/DepthOthers");
        assertThat(ConfigProperties.defaultSps3Parameter(SpsType.PENETRATOR, InteractWith.SELF))
                .isEqualTo("/avatar/parameters/OGB/Plug/*/DepthSelf");
        assertThat(ConfigProperties.defaultSps3Parameter(SpsType.ORIFICE, InteractWith.BOTH))
                .isEqualTo("/avatar/parameters/OGB/Socket/*/{DepthSelf,DepthOthers}");
    }

    @Test
    void withoutACustomParameterBothSpsVersionsAreListenedFor()
    {
        var penetrator = ConfigProperties.defaults();
        assertThat(penetrator.legacyParameters()).containsExactly("/avatar/parameters/OGB/Pen/*/PenOthers");
        assertThat(penetrator.legacyTipParameters()).isEmpty();
        assertThat(penetrator.sps3Parameters()).containsExactly("/avatar/parameters/OGB/Plug/*/DepthOthers");

        var orifice = penetrator.toBuilder()
                .spsType(SpsType.ORIFICE)
                .interactWith(InteractWith.BOTH)
                .avatarParameter(ConfigProperties.defaultAvatarParameter(SpsType.ORIFICE, InteractWith.BOTH))
                .build();
        assertThat(orifice.legacyParameters()).containsExactly("/avatar/parameters/OGB/Orf/*/{PenSelf,PenOthers}NewRoot");
        assertThat(orifice.legacyTipParameters()).containsExactly("/avatar/parameters/OGB/Orf/*/{PenSelf,PenOthers}NewTip");
        assertThat(orifice.sps3Parameters()).containsExactly(
                "/avatar/parameters/OGB/Socket/*/DepthSelf", "/avatar/parameters/OGB/Socket/*/DepthOthers");
    }

    @Test
    void customParameterDecidesWhichSpsVersionIsListenedFor()
    {
        var sps2 = custom(SpsType.PENETRATOR, "/avatar/parameters/OGB/Pen/Mine/PenOthers");
        assertThat(sps2.legacyParameters()).containsExactly("/avatar/parameters/OGB/Pen/Mine/PenOthers");
        assertThat(sps2.sps3Parameters()).isEmpty();

        var sps3 = custom(SpsType.ORIFICE, "/avatar/parameters/OGB/Socket/Mine/{DepthSelf,DepthOthers}");
        assertThat(sps3.legacyParameters()).isEmpty();
        assertThat(sps3.legacyTipParameters()).isEmpty();
        assertThat(sps3.sps3Parameters()).containsExactly(
                "/avatar/parameters/OGB/Socket/Mine/DepthSelf", "/avatar/parameters/OGB/Socket/Mine/DepthOthers");
        assertThat(sps3.validate()).isNull();

        var both = custom(SpsType.PENETRATOR, "/avatar/parameters/OGB/{Pen/Mine/PenOthers,Plug/Mine/DepthOthers}");
        assertThat(both.legacyParameters()).containsExactly("/avatar/parameters/OGB/Pen/Mine/PenOthers");
        assertThat(both.sps3Parameters()).containsExactly("/avatar/parameters/OGB/Plug/Mine/DepthOthers");
        assertThat(both.validate()).isNull();
    }

    @Test
    void sps3ParameterHasToNameADepthContact()
    {
        assertThat(ConfigProperties.validateAvatarParameter(SpsType.PENETRATOR,
                "/avatar/parameters/OGB/Plug/*/DepthOthers")).isNull();
        assertThat(ConfigProperties.validateAvatarParameter(SpsType.ORIFICE,
                "/avatar/parameters/OGB/Socket/*/Depth*")).isNull();
        assertThat(ConfigProperties.validateAvatarParameter(SpsType.PENETRATOR,
                "/avatar/parameters/OGB/Plug/*/DepthOthers_PointSeparation")).contains("DepthOthers");
        assertThat(ConfigProperties.validateAvatarParameter(SpsType.ORIFICE,
                "/avatar/parameters/OGB/Socket/*/TouchOthers")).contains("DepthOthers");
    }

    private static ConfigProperties custom(SpsType spsType, String avatarParameter)
    {
        return ConfigProperties.defaults().toBuilder()
                .spsType(spsType)
                .avatarParameter(avatarParameter)
                .customAvatarParameter(true)
                .build();
    }

    @Test
    void emptyAvatarParameterIsInvalid()
    {
        assertThat(ConfigProperties.validateAvatarParameter(SpsType.PENETRATOR, " ")).isNotNull();
    }

    @Test
    void toLoggableStringContainsTheSettings()
    {
        var config = ConfigProperties.defaults().toBuilder()
                .avatarParameter("/avatar/parameters/OGB/Pen/*/PenOthers")
                .build();

        assertThat(config.toLoggableString())
                .contains("avatarParameter=/avatar/parameters/OGB/Pen/*/PenOthers")
                .contains("spsType=PENETRATOR");
    }

    @Test
    void toLoggableStringMasksTheWifiSecrets()
    {
        var config = ConfigProperties.defaults().toBuilder()
                .connection(ConnectionType.WIFI)
                .connectionKey("AbC12345")
                .handyApplicationId("my-secret-app-id")
                .build();

        assertThat(config.toLoggableString())
                .doesNotContain("AbC12345")
                .doesNotContain("my-secret-app-id")
                .doesNotContain("Ab***45")
                .doesNotContain("my***id")
                .contains("connectionKey=Ab***")
                .contains("handyApplicationId=my***");
    }

    @Test
    void maskingKeepsOnlyTheFirstTwoCharactersAndThreeAsterisks()
    {
        assertThat(ConfigProperties.maskSecret("ABCDEF1")).isEqualTo("AB***");
        assertThat(ConfigProperties.maskSecret("N")).isEqualTo("N***");
        assertThat(ConfigProperties.maskSecret("")).isEqualTo("***");
        assertThat(ConfigProperties.maskSecret(null)).isEqualTo("***");
    }
}

package org.example.gui;

import org.example.config.ConfigProperties;
import org.junit.jupiter.api.Test;

import javax.swing.AbstractButton;
import javax.swing.SwingUtilities;
import java.awt.Component;
import java.awt.Container;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class SettingsPanelAvatarParameterTest
{
    @Test
    void tellsWhichSps3ParameterIsUsedUnlessTheParameterIsCustom() throws Exception
    {
        var lastConfig = new AtomicReference<ConfigProperties>();
        SwingUtilities.invokeAndWait(() ->
        {
            var panel = new SettingsPanel(ConfigProperties.defaults(), lastConfig::set, () -> {}, null);

            WrappingText hint = sps3Hint(panel);
            assertThat(hint.isVisible()).isTrue();
            assertThat(hint.getText()).contains(ConfigProperties.DEFAULT_SPS3_PENETRATOR_PARAMETER);

            customParameterCheckBox(panel).doClick();

            assertThat(hint.isVisible()).isFalse();
            assertThat(lastConfig.get().customAvatarParameter()).isTrue();
            // Only what is in the text field is listened for now
            assertThat(lastConfig.get().sps3Parameters()).isEmpty();
        });
    }

    private static WrappingText sps3Hint(Container panel)
    {
        return components(panel).stream()
                .filter(WrappingText.class::isInstance)
                .map(WrappingText.class::cast)
                .filter(text -> text.getText().contains("SPS 3"))
                .findFirst()
                .orElseThrow();
    }

    private static AbstractButton customParameterCheckBox(Container panel)
    {
        return components(panel).stream()
                .filter(AbstractButton.class::isInstance)
                .map(AbstractButton.class::cast)
                .filter(button -> "Use a custom avatar parameter".equals(button.getText()))
                .findFirst()
                .orElseThrow();
    }

    private static List<Component> components(Container container)
    {
        List<Component> components = new ArrayList<>();
        for (Component component : container.getComponents())
        {
            components.add(component);
            if (component instanceof Container child)
            {
                components.addAll(components(child));
            }
        }
        return components;
    }
}

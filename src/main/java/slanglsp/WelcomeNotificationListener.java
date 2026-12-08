package slanglsp;

import com.intellij.ide.plugins.DynamicPluginListener;
import com.intellij.ide.plugins.IdeaPluginDescriptor;
import org.jetbrains.annotations.NotNull;

public final class WelcomeNotificationListener implements DynamicPluginListener {
    @Override
    public void pluginLoaded(@NotNull IdeaPluginDescriptor pluginDescriptor) {
        WelcomeNotificationKt.showWelcomeAfterInstallation(pluginDescriptor);
    }
}

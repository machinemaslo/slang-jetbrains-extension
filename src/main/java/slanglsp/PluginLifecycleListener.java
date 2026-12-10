package slanglsp;

import com.intellij.ide.plugins.DynamicPluginListener;
import com.intellij.ide.plugins.IdeaPluginDescriptor;
import org.jetbrains.annotations.NotNull;

// A Java listener inherits the platform defaults without generating overrides for deprecated callbacks.
public final class PluginLifecycleListener implements DynamicPluginListener {
    @Override
    public void pluginLoaded(@NotNull IdeaPluginDescriptor pluginDescriptor) {
        PluginLifecycleKt.onSlangPluginLoaded(pluginDescriptor);
    }

    @Override
    public void beforePluginUnload(@NotNull IdeaPluginDescriptor pluginDescriptor, boolean isUpdate) {
        PluginLifecycleKt.beforeSlangPluginUnload(pluginDescriptor);
    }
}

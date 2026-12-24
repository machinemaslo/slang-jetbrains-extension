package slanglsp.editor.rendergraph;

import com.intellij.openapi.project.DumbAware;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowFactory;
import org.jetbrains.annotations.NotNull;

// Inherit platform defaults without generating overrides for deprecated tool window callbacks.
public final class GraphInspectorWindow implements ToolWindowFactory, DumbAware {
    @Override
    public void createToolWindowContent(@NotNull Project project, @NotNull ToolWindow toolWindow) {
        project.getService(GraphEditors.class).install(toolWindow.getContentManager());
    }
}

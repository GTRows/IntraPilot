// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.statusbar;

import static ee.carlrobert.codegpt.CodeGPTKeys.COMPLETION_IN_PROGRESS;

import com.intellij.openapi.actionSystem.ActionGroup;
import com.intellij.openapi.actionSystem.ActionManager;
import com.intellij.openapi.actionSystem.DataContext;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.popup.JBPopupFactory;
import com.intellij.openapi.ui.popup.JBPopupFactory.ActionSelectionAid;
import com.intellij.openapi.ui.popup.ListPopup;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.openapi.wm.StatusBar;
import com.intellij.openapi.wm.StatusBarWidget;
import com.intellij.openapi.wm.WindowManager;
import com.intellij.openapi.wm.impl.status.EditorBasedStatusBarPopup;
import ee.carlrobert.codegpt.CodeGPTBundle;
import ee.carlrobert.codegpt.Icons;
import ee.carlrobert.codegpt.codecompletions.CompletionProgressNotifier;
import javax.swing.Timer;
import org.jetbrains.annotations.NonNls;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

public class CodeGPTStatusBarWidget extends EditorBasedStatusBarPopup {

  private static final String ID = "ee.carlrobert.codegpt.statusbar.widget";
  private final Timer progressTimer = new Timer(1000, event -> refreshStatus());

  public CodeGPTStatusBarWidget(Project project) {
    super(project, false);

    Disposer.register(this, progressTimer::stop);
    project.getMessageBus()
        .connect(this)
        .subscribe(
            CompletionProgressNotifier.Companion.getCOMPLETION_PROGRESS_TOPIC(),
            (CompletionProgressNotifier) () -> {
              CodeGPTStatusBarWidget widget = findWidget(project);
              if (widget != null) {
                widget.refreshStatus();
              }
            });
  }

  @Override
  protected @NotNull WidgetState getWidgetState(@Nullable VirtualFile file) {
    var completionInProgress = COMPLETION_IN_PROGRESS.get(getProject());
    var status = CompletionProgressNotifier.activeStatus(getProject());
    if (status != null) {
      progressTimer.start();
    } else {
      progressTimer.stop();
    }
    var loading = status != null || Boolean.TRUE.equals(completionInProgress);
    var state = new WidgetState(
        status == null ? CodeGPTBundle.get("statusBar.widget.tooltip") : "IntraPilot: " + status,
        status == null ? "" : status,
        true);
    state.setIcon(loading ? Icons.StatusBarCompletionInProgress : Icons.DefaultSmall);
    return state;
  }

  @Override
  protected @Nullable ListPopup createPopup(@NotNull DataContext context) {
    return JBPopupFactory.getInstance()
        .createActionGroupPopup(
            CodeGPTBundle.get("project.label"),
            (ActionGroup) ActionManager.getInstance().getAction("codegpt.statusBarPopup"),
            context,
            ActionSelectionAid.SPEEDSEARCH,
            true);
  }

  @Override
  protected @NotNull StatusBarWidget createInstance(@NotNull Project project) {
    return new CodeGPTStatusBarWidget(project);
  }

  @Override
  public @NonNls @NotNull String ID() {
    return ID;
  }

  private void refreshStatus() {
    if (myStatusBar != null) {
      update(() -> myStatusBar.updateWidget(ID));
    }
  }

  private static @Nullable CodeGPTStatusBarWidget findWidget(@NotNull Project project) {
    StatusBar bar = WindowManager.getInstance().getStatusBar(project);
    if (bar != null) {
      StatusBarWidget widget = bar.getWidget(ID);
      if (widget instanceof CodeGPTStatusBarWidget) {
        return (CodeGPTStatusBarWidget) widget;
      }
    }

    return null;
  }
}

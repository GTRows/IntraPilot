// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.toolwindow.chat.ui.textarea;

import ee.carlrobert.codegpt.CodeGPTBundle;
import com.intellij.icons.AllIcons;
import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.DataContext;
import com.intellij.openapi.actionSystem.DefaultActionGroup;
import com.intellij.openapi.actionSystem.Presentation;
import com.intellij.openapi.actionSystem.ex.ComboBoxAction;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.editor.colors.EditorColorsManager;
import com.intellij.openapi.options.ShowSettingsUtil;
import com.intellij.openapi.project.DumbAwareAction;
import com.intellij.openapi.ui.popup.JBPopup;
import com.intellij.openapi.ui.popup.JBPopupListener;
import com.intellij.openapi.ui.popup.LightweightWindowEvent;
import com.intellij.openapi.ui.popup.ListPopup;
import ee.carlrobert.codegpt.Icons;
import ee.carlrobert.codegpt.settings.models.ModelDetailsState;
import ee.carlrobert.codegpt.settings.models.ModelCatalog;
import ee.carlrobert.codegpt.settings.models.ModelSelection;
import ee.carlrobert.codegpt.settings.models.ModelSettings;
import ee.carlrobert.codegpt.settings.models.ModelSettingsConfigurable;
import ee.carlrobert.codegpt.settings.models.SessionModelChoice;
import ee.carlrobert.codegpt.settings.service.FeatureType;
import ee.carlrobert.codegpt.settings.service.ModelChangeNotifier;
import ee.carlrobert.codegpt.settings.service.ModelChangeNotifierAdapter;
import ee.carlrobert.codegpt.settings.service.ServiceType;
import ee.carlrobert.codegpt.toolwindow.ui.CodeGPTModelsListPopupAction;
import ee.carlrobert.codegpt.toolwindow.ui.ModelListPopup;
import java.awt.Color;
import java.util.List;
import java.util.function.Consumer;
import javax.swing.Icon;
import javax.swing.JComponent;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

public class ModelComboBoxAction extends ComboBoxAction {

  private static final Logger LOG = Logger.getInstance(ModelComboBoxAction.class);

  private final Consumer<ServiceType> onModelChange;
  private final List<ServiceType> availableProviders;
  private final boolean showConfigureModels;
  private final FeatureType featureType;
  private final SessionModelChoice tabChoice;

  public ModelComboBoxAction(
      Consumer<ServiceType> onModelChange,
      ServiceType selectedProvider,
      List<ServiceType> availableProviders,
      boolean showConfigureModels,
      FeatureType featureType) {
    this(onModelChange, selectedProvider, availableProviders, showConfigureModels, featureType, null, null);
  }

  public ModelComboBoxAction(
      Consumer<ServiceType> onModelChange,
      ServiceType selectedProvider,
      List<ServiceType> availableProviders,
      boolean showConfigureModels,
      FeatureType featureType,
      @Nullable SessionModelChoice tabChoice,
      @Nullable com.intellij.openapi.Disposable owner) {
    this.onModelChange = onModelChange;
    this.availableProviders = availableProviders;
    this.showConfigureModels = showConfigureModels;
    this.featureType = featureType;
    this.tabChoice = tabChoice;
    setSmallVariant(true);
    updateTemplatePresentation(selectedProvider);

    if (owner == null) return;
    var messageBus = ApplicationManager.getApplication().getMessageBus().connect(owner);
    messageBus.subscribe(
        ModelChangeNotifier.getTopic(),
        new ModelChangeNotifierAdapter() {
          @Override
          public void modelChanged(@NotNull FeatureType changedFeature,
              @NotNull String newModel,
              @NotNull ServiceType serviceType) {
            if (changedFeature == featureType) {
              updateTemplatePresentation(serviceType);
            }
          }
        });
  }

  public JComponent createCustomComponent(@NotNull String place) {
    return createCustomComponent(getTemplatePresentation(), place);
  }

  @NotNull
  @Override
  public JComponent createCustomComponent(
      @NotNull Presentation presentation,
      @NotNull String place) {
    ComboBoxButton button = createComboBoxButton(presentation);
    button.setForeground(
        EditorColorsManager.getInstance().getGlobalScheme().getDefaultForeground());
    button.setBorder(null);
    button.putClientProperty("JButton.backgroundColor", new Color(0, 0, 0, 0));
    button.putClientProperty("proxyai.refreshPresentation",
        (Runnable) () -> updateTemplatePresentation(ServiceType.CUSTOM_OPENAI));
    return button;
  }

  @Override
  protected JBPopup createActionPopup(DefaultActionGroup group, @NotNull DataContext context,
      @Nullable Runnable disposeCallback) {
    ListPopup popup = new ModelListPopup(group, context);
    if (disposeCallback != null) {
      popup.addListener(new JBPopupListener() {
        @Override
        public void onClosed(@NotNull LightweightWindowEvent event) {
          disposeCallback.run();
        }
      });
    }
    popup.setShowSubmenuOnHover(true);
    return popup;
  }



  @Override
  protected @NotNull DefaultActionGroup createPopupActionGroup(JComponent button, @NotNull DataContext context) {
    var actionGroup = new DefaultActionGroup();
    if (tabChoice != null) {
      actionGroup.add(new DumbAwareAction(CodeGPTBundle.get("ui.model.useDefault")) {
        @Override
        public void actionPerformed(@NotNull AnActionEvent event) {
          tabChoice.setSelectionId(null);
          handleModelChange(ServiceType.CUSTOM_OPENAI);
        }
      });
    }
    getAvailableModelsForFeature().forEach(model -> actionGroup.add(createModelAction(
        model.getProvider(), model.getDisplayName(), Icons.DefaultSmall, model.getSelectionId(),
        () -> {
          if (tabChoice == null) {
            getModelSettings().setModel(featureType, model.getSelectionId(), model.getProvider());
          } else {
            tabChoice.setSelectionId(model.getSelectionId());
          }
        })));
    if (showConfigureModels) {
      actionGroup.addSeparator();
      actionGroup.add(new DumbAwareAction("Configure Models", "", AllIcons.General.Settings) {
        @Override public void actionPerformed(@NotNull AnActionEvent event) {
          ShowSettingsUtil.getInstance().showSettingsDialog(event.getProject(),ModelSettingsConfigurable.class);
        }
      });
    }
    return actionGroup;
  }


  @Override
  protected boolean shouldShowDisabledActions() {
    return true;
  }

  private void updateTemplatePresentation(ServiceType serviceType) {
    var selected = currentSelection();
    getTemplatePresentation().setIcon(Icons.DefaultSmall);
    getTemplatePresentation().setText(selected == null ? CodeGPTBundle.get("ui.model.selectModel") : selected.getDisplayName());
  }









  private AnAction createModelAction(
      ServiceType serviceType,
      String label,
      Icon icon,
      String selectionId,
      Runnable onModelChanged) {
    return new DumbAwareAction(label, "", icon) {

      @Override
      public void update(@NotNull AnActionEvent event) {
        event.getPresentation().setEnabled(!isModelSelected(serviceType, selectionId));
      }

      @Override
      public void actionPerformed(@NotNull AnActionEvent e) {
        if (onModelChanged != null) {
          onModelChanged.run();
        }
        handleModelChange(serviceType);
      }

      @Override
      public @NotNull ActionUpdateThread getActionUpdateThread() {
        return ActionUpdateThread.BGT;
      }
    };
  }

  private void handleModelChange(ServiceType serviceType) {
    updateTemplatePresentation(serviceType);
    onModelChange.accept(serviceType);
  }











  private ModelSettings getModelSettings() {
    return ApplicationManager.getApplication().getService(ModelSettings.class);
  }

  private List<ModelSelection> getAvailableModelsForFeature() {
    return tabChoice == null ? getModelSettings().getAvailableModels(featureType)
        : getModelSettings().getApprovedTabModels(featureType);
  }

  private ModelSelection currentSelection() {
    return getModelSettings().getTabModelSelection(
        featureType, tabChoice == null ? null : tabChoice.getSelectionId());
  }

  private boolean isModelSelected(ServiceType serviceType, @Nullable String modelCode) {
    if (tabChoice != null) {
      return modelCode != null && modelCode.equals(tabChoice.getSelectionId());
    }
    var current = currentSelection();
    return current != null && current.getProvider() == serviceType
        && current.getSelectionId().equals(modelCode);
  }
}

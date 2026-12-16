// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.settings;

import com.intellij.openapi.options.Configurable;
import com.intellij.ui.TitledSeparator;
import com.intellij.ui.components.ActionLink;
import com.intellij.ui.components.JBTextField;
import com.intellij.ui.components.JBCheckBox;
import com.intellij.icons.AllIcons;
import ee.carlrobert.codegpt.toolwindow.PromptSound;
import java.util.EnumMap;
import java.awt.GridLayout;
import javax.swing.JButton;
import com.intellij.util.ui.FormBuilder;
import ee.carlrobert.codegpt.CodeGPTBundle;
import ee.carlrobert.codegpt.settings.advanced.AdvancedSettingsConfigurable;
import ee.carlrobert.codegpt.settings.agents.AgentConfigurable;
import ee.carlrobert.codegpt.settings.configuration.ConfigurationConfigurable;
import ee.carlrobert.codegpt.settings.models.ModelSettingsConfigurable;
import ee.carlrobert.codegpt.settings.prompts.PromptsConfigurable;
import ee.carlrobert.codegpt.settings.service.custom.CustomServiceConfigurable;
import ee.carlrobert.codegpt.settings.usage.UsageConfigurable;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JPanel;

public class GeneralSettingsComponent {

  private final JBTextField displayNameField;
  private final JComboBox<GeneralSettingsState.ResponseLanguage> responseLanguage =
      new JComboBox<>(GeneralSettingsState.ResponseLanguage.values());
  private final ActionLink modelServer;
  private final JPanel panel;
  private final JComboBox<String> soundProfile = new JComboBox<>(
      new String[]{"Herdr", CodeGPTBundle.get("settings.sound.classic")});
  private final JBCheckBox desktopAlerts = new JBCheckBox(CodeGPTBundle.get("settings.sound.desktop"));
  private final EnumMap<PromptSound, JBCheckBox> sounds = new EnumMap<>(PromptSound.class);

  public GeneralSettingsComponent(GeneralSettings settings) {
    displayNameField = new JBTextField(settings.getState().getDisplayName(), 20);
    modelServer = SettingsNavigation.link(
        CodeGPTBundle.get("settings.navigation.modelServer"), CustomServiceConfigurable.class);

    var form = FormBuilder.createFormBuilder().setVerticalGap(6);
    form.addComponent(section("settings.home.modelSetup"));
    SettingsNavigation.addPage(form, modelServer, CodeGPTBundle.get("settings.home.modelServerHelp"));
    addPage(form, "settings.models.displayName", "settings.home.modelsHelp", ModelSettingsConfigurable.class);

    form.addVerticalGap(8).addComponent(section("settings.home.workflow"));
    addPage(form, "settings.navigation.agent", "settings.home.agentHelp", AgentConfigurable.class);
    addPage(form, "configurationConfigurable.displayName", "settings.home.chatEditorHelp", ConfigurationConfigurable.class);
    addPage(form, "settings.prompts.displayName", "settings.home.promptsHelp", PromptsConfigurable.class);

    form.addVerticalGap(8).addComponent(section("settings.home.usageAndTroubleshooting"));
    addPage(form, "settings.navigation.usage", "settings.home.usageHelp", UsageConfigurable.class);
    addPage(form, "settings.advancedSettings.displayName", "settings.home.advancedHelp", AdvancedSettingsConfigurable.class);

    soundProfile.setSelectedIndex(settings.getState().isClassicSounds() ? 1 : 0);
    desktopAlerts.setSelected(settings.getState().isDesktopAlerts());
    var soundPanel = new JPanel(new GridLayout(0, 2, 8, 2));
    for (var sound : PromptSound.values()) {
      String label = switch (sound) {
        case COMPLETE -> CodeGPTBundle.get("settings.sound.complete");
        case QUESTION -> CodeGPTBundle.get("settings.sound.question");
        case APPROVAL -> CodeGPTBundle.get("settings.sound.approval");
        case FAILURE -> CodeGPTBundle.get("settings.sound.failure");
      };
      var box = new JBCheckBox(label, sound.enabled(settings.getState()));
      sounds.put(sound, box);
      var play = new JButton(AllIcons.Actions.Execute);
      play.setToolTipText(CodeGPTBundle.get("settings.sound.preview", label));
      play.getAccessibleContext().setAccessibleName(play.getToolTipText());
      play.addActionListener(event -> sound.preview(soundProfile.getSelectedIndex() == 1));
      var row = new JPanel(new java.awt.BorderLayout());
      row.add(box, java.awt.BorderLayout.CENTER);
      row.add(play, java.awt.BorderLayout.LINE_END);
      soundPanel.add(row);
    }
    form.addVerticalGap(8).addComponent(section("settings.sound.title"))
        .addLabeledComponent(CodeGPTBundle.get("settings.sound.profile"), soundProfile)
        .addComponent(soundPanel).addComponent(desktopAlerts);
    panel = form.addVerticalGap(8)
        .addComponent(section("settings.home.personalization"))
        .addLabeledComponent(CodeGPTBundle.get("settingsConfigurable.displayName.label"), displayNameField)
        .addTooltip(CodeGPTBundle.get("settings.home.displayNameHelp"))
        .addLabeledComponent(CodeGPTBundle.get("ui.settings.responseLanguage"), responseLanguage)
        .addComponentFillVertically(new JPanel(), 0)
        .getPanel();
  }

  private static TitledSeparator section(String titleKey) {
    return new TitledSeparator(CodeGPTBundle.get(titleKey));
  }

  private static void addPage(
      FormBuilder form, String titleKey, String descriptionKey,
      Class<? extends Configurable> page) {
    SettingsNavigation.addPage(form, CodeGPTBundle.get(titleKey), CodeGPTBundle.get(descriptionKey), page);
  }

  boolean soundsModified(GeneralSettingsState state) {
    return (soundProfile.getSelectedIndex() == 1) != state.isClassicSounds()
        || desktopAlerts.isSelected() != state.isDesktopAlerts()
        || sounds.entrySet().stream().anyMatch(entry -> entry.getValue().isSelected() != entry.getKey().enabled(state));
  }

  void resetSounds(GeneralSettingsState state) {
    soundProfile.setSelectedIndex(state.isClassicSounds() ? 1 : 0);
    desktopAlerts.setSelected(state.isDesktopAlerts());
    sounds.forEach((sound, box) -> box.setSelected(sound.enabled(state)));
  }

  void applySounds(GeneralSettingsState state) {
    state.setClassicSounds(soundProfile.getSelectedIndex() == 1);
    state.setDesktopAlerts(desktopAlerts.isSelected());
    state.setCompletionSound(sounds.get(PromptSound.COMPLETE).isSelected());
    state.setQuestionSound(sounds.get(PromptSound.QUESTION).isSelected());
    state.setApprovalSound(sounds.get(PromptSound.APPROVAL).isSelected());
    state.setFailureSound(sounds.get(PromptSound.FAILURE).isSelected());
  }

  public JPanel getPanel() {
    return panel;
  }

  public JComponent getPreferredFocusedComponent() {
    return modelServer;
  }

  public String getDisplayName() {
    return displayNameField.getText();
  }

  public GeneralSettingsState.ResponseLanguage getResponseLanguage() {
    return (GeneralSettingsState.ResponseLanguage) responseLanguage.getSelectedItem();
  }

  public void setResponseLanguage(GeneralSettingsState.ResponseLanguage language) {
    responseLanguage.setSelectedItem(language);
  }

  public void setDisplayName(String displayName) {
    displayNameField.setText(displayName);
  }
}

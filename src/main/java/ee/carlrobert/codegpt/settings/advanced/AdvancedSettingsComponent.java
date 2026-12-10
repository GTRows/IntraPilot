// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.settings.advanced;

import com.intellij.ui.PortField;
import com.intellij.ui.TitledSeparator;
import com.intellij.util.ui.FormBuilder;
import com.intellij.util.ui.JBUI;
import ee.carlrobert.codegpt.CodeGPTBundle;
import javax.swing.JPanel;

public class AdvancedSettingsComponent {

  private final JPanel mainPanel;
  private final PortField connectionTimeoutField;
  private final PortField readTimeoutField;

  public AdvancedSettingsComponent(AdvancedSettingsState advancedSettings) {
    connectionTimeoutField = new PortField(advancedSettings.getConnectTimeout());
    readTimeoutField = new PortField(advancedSettings.getReadTimeout());

    mainPanel = FormBuilder.createFormBuilder()
        .addComponent(new TitledSeparator(
            CodeGPTBundle.get("advancedSettingsConfigurable.connectionSettings.title")))
        .addComponent(createConnectionSettingsForm())
        .addComponentFillVertically(new JPanel(), 0)
        .getPanel();
  }

  private JPanel createConnectionSettingsForm() {
    var panel = FormBuilder.createFormBuilder()
        .addLabeledComponent(
            CodeGPTBundle.get(
                "advancedSettingsConfigurable.connectionSettings.connectionTimeout.label"),
            connectionTimeoutField)
        .addLabeledComponent(
            CodeGPTBundle.get("advancedSettingsConfigurable.connectionSettings.readTimeout.label"),
            readTimeoutField)
        .getPanel();
    panel.setBorder(JBUI.Borders.emptyLeft(16));
    return panel;
  }

  public JPanel getPanel() {
    return mainPanel;
  }

  public AdvancedSettingsState getCurrentFormState() {
    var state = new AdvancedSettingsState();
    state.setConnectTimeout(connectionTimeoutField.getNumber());
    state.setReadTimeout(readTimeoutField.getNumber());
    return state;
  }

  public void resetForm() {
    var advancedSettings = AdvancedSettings.getCurrentState();
    connectionTimeoutField.setNumber(advancedSettings.getConnectTimeout());
    readTimeoutField.setNumber(advancedSettings.getReadTimeout());
  }
}

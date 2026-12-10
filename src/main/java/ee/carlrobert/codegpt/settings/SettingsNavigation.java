package ee.carlrobert.codegpt.settings;

import com.intellij.ide.DataManager;
import com.intellij.openapi.options.Configurable;
import com.intellij.openapi.options.ex.Settings;
import com.intellij.ui.components.ActionLink;
import com.intellij.ui.components.JBLabel;
import com.intellij.util.ui.FormBuilder;
import com.intellij.util.ui.UIUtil;
import java.awt.event.ActionListener;

public final class SettingsNavigation {

  private SettingsNavigation() {}

  public static ActionLink link(String title, Class<? extends Configurable> page) {
    return new ActionLink(title, (ActionListener) event -> {
      var source = (ActionLink) event.getSource();
      var context = DataManager.getInstance().getDataContext(source);
      var settings = Settings.KEY.getData(context);
      if (settings != null) {
        var destination = settings.find(page);
        if (destination != null) {
          settings.select(destination);
        }
      }
    });
  }

  public static FormBuilder addPage(
      FormBuilder form, String title, String description, Class<? extends Configurable> page) {
    return addPage(form, link(title, page), description);
  }

  public static FormBuilder addPage(FormBuilder form, ActionLink link, String description) {
    var help = new JBLabel(description);
    help.setForeground(UIUtil.getContextHelpForeground());
    return form.addLabeledComponent(link, help);
  }
}

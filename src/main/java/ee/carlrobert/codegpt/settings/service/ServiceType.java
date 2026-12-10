// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.settings.service;

import ee.carlrobert.codegpt.CodeGPTBundle;
import java.util.HashMap;
import java.util.Map;

public enum ServiceType {
  CUSTOM_OPENAI("CUSTOM_OPENAI", "service.custom.openai.title", "custom.openai.chat.completion");

  private final String code;
  private final String label;
  private final String completionCode;

  ServiceType(String code, String messageKey, String completionCode) {
    this.code = code;
    this.label = CodeGPTBundle.get(messageKey);
    this.completionCode = completionCode;
  }

  public String getCode() {
    return code;
  }

  public String getLabel() {
    return label;
  }

  public String getCompletionCode() {
    return completionCode;
  }

  @Override
  public String toString() {
    return label;
  }
}

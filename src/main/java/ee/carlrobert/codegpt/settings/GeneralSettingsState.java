// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.settings;

import ee.carlrobert.codegpt.CodeGPTBundle;
import ee.carlrobert.codegpt.settings.service.ServiceType;
import org.jetbrains.annotations.PropertyKey;

public class GeneralSettingsState {

  public static final int MIN_CHAT_FONT_SIZE_OFFSET = -4;
  public static final int MAX_CHAT_FONT_SIZE_OFFSET = 8;

  private String displayName = "";
  private String avatarBase64 = "";
  private ServiceType selectedService = null;
  private int chatFontSizeOffset;
  private ResponseLanguage responseLanguage = ResponseLanguage.ENGLISH;

  private boolean desktopAlerts;
  private boolean classicSounds;

  public boolean isClassicSounds() {
    return classicSounds;
  }

  public void setClassicSounds(boolean classicSounds) {
    this.classicSounds = classicSounds;
  }

  public boolean isDesktopAlerts() {
    return desktopAlerts;
  }

  public void setDesktopAlerts(boolean enabled) {
    desktopAlerts = enabled;
  }

  private boolean completionSound = true;

  public boolean isCompletionSound() {
    return completionSound;
  }

  public void setCompletionSound(boolean enabled) {
    completionSound = enabled;
  }

  private boolean questionSound = true;

  public boolean isQuestionSound() {
    return questionSound;
  }

  public void setQuestionSound(boolean enabled) {
    questionSound = enabled;
  }

  private boolean approvalSound = true;

  public boolean isApprovalSound() {
    return approvalSound;
  }

  public void setApprovalSound(boolean enabled) {
    approvalSound = enabled;
  }

  private boolean failureSound = true;

  public boolean isFailureSound() {
    return failureSound;
  }

  public void setFailureSound(boolean enabled) {
    failureSound = enabled;
  }

  public enum ResponseLanguage {
    ENGLISH("ui.settings.english", "Reply in English"),
    TURKISH("ui.settings.turkish", "Reply in Turkish"),
    MATCH_PROMPT("ui.settings.matchPrompt", "Reply in the language of the latest user request");

    private final @PropertyKey(resourceBundle = "messages.codegpt") String labelKey;
    private final String instruction;

    ResponseLanguage(@PropertyKey(resourceBundle = "messages.codegpt") String labelKey, String instruction) {
      this.labelKey = labelKey;
      this.instruction = instruction;
    }

    public String instruction() {
      return instruction + " unless the user explicitly asks for another language. Preserve code identifiers verbatim.";
    }

    @Override
    public String toString() {
      return CodeGPTBundle.get(labelKey);
    }
  }

  public ResponseLanguage getResponseLanguage() {
    return responseLanguage;
  }

  public void setResponseLanguage(ResponseLanguage language) {
    responseLanguage = language == null ? ResponseLanguage.ENGLISH : language;
  }

  public String getDisplayName() {
    if (displayName == null || displayName.isEmpty()) {
      var systemUserName = System.getProperty("user.name");
      if (systemUserName == null || systemUserName.isEmpty()) {
        return "User";
      }
      return systemUserName;
    }
    return displayName;
  }

  public void setDisplayName(String displayName) {
    this.displayName = displayName;
  }

  public String getAvatarBase64() {
    return avatarBase64;
  }

  public void setAvatarBase64(String avatarBase64) {
    this.avatarBase64 = avatarBase64;
  }

  public ServiceType getSelectedService() {
    return selectedService;
  }

  public void setSelectedService(ServiceType selectedService) {
    this.selectedService = selectedService;
  }

  public int getChatFontSizeOffset() {
    return chatFontSizeOffset;
  }

  public void setChatFontSizeOffset(int offset) {
    chatFontSizeOffset = Math.clamp(offset, MIN_CHAT_FONT_SIZE_OFFSET, MAX_CHAT_FONT_SIZE_OFFSET);
  }
}

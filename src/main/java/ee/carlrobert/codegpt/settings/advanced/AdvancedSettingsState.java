// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.settings.advanced;

import java.util.Objects;

public class AdvancedSettingsState {

  private int connectTimeout = 120;
  private int readTimeout = 600;

  public int getConnectTimeout() {
    return connectTimeout;
  }

  public void setConnectTimeout(int connectTimeout) {
    this.connectTimeout = connectTimeout;
  }

  public int getReadTimeout() {
    return readTimeout;
  }

  public void setReadTimeout(int readTimeout) {
    this.readTimeout = readTimeout;
  }

  @Override
  public boolean equals(Object o) {
    if (this == o) {
      return true;
    }
    if (!(o instanceof AdvancedSettingsState that)) {
      return false;
    }
    return getConnectTimeout() == that.getConnectTimeout()
        && getReadTimeout() == that.getReadTimeout();
  }

  @Override
  public int hashCode() {
    return Objects.hash(getConnectTimeout(), getReadTimeout());
  }
}

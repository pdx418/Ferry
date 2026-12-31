// Exercise the real runner without starting the app, showing UI or changing
// Windows preferences. Link flutter_windows.dll.lib, DWM, User32 and Advapi32.
#include "../../windows/runner/win32_window.h"

#include <dwmapi.h>

#include <cstdio>

// Caption/text colors are set-only. Observe the exact calls from the real
// runner and forward them to DWM; don't pretend a getter verified the pixels.
namespace {
COLORREF recorded_caption, recorded_text;
HWND target;

HRESULT RecordAttribute(HWND hwnd, DWORD attribute, LPCVOID value, DWORD size) {
  const HRESULT hr = DwmSetWindowAttribute(hwnd, attribute, value, size);
  if (hwnd == target && size == sizeof(COLORREF) && SUCCEEDED(hr)) {
    if (attribute == DWMWA_CAPTION_COLOR) recorded_caption = *static_cast<const COLORREF*>(value);
    if (attribute == DWMWA_TEXT_COLOR) recorded_text = *static_cast<const COLORREF*>(value);
  }
  return hr;
}
}  // namespace

#define DwmSetWindowAttribute RecordAttribute
#include "../../windows/runner/win32_window.cpp"
#undef DwmSetWindowAttribute

class TestWindow : public Win32Window {
 public:
  using Win32Window::SetCaptionTheme;
};

int main() {
  TestWindow window;
  if (!window.Create(L"Ferry caption test", {0, 0}, {320, 200})) return 1;
  HWND handle = window.GetHandle();
  if (IsWindowVisible(handle)) return 2;

  HIGHCONTRASTW contrast{};
  contrast.cbSize = sizeof(contrast);
  if (!SystemParametersInfoW(SPI_GETHIGHCONTRAST, sizeof(contrast),
                             &contrast, 0)) return 3;
  const bool system_colors = (contrast.dwFlags & HCF_HIGHCONTRASTON) != 0;
  target = handle;
  for (bool dark : {false, true, false, true, false}) {
    for (int pass = 0; pass < 2; ++pass) {
      recorded_caption = recorded_text = 0;
      if (pass) {
        SendMessage(handle, WM_THEMECHANGED, 0, 0);
      } else {
        window.SetCaptionTheme(dark);
      }
      std::printf("dark=%d refresh=%d caption=%08lx ink=%08lx\n",
                  dark, pass, recorded_caption, recorded_text);
      const COLORREF expected_bg = system_colors ? DWMWA_COLOR_DEFAULT
          : (dark ? RGB(17, 23, 21) : RGB(242, 245, 243));
      const COLORREF expected_fg = system_colors ? DWMWA_COLOR_DEFAULT
          : (dark ? RGB(237, 244, 240) : RGB(19, 40, 32));
      if (recorded_caption != expected_bg || recorded_text != expected_fg) return 5;
    }
  }
  if (IsWindowVisible(handle)) return 6;
  window.Destroy();
  return 0;
}

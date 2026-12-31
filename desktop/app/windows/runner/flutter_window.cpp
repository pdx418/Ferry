// Modified by Ferry Contributors from LocalSend 1.18.2 (Apache-2.0).
#include "flutter_window.h"

#include <optional>

#include "flutter/generated_plugin_registrant.h"

FlutterWindow::FlutterWindow(const flutter::DartProject& project)
    : project_(project) {}

FlutterWindow::~FlutterWindow() {}

bool FlutterWindow::OnCreate() {
  if (!Win32Window::OnCreate()) {
    return false;
  }

  RECT frame = GetClientArea();

  // The size here must match the window dimensions to avoid unnecessary surface
  // creation / destruction in the startup path.
  flutter_controller_ = std::make_unique<flutter::FlutterViewController>(
      frame.right - frame.left, frame.bottom - frame.top, project_);
  // Ensure that basic setup of the controller was successful.
  if (!flutter_controller_->engine() || !flutter_controller_->view()) {
    return false;
  }
  RegisterPlugins(flutter_controller_->engine());
  SetChildContent(flutter_controller_->view()->GetNativeWindow());

  using Value = flutter::EncodableValue;
  appearance_ = std::make_unique<flutter::MethodChannel<Value>>(
      flutter_controller_->engine()->messenger(), "ferry/windowAppearance",
      &flutter::StandardMethodCodec::GetInstance());
  appearance_->SetMethodCallHandler(
      [this](const flutter::MethodCall<Value>& call,
             std::unique_ptr<flutter::MethodResult<Value>> result) {
        if (call.method_name() != "setDark") {
          result->NotImplemented();
          return;
        }
        const auto* dark = std::get_if<bool>(call.arguments());
        if (!dark) {
          result->Error("invalid", "Expected a boolean");
          return;
        }
        SetCaptionTheme(*dark);
        result->Success();
      });

  quick_send_ = std::make_unique<flutter::MethodChannel<Value>>(
      flutter_controller_->engine()->messenger(), "ferry/quick_send",
      &flutter::StandardMethodCodec::GetInstance());
  quick_send_->SetMethodCallHandler(
      [this](const flutter::MethodCall<Value>& call,
             std::unique_ptr<flutter::MethodResult<Value>> result) {
        if (call.method_name() != "bind") {
          result->NotImplemented();
          return;
        }
        const auto* key = std::get_if<int32_t>(call.arguments());
        if (!key || (*key != 0 && (*key < 'A' || *key > 'Z'))) {
          result->Error("invalid", "Invalid key");
          return;
        }
        if (*key != hotkey_key_) {
          // Acquire the replacement first so a conflict leaves the old binding active.
          const int next = (hotkey_id_ == 0x4631) ? 0x4632 : 0x4631;
          if (*key && !RegisterHotKey(GetHandle(), next,
                                      MOD_CONTROL | MOD_ALT | MOD_NOREPEAT,
                                      static_cast<UINT>(*key))) {
            result->Error("unavailable", "Shortcut unavailable");
            return;
          }
          if (hotkey_id_) UnregisterHotKey(GetHandle(), hotkey_id_);
          hotkey_id_ = *key ? next : 0;
          hotkey_key_ = *key;
        }
        result->Success();
      });
  return true;
}

void FlutterWindow::OnDestroy() {
  if (hotkey_id_) UnregisterHotKey(GetHandle(), hotkey_id_);
  hotkey_id_ = 0;
  hotkey_key_ = 0;
  if (appearance_) appearance_->SetMethodCallHandler(nullptr);
  appearance_.reset();
  if (quick_send_) quick_send_->SetMethodCallHandler(nullptr);
  quick_send_.reset();
  if (flutter_controller_) {
    flutter_controller_ = nullptr;
  }

  Win32Window::OnDestroy();
}

LRESULT
FlutterWindow::MessageHandler(HWND hwnd, UINT const message,
                              WPARAM const wparam,
                              LPARAM const lparam) noexcept {
  if (message == WM_HOTKEY && hotkey_id_ &&
      wparam == static_cast<WPARAM>(hotkey_id_) && quick_send_) {
    ShowWindow(hwnd, IsIconic(hwnd) ? SW_RESTORE : SW_SHOW);
    SetForegroundWindow(hwnd);
    quick_send_->InvokeMethod("preview", nullptr);
    return 0;
  }

  // Give Flutter, including plugins, an opportunity to handle window messages.
  if (flutter_controller_) {
    std::optional<LRESULT> result =
        flutter_controller_->HandleTopLevelWindowProc(hwnd, message, wparam,
                                                      lparam);
    if (result) {
      return *result;
    }
  }

  switch (message) {
    case WM_FONTCHANGE:
      flutter_controller_->engine()->ReloadSystemFonts();
      break;
  }

  return Win32Window::MessageHandler(hwnd, message, wparam, lparam);
}

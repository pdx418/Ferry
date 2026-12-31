// Modified by Ferry Contributors from LocalSend 1.18.2 (Apache-2.0).
pub mod api;
#[cfg(target_os = "windows")]
mod ferry_remote;
mod frb_generated;
mod util;
pub mod bt;

/// 桌面端把 tracing 日志写进文件的 layer。
///
/// Android 走 logcat，用不上这个，所以只在非 Android 编译。
#[cfg(not(target_os = "android"))]
pub mod log_file;

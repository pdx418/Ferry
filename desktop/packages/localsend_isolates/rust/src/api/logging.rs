// Modified by Ferry Contributors from LocalSend 1.18.2 (Apache-2.0).
use anyhow::Result;

pub fn enable_debug_logging() -> Result<()> {
    #[cfg(target_os = "android")]
    {
        use tracing_subscriber::layer::SubscriberExt;
        use tracing_subscriber::util::SubscriberInitExt;

        // Android discards native stdout/stderr, so route tracing to logcat.
        tracing_subscriber::registry()
            .with(tracing_subscriber::filter::LevelFilter::DEBUG)
            .with(tracing_android::layer("localsend_rust")?)
            .try_init()
            .map_err(|e| anyhow::anyhow!(e.to_string()))?;
    }

    #[cfg(not(target_os = "android"))]
    {
        use tracing_subscriber::layer::SubscriberExt;
        use tracing_subscriber::util::SubscriberInitExt;

        // 桌面端（Windows / Linux / macOS）：
        //
        // * 各平台的官方 CI 产物都是 GUI 程序，没有控制台，`tracing` 默认
        //   写 stdout 等于直接丢弃，出问题完全没法查。
        // * 所以这里除了保留 stderr（`flutter run` 时还看得见），
        //   再挂一个写文件的 layer，落到 `<程序目录>/log/ferry-rust-*.log`。
        //
        // 目录/文件名的规则和 Dart 侧的 `log_sink_io.dart` 保持一致：
        // 单文件 2 MB 轮转，留最近 5 个。
        let file_layer = match crate::log_file::FileLogLayer::new("rust") {
            Ok(Some(layer)) => Some(layer),
            // 拿不到可写目录：只往 stderr 写，不影响程序运行。
            Ok(None) => None,
            Err(e) => {
                eprintln!("无法创建日志文件，只输出到 stderr：{e}");
                None
            }
        };

        let registry = tracing_subscriber::registry()
            .with(tracing_subscriber::filter::LevelFilter::DEBUG)
            .with(tracing_subscriber::fmt::layer().with_writer(std::io::stderr));

        match file_layer {
            Some(layer) => registry.with(layer).try_init(),
            None => registry.try_init(),
        }
        .map_err(|e| anyhow::anyhow!(e.to_string()))?;
    }

    Ok(())
}

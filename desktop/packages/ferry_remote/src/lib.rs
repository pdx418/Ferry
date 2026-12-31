//! Ferry's native remote-transfer engine shared by Kotlin and Flutter.
mod bridge;
pub use bridge::{call, free};
mod crypto;
mod deploy;
#[cfg(test)]
mod e2e;
mod emqx;
mod engine;
#[cfg(test)]
mod file_tests;
mod files;
mod model;
mod rtc;
#[cfg(test)]
mod rtc_tests;
mod signal;
mod vault;

const USER_AGENT: &str = concat!("Ferry/", env!("CARGO_PKG_VERSION"));
type Result<T> = std::result::Result<T, String>;

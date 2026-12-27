//! Ferry 蓝牙通道。通过 Windows RFCOMM 与安卓端交换帧。

pub mod model;
pub mod protocol;

pub mod source;

#[cfg(target_os = "windows")]
pub mod engine;

#[cfg(target_os = "windows")]
pub mod send;

#[cfg(target_os = "windows")]
pub mod spp;

#[cfg(target_os = "windows")]
pub mod win_socket;

#[cfg(all(test, target_os = "windows"))]
mod diagnose;

#[cfg(all(test, target_os = "windows"))]
mod diagnose_hold;

#[cfg(all(test, target_os = "windows"))]
mod diagnose_recv;

#[cfg(all(test, target_os = "windows"))]
mod diagnose_recv_long;

#[cfg(all(test, target_os = "windows"))]
mod diagnose_send;

#[cfg(test)]
mod tests {
    /// 蓝牙模块只在 Windows 上有实质实现。
    /// 其他平台的编译要能过（它是同一份 core 的一部分），只是功能不可用。
    #[test]
    fn protocol_is_available_on_every_platform() {
        // protocol / model 都是纯字节运算，不依赖平台
        let f = crate::bt::protocol::encode_frame_text(
            crate::bt::protocol::frame_type::HELLO,
            "test",
        );
        assert!(f.is_ok());
    }
}

//! Explicit, version-independent entry points for the desktop remote subsystem.
use std::ffi::c_char;

/// # Safety
/// The request must remain a valid NUL-terminated UTF-8 string until the call returns.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ferry_remote_call(request: *const c_char) -> *mut c_char {
    unsafe { ferry_remote::call(request) }
}

/// # Safety
/// Only pass null or a live pointer returned by ferry_remote_call, exactly once.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ferry_remote_free(response: *mut c_char) {
    unsafe { ferry_remote::free(response) }
}

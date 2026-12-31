//! The Android JNI and Windows C entry points share one runtime and one state owner per process.
//! No request contents (including API tokens, user paths and pairing codes) are logged.
use super::{
    crypto::{sha, Key},
    deploy,
    engine::{Command, Profiles},
    model::{field, label},
    signal::Endpoint,
    Result,
};
use serde_json::{json, Value};
use std::{
    ffi::{c_char, CStr, CString},
    path::PathBuf,
    sync::OnceLock,
};
use tokio::{
    runtime::{Builder, Runtime},
    sync::{mpsc, oneshot, Mutex},
};
use zeroize::{Zeroize, Zeroizing};

struct Running {
    root: PathBuf,
    key_tag: [u8; 32],
    tx: mpsc::Sender<Command>,
}
static RUNTIME: OnceLock<Runtime> = OnceLock::new();
static SERVICE: Mutex<Option<Running>> = Mutex::const_new(None);

pub(crate) async fn request(tx: &mpsc::Sender<Command>, request: Value) -> Result<Value> {
    let (reply, rx) = oneshot::channel();
    tx.send(Command { request, reply })
        .await
        .map_err(|_| "远程服务已停止")?;
    rx.await.map_err(|_| "远程服务已停止")?
}
async fn dispatch(mut v: Value) -> Result<Value> {
    let op = field(&v, "op").to_owned();
    match op.as_str() {
        "tokenUrl" => {
            return Ok(json!(if v["mode"] == "workers" {
                deploy::workers_token_url()
            } else {
                deploy::token_url()
            }))
        }
        "accounts" | "zones" => {
            let token = Zeroizing::new(match v["token"].take() {
                Value::String(s) => s,
                _ => String::new(),
            });
            if token.trim().is_empty() {
                return Err("请先提供 Cloudflare 部署 Token".into());
            }
            let cloud = deploy::Cloud::new(token.trim())?;
            drop(token);
            return cloud.choices(op == "accounts").await;
        }
        "init" => {
            let master = Zeroizing::new(match v["master"].take() {
                Value::String(s) => s,
                _ => String::new(),
            });
            let key = Key::parse(&master)?;
            let key_tag = sha(key.0);
            let root = PathBuf::from(field(&v, "root"));
            let name = label(field(&v, "name"));
            if name.is_empty() {
                return Err("请先设置设备名称".into());
            }
            let fingerprint = field(&v, "fingerprint")
                .chars()
                .take(256)
                .collect::<String>();
            let mut guard = SERVICE.lock().await;
            if let Some(live) = guard.as_ref().filter(|l| !l.tx.is_closed()) {
                if live.root != root || live.key_tag != key_tag {
                    return Err("已存在另一个远程配置，不能覆盖".into());
                }
                return request(&live.tx, json!({"op":"state"})).await;
            }
            let engine = Profiles::open(&root, key, name, fingerprint, Endpoint::default())?;
            let tx = engine.spawn();
            let result = request(&tx, json!({"op":"state"})).await?;
            *guard = Some(Running { root, key_tag, tx });
            return Ok(result);
        }
        "shutdown" => {
            let mut guard = SERVICE.lock().await;
            if let Some(live) = guard.take() {
                return request(&live.tx, v).await;
            }
            return Ok(Value::Null);
        }
        _ => {}
    }
    let tx = SERVICE
        .lock()
        .await
        .as_ref()
        .map(|l| l.tx.clone())
        .ok_or("远程引擎尚未初始化")?;
    request(&tx, v).await
}
fn run(bytes: &[u8]) -> Result<Value> {
    if bytes.len() > 16 * 1024 * 1024 {
        return Err("请求过大，请拆分操作".into());
    }
    let value: Value = serde_json::from_slice(bytes).map_err(|_| "远程请求格式不正确")?;
    if RUNTIME.get().is_none() {
        let rt = Builder::new_multi_thread()
            .worker_threads(3)
            .max_blocking_threads(6)
            .thread_name("ferry-remote")
            .enable_all()
            .build()
            .map_err(|_| "无法启动远程服务")?;
        let _ = RUNTIME.set(rt);
    }
    RUNTIME
        .get()
        .ok_or("远程服务不可用")?
        .block_on(dispatch(value))
}
fn reply(bytes: &[u8]) -> Vec<u8> {
    let response =
        std::panic::catch_unwind(|| run(bytes)).unwrap_or_else(|_| Err("远程操作异常中止".into()));
    let v = match response {
        Ok(data) => json!({"ok":true,"data":data}),
        Err(error) => json!({"ok":false,"error":error}),
    };
    v.to_string().into_bytes()
}
/// # Safety
/// Caller supplies a readable, NUL-terminated UTF-8 JSON string for the duration of this call.
pub unsafe fn call(input: *const c_char) -> *mut c_char {
    let bytes = if input.is_null() {
        &[][..]
    } else {
        unsafe { CStr::from_ptr(input).to_bytes() }
    };
    CString::new(reply(bytes))
        .map(CString::into_raw)
        .unwrap_or(std::ptr::null_mut())
}
/// # Safety
/// Must receive a pointer returned by call exactly once, or a null pointer.
pub unsafe fn free(value: *mut c_char) {
    if !value.is_null() {
        unsafe { CString::from_raw(value) }
            .into_bytes_with_nul()
            .zeroize()
    }
}

#[cfg(target_os = "android")]
#[no_mangle]
pub extern "system" fn Java_com_lsdlite_remote_FerryNative_call<'a>(
    mut env: jni::EnvUnowned<'a>,
    _class: jni::objects::JClass<'a>,
    input: jni::objects::JByteArray<'a>,
) -> jni::objects::JByteArray<'a> {
    env.with_env(|env| -> jni::errors::Result<_> {
        let bytes = Zeroizing::new(env.convert_byte_array(&input)?);
        let result = Zeroizing::new(reply(&bytes));
        env.byte_array_from_slice(&result)
    })
    .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
}

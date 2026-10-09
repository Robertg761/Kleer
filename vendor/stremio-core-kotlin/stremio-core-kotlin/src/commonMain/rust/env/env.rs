use std::{
    collections::HashMap,
    os::raw::{c_char, c_int},
    sync::{LockResult, RwLock, RwLockReadGuard},
};

use chrono::{DateTime, Utc};
use futures::Future;
use http::request::Request;
use jni::{
    objects::{GlobalRef, JObject},
    JNIEnv,
};
use once_cell::sync::Lazy;
use serde::{Deserialize, Serialize};
use strum::IntoEnumIterator;

use stremio_core::{
    models::{ctx::Ctx, streaming_server::StreamingServer},
    runtime::{Env, EnvError, EnvFuture, EnvFutureExt, TryEnvFuture},
};

use crate::{
    env::{fetch, KotlinClassName, Storage},
};

const INSTALLATION_ID_STORAGE_KEY: &str = "installation_id";
#[cfg(debug_assertions)]
pub(crate) const ENV_LOG_TAG: &str = "AndroidEnv";

pub(crate) const PANIC_LOG_TAG: &str = "core_panic";
pub(crate) const LOG_TAG: &str = "tracing_subscriber";

// Kleer owns one core session. Executors are recreated per session so close can
// cancel and join all in-flight core work before releasing the JNI storage refs.
static CONCURRENT_RUNTIME: Lazy<RwLock<Option<tokio::runtime::Runtime>>> = Lazy::new(Default::default);
static SEQUENTIAL_RUNTIME: Lazy<RwLock<Option<tokio::runtime::Runtime>>> = Lazy::new(Default::default);
static KOTLIN_CLASSES: Lazy<RwLock<HashMap<KotlinClassName, GlobalRef>>> =
    Lazy::new(Default::default);
static STORAGE: Lazy<RwLock<Option<Storage>>> = Lazy::new(Default::default);
static INSTALLATION_ID: Lazy<RwLock<Option<String>>> = Lazy::new(Default::default);

#[derive(Debug, Clone, Copy)]
#[repr(u8)]
pub enum AndroidLogPriority {
    /// ANDROID_LOG_UNKNOWN = 0,
    Unknown = 0,
    /// ANDROID_LOG_DEFAULT,
    Default = 1,
    /// ANDROID_LOG_VERBOSE,
    Verbose = 2,
    /// ANDROID_LOG_DEBUG,
    Debug = 3,
    /// ANDROID_LOG_INFO,
    Info = 4,
    /// ANDROID_LOG_WARN,
    Warn = 5,
    /// ANDROID_LOG_ERROR,
    Error = 6,
    /// ANDROID_LOG_FATAL,
    Fatal = 7,
    /// ANDROID_LOG_SILENT
    Silent = 8,
}

impl AndroidLogPriority {
    #[inline]
    pub fn as_i32(&self) -> i32 {
        i32::from(*self as u8)
    }
}
#[cfg(not(test))]
#[cfg_attr(target_os = "android", link(name = "log"))]
extern "C" {
    pub(crate) fn __android_log_write(
        prio: c_int,
        tag: *const c_char,
        text: *const c_char,
    ) -> c_int;
}

#[cfg(test)]
unsafe fn __android_log_write(_: c_int, _: *const c_char, _: *const c_char) -> c_int { 1 }

/// # Returns
/// `Ok(())` - if message was written to the log
/// `Err(-xx)` - `-EPERM`` if it was not
pub(crate) fn android_log_write(
    priority: AndroidLogPriority,
    tag: &str,
    message: &str,
) -> Result<(), i32> {
    use std::ffi::CString;
    let tag = CString::new(tag).unwrap();
    let message = CString::new(message).unwrap();

    // Returns
    // 1 if the message was written to the log, or -EPERM if it was not; see __android_log_is_loggable().
    let ret =
        unsafe { __android_log_write(priority.as_i32() as c_int, tag.as_ptr(), message.as_ptr()) };

    if ret == 1 {
        Ok(())
    } else {
        Err(ret)
    }
}

pub enum AndroidEnv {}

impl AndroidEnv {
    pub fn start_executors() {
        for (slot, workers, name) in [
            (&*CONCURRENT_RUNTIME, 4, "kleer-core-concurrent"),
            (&*SEQUENTIAL_RUNTIME, 1, "kleer-core-sequential"),
        ] {
            *slot.write().expect("executor write failed") = Some(
                tokio::runtime::Builder::new_multi_thread().worker_threads(workers)
                    .thread_name(name).enable_all().build().expect("executor create failed")
            );
        }
    }
    pub fn stop_executors() {
        Self::stop_workers();
        Self::clear_session();
    }
    pub fn stop_workers() {
        let concurrent = CONCURRENT_RUNTIME.write().expect("executor write failed").take();
        let sequential = SEQUENTIAL_RUNTIME.write().expect("executor write failed").take();
        // Drop outside the slot locks. Tokio joins its threads and cancels tasks.
        drop(concurrent);
        drop(sequential);
        // No executor can register a follow-on request after these final clears.
        super::raw_streams::clear();
        super::runtime_errors::clear();
    }
    pub fn clear_session() {
        *STORAGE.write().expect("storage write failed") = None;
        KOTLIN_CLASSES.write().expect("classes write failed").clear();
        *INSTALLATION_ID.write().expect("installation write failed") = None;
    }
    pub fn init(env: &JNIEnv, storage: JObject) -> TryEnvFuture<()> {
        *KOTLIN_CLASSES.write().expect("KOTLIN_CLASSES write failed") =
            load_kotlin_classes(env).expect("kotlin classes load failed");
        *STORAGE.write().expect("STORAGE write failed") =
            Some(Storage::new(env, storage).expect("Create Storage failed"));

        async {
            Self::migrate_storage_schema().await?;

            let installation_id = get_installation_id().await?;
            *INSTALLATION_ID
                .write()
                .expect("INSTALLATION_ID write failed") = Some(installation_id);
            Ok(())
        }
        .boxed_env()
    }
    pub fn kotlin_classes<'a>(
    ) -> LockResult<RwLockReadGuard<'a, HashMap<KotlinClassName, GlobalRef>>> {
        KOTLIN_CLASSES.read()
    }
    pub fn exec_sync<F: Future>(future: F) -> F::Output {
        SEQUENTIAL_RUNTIME
            .read()
            .expect("SEQUENTIAL_RUNTIME read failed")
            .as_ref().expect("executor is not started").block_on(future)
    }
    pub fn random_buffer(len: usize) -> Vec<u8> {
        let mut buffer = vec![0u8; len];
        getrandom::fill(buffer.as_mut_slice()).expect("getrandom failed");
        buffer
    }
}

impl Env for AndroidEnv {
    fn addon_transport(url: &url::Url) -> Box<dyn stremio_core::addon_transport::AddonTransport> {
        if matches!(url.scheme(), "http" | "https") {
            Box::new(super::raw_streams::RecordingTransport::new(url.clone()))
        } else { Box::new(stremio_core::addon_transport::UnsupportedTransport::new(url.clone())) }
    }

    fn fetch<IN: Serialize + Send + 'static, OUT: for<'de> Deserialize<'de> + Send + 'static>(
        request: Request<IN>,
    ) -> TryEnvFuture<OUT> {
        fetch(request)
    }
    fn get_storage<T: for<'de> Deserialize<'de> + Send + 'static>(
        key: &str,
    ) -> TryEnvFuture<Option<T>> {
        let storage = STORAGE.read().expect("STORAGE read failed");
        let storage = storage.as_ref().expect("STORAGE not initialized");
        storage.get::<T>(key)
    }
    fn set_storage<T: Serialize>(key: &str, value: Option<&T>) -> TryEnvFuture<()> {
        let storage = STORAGE.read().expect("STORAGE read failed");
        let storage = storage.as_ref().expect("STORAGE not initialized");
        storage.set::<T>(key, value)
    }
    fn exec_concurrent<F: Future<Output = ()> + Send + 'static>(future: F) {
        if let Some(runtime) = CONCURRENT_RUNTIME.read().expect("executor read failed").as_ref() {
            runtime.spawn(future);
        }
    }
    fn exec_sequential<F: Future<Output = ()> + Send + 'static>(future: F) {
        if let Some(runtime) = SEQUENTIAL_RUNTIME.read().expect("executor read failed").as_ref() {
            runtime.spawn(future);
        }
    }
    fn now() -> DateTime<Utc> {
        Utc::now()
    }
    fn flush_analytics() -> EnvFuture<'static, ()> {
        async {}.boxed_env()
    }
    fn analytics_context(
        ctx: &Ctx,
        streaming_server: &StreamingServer,
        path: &str,
    ) -> serde_json::Value {
        let _ = (ctx, streaming_server, path);
        serde_json::Value::Null
    }
    #[cfg(debug_assertions)]
    fn log(message: String) {
        let _ = message;
    }
}

fn load_kotlin_classes(env: &JNIEnv) -> jni::errors::Result<HashMap<KotlinClassName, GlobalRef>> {
    KotlinClassName::iter()
        .map(|class_name| {
            env.find_class(class_name.value())
                .and_then(|class| env.new_global_ref(class))
                .map(|global_ref| (class_name, global_ref))
        })
        .collect::<Result<HashMap<_, _>, _>>()
}

async fn get_installation_id() -> Result<String, EnvError> {
    let installation_id = AndroidEnv::get_storage::<String>(INSTALLATION_ID_STORAGE_KEY).await?;
    let installation_id =
        installation_id.unwrap_or_else(|| hex::encode(AndroidEnv::random_buffer(10)));
    AndroidEnv::set_storage(INSTALLATION_ID_STORAGE_KEY, Some(&installation_id)).await?;
    Ok(installation_id)
}

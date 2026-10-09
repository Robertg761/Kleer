// TODO: Add safety docs and remove suppression of linter!
#![allow(clippy::missing_safety_doc)]

use std::{io::Cursor, os::raw::c_void, sync::RwLock};

use futures::{future, StreamExt};
use jni::{
    objects::{JClass, JObject, JString},
    sys::{jbyteArray, jint, jobject, JNI_VERSION_1_6},
    JNIEnv, JavaVM,
};

use once_cell::sync::Lazy;
use prost::Message;

use stremio_core::{
    constants::{
        DISMISSED_EVENTS_STORAGE_KEY, LIBRARY_RECENT_STORAGE_KEY, LIBRARY_STORAGE_KEY,
        NOTIFICATIONS_STORAGE_KEY, PROFILE_STORAGE_KEY, SEARCH_HISTORY_STORAGE_KEY,
        STREAMING_SERVER_URLS_STORAGE_KEY, STREAMS_STORAGE_KEY,
    },
    models::common::Loadable,
    runtime::{Env, EnvError, Runtime, RuntimeAction},
    types::{
        events::DismissedEventsBucket, library::LibraryBucket, notifications::NotificationsBucket,
        profile::Profile, resource::Stream, search_history::SearchHistoryBucket,
        server_urls::ServerUrlsBucket, streams::StreamsBucket,
    },
};
use stremio_core_protobuf::{FromProtobuf, ToProtobuf};
use tracing::error;

use crate::{
    bridge::ToJNIByteArray,
    env::{android_log_write, AndroidEnv, KotlinClassName, PANIC_LOG_TAG},
    jni_ext::ExceptionDescribeExt,
    model::{AndroidModel, AndroidModelField},
    protobuf::stremio::core::runtime::{self, Field},
};

pub mod subscriber;

#[allow(clippy::type_complexity)]
static RUNTIME: Lazy<RwLock<Option<Loadable<Runtime<AndroidEnv, AndroidModel>, EnvError>>>> =
    Lazy::new(Default::default);

/// Initialize panic hook to send data to Kotlin
#[no_mangle]
pub unsafe extern "C" fn JNI_OnLoad(_: JavaVM, _: *mut c_void) -> jint {
    std::panic::set_hook(Box::new(|_| {
        let _ = android_log_write(crate::env::AndroidLogPriority::Fatal, PANIC_LOG_TAG,
            "Native core panic (details redacted)");
    }));
    // Do not install the upstream subscriber: request paths may contain credentials.
    // TODO: consider using ensure_local_capacity
    JNI_VERSION_1_6
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_stremio_core_Core_initializeNative(
    env: JNIEnv,
    _class: JClass,
    storage: JObject,
) -> jobject {
    if RUNTIME.read().expect("RUNTIME read failed").is_some() {
        return JObject::null().into_inner();
    };

    AndroidEnv::start_executors();
    let init_result = AndroidEnv::exec_sync(AndroidEnv::init(&env, storage));
    match init_result {
        Ok(_) => {
            let storage_result = AndroidEnv::exec_sync(future::try_join4(
                future::try_join5(
                    AndroidEnv::get_storage::<Profile>(PROFILE_STORAGE_KEY),
                    AndroidEnv::get_storage::<LibraryBucket>(LIBRARY_RECENT_STORAGE_KEY),
                    AndroidEnv::get_storage::<LibraryBucket>(LIBRARY_STORAGE_KEY),
                    AndroidEnv::get_storage::<StreamsBucket>(STREAMS_STORAGE_KEY),
                    AndroidEnv::get_storage::<ServerUrlsBucket>(STREAMING_SERVER_URLS_STORAGE_KEY),
                ),
                AndroidEnv::get_storage::<NotificationsBucket>(NOTIFICATIONS_STORAGE_KEY),
                AndroidEnv::get_storage::<SearchHistoryBucket>(SEARCH_HISTORY_STORAGE_KEY),
                AndroidEnv::get_storage::<DismissedEventsBucket>(DISMISSED_EVENTS_STORAGE_KEY),
            ));
            match storage_result {
                Ok((
                    (profile, recent_bucket, other_bucket, streams, server_urls_bucket),
                    notifications,
                    search_history,
                    dismissed_events,
                )) => {
                    let mut profile = profile.unwrap_or_default();
                    // Kleer is a local client: even bundled Cinemeta remains removable.
                    for addon in &mut profile.addons { addon.flags.protected = false; }
                    let mut library = LibraryBucket::new(profile.uid(), vec![]);
                    if let Some(recent_bucket) = recent_bucket {
                        library.merge_bucket(recent_bucket);
                    };
                    if let Some(other_bucket) = other_bucket {
                        library.merge_bucket(other_bucket);
                    };
                    let streams = streams.unwrap_or(StreamsBucket::new(profile.uid()));
                    let server_urls_bucket =
                        server_urls_bucket
                            .unwrap_or(ServerUrlsBucket::new::<AndroidEnv>(profile.uid()));
                    let notifications = notifications.unwrap_or(NotificationsBucket::new::<
                        AndroidEnv,
                    >(
                        profile.uid(), vec![]
                    ));
                    let search_history =
                        search_history.unwrap_or(SearchHistoryBucket::new(profile.uid()));
                    let dismissed_events =
                        dismissed_events.unwrap_or(DismissedEventsBucket::new(profile.uid()));
                    let (model, effects) = AndroidModel::new(
                        profile,
                        library,
                        streams,
                        server_urls_bucket,
                        notifications,
                        search_history,
                        dismissed_events,
                    );
                    let (runtime, rx) = Runtime::<AndroidEnv, _>::new(
                        model,
                        effects.into_iter().collect::<Vec<_>>(),
                        1000,
                    );
                    let java_vm = env.get_java_vm().expect("JavaVM get failed");
                    AndroidEnv::exec_concurrent(rx.for_each(move |event| {
                        let classes = AndroidEnv::kotlin_classes().unwrap();
                        let env = java_vm
                            .attach_current_thread_as_daemon()
                            .expect("JavaVM attach to current thread as deamon failed");
                        let event = event
                            .to_protobuf::<AndroidEnv>(&())
                            .encode_to_vec()
                            .to_jni_byte_array(&env);
                        let event = env.auto_local(event);
                        let _ = env
                            .call_static_method(
                                classes.get(&KotlinClassName::Core).unwrap(),
                                "onRuntimeEvent",
                                "([B)V",
                                &[event.as_obj().into()],
                            )
                            .expect("onRuntimeEvent call failed");
                        future::ready(())
                    }));
                    *RUNTIME.write().expect("RUNTIME write failed") =
                        Some(Loadable::Ready(runtime));
                    JObject::null().into_inner()
                }
                Err(error) => {
                    *RUNTIME.write().expect("RUNTIME write failed") =
                        Some(Loadable::Err(error.to_owned()));
                    error
                        .to_protobuf::<AndroidEnv>(&())
                        .encode_to_vec()
                        .to_jni_byte_array(&env)
                }
            }
        }
        Err(error) => {
            *RUNTIME.write().expect("RUNTIME write failed") = Some(Loadable::Err(error.to_owned()));
            error
                .to_protobuf::<AndroidEnv>(&())
                .encode_to_vec()
                .to_jni_byte_array(&env)
        }
    }
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_stremio_core_Core_dispatchNative(
    env: JNIEnv,
    _class: JClass,
    action_protobuf: jbyteArray,
) {
    let runtime_action = env
        .convert_byte_array(action_protobuf)
        .ok()
        .map(Cursor::new)
        .and_then(|buf| runtime::RuntimeAction::decode(buf).ok())
        .map(|action| action.from_protobuf())
        .expect("Action convert failed");
    let runtime = RUNTIME.read().expect("RUNTIME read failed");
    let runtime = runtime
        .as_ref()
        .expect("RUNTIME not initialized")
        .as_ref()
        .expect("RUNTIME not initialized");
    runtime.dispatch(runtime_action);
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_stremio_core_Core_getStateNative(
    env: JNIEnv,
    _class: JClass,
    field: JObject,
) -> jobject {
    let field = env
        .call_method(field, "getValue", "()I", &[])
        .and_then(|result| result.i())
        .ok()
        .and_then(|result| Field::try_from(result).inspect_err(|err| {
            error!("Field (rust) failed to be parsed from the Field.getValue() (kotlin) passed value: {err}")
        }).ok().from_protobuf())
        .expect("AndroidModelField convert failed");
    let runtime = RUNTIME
        .read()
        .inspect_err(|_err| {
            error!("Runtime read failed due to RwLock poisoning");
        })
        .expect("RUNTIME read failed");
    let runtime = runtime.as_ref();
    if runtime.is_none() {
        error!("Runtime initialization is not set yet (None)");
    }

    let runtime = runtime.expect("RUNTIME not initialized").as_ref();
    match runtime {
        Loadable::Loading => {
            error!("Runtime initialization hasn't loaded yet (Loadable::Loading)");
            panic!("Runtime initialization hasn't loaded yet (Loadable::Loading)")
        }
        Loadable::Err(err) => {
            error!("Runtime initialization hasn't errored (Loadable::Error): {err}");
            panic!("Runtime initialization hasn't errored (Loadable::Error): {err}");
        }
        Loadable::Ready(runtime) => {
            let model = runtime
                .model()
                .inspect_err(|_err| {
                    error!("Runtime RwLock model read has failed due to poisoning");
                })
                .expect("model read failed");

            model.get_state_binary(&field).to_jni_byte_array(&env)
        }
    }
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_stremio_core_Core_decodeStreamDataNative(
    env: JNIEnv,
    _class: JClass,
    field: JObject,
) -> jobject {
    let stream_data = env
        .get_string(field.into())
        .exception_describe(&env)
        .expect("stream data convert failed")
        .to_string_lossy()
        .into_owned();
    let stream = match Stream::decode(&stream_data) {
        Ok(stream) => stream,
        Err(_) => return JObject::null().into_inner(),
    };
    stream
        .to_protobuf::<AndroidEnv>(&(None, None, None, None, None))
        .encode_to_vec()
        .to_jni_byte_array(&env)
}

/// A JSON view of the actual upstream model. No Kotlin state is synthesized.
#[no_mangle]
pub unsafe extern "C" fn Java_com_stremio_core_Core_snapshotNative(env: JNIEnv, _class: JClass) -> jobject {
    let runtime = RUNTIME.read().expect("runtime read failed");
    let Some(Loadable::Ready(runtime)) = runtime.as_ref() else {
        let _ = env.throw_new("java/lang/IllegalStateException", "Core is not running");
        return JObject::null().into_inner();
    };
    let model = runtime.model().expect("model read failed");
    let mut state = serde_json::json!({
        "ctx": model.ctx,
        "library": model.ctx.library,
        "rememberedStreams": model.ctx.streams,
        "board": model.board,
        "discover": model.discover,
        "search": model.search,
        "metaDetails": model.meta_details,
        "addonDetails": model.addon_details,
        "player": model.player,
    });
    for field in ["streams", "metaStreams"] {
        if let Some(resources) = state["metaDetails"][field].as_array_mut() {
            for resource in resources {
                if resource["content"]["type"] == "Ready" || resource["content"]["content"]["type"] == "EmptyContent" {
                    if let Ok(request) = serde_json::from_value::<stremio_core::types::addon::ResourceRequest>(resource["request"].clone()) {
                        if let Some(rows) = crate::env::raw_streams::rows(&request.base, &request.path) {
                            resource["rawStreams"] = serde_json::Value::Array(rows);
                        }
                    }
                }
            }
        }
    }
    match env.new_string(state.to_string()) {
        Ok(value) => value.into_inner(),
        Err(_) => JObject::null().into_inner(),
    }
}

/// Must be called from the owning JVM thread, outside the Tokio executors.
#[no_mangle]
pub unsafe extern "C" fn Java_com_stremio_core_Core_closeNative(_env: JNIEnv, _class: JClass) {
    // Stop all effects first, then persist one authoritative snapshot synchronously.
    // This avoids cancellation losing the last short playback session and stale writes racing it.
    AndroidEnv::stop_workers();
    let mut failed = false;
    {
        let runtime = RUNTIME.read().expect("runtime read failed");
        if let Some(Loadable::Ready(runtime)) = runtime.as_ref() {
            let model = runtime.model().expect("model read failed");
            let flush = async {
                AndroidEnv::set_storage(PROFILE_STORAGE_KEY, Some(&model.ctx.profile)).await?;
                AndroidEnv::set_storage(LIBRARY_STORAGE_KEY, Some(&model.ctx.library)).await?;
                AndroidEnv::set_storage::<LibraryBucket>(LIBRARY_RECENT_STORAGE_KEY, None).await?;
                AndroidEnv::set_storage(STREAMS_STORAGE_KEY, Some(&model.ctx.streams)).await
            };
            failed = futures::executor::block_on(flush).is_err();
        }
    }
    AndroidEnv::clear_session();
    *RUNTIME.write().expect("runtime write failed") = None;
    if failed { let _ = _env.throw_new("java/lang/IllegalStateException", "Private core storage flush failed"); }
}

/// Thin JSON adapter: all action handling remains in the pinned upstream model.
#[no_mangle]
pub unsafe extern "C" fn Java_com_stremio_core_Core_dispatchJsonNative(
    env: JNIEnv, _class: JClass, field: JString, action: JString,
) {
    let result = (|| -> Result<(), ()> {
        let field: String = env.get_string(field).map_err(|_| ())?.into();
        let action: String = env.get_string(action).map_err(|_| ())?.into();
        let field = match field.as_str() {
            "Ctx" => AndroidModelField::Ctx, "Board" => AndroidModelField::Board,
            "Discover" => AndroidModelField::Discover, "Search" => AndroidModelField::Search,
            "MetaDetails" => AndroidModelField::MetaDetails, "Player" => AndroidModelField::Player,
            "AddonDetails" => AndroidModelField::AddonDetails, _ => return Err(()),
        };
        let action = serde_json::from_str(&action).map_err(|_| ())?;
        let runtime = RUNTIME.read().map_err(|_| ())?;
        let Some(Loadable::Ready(runtime)) = runtime.as_ref() else { return Err(()); };
        runtime.dispatch(RuntimeAction { field: Some(field), action });
        Ok(())
    })();
    if result.is_err() { let _ = env.throw_new("java/lang/IllegalArgumentException", "Invalid core command"); }
}

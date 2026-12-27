//! Complete JNI bridge matching `com.forgeai.app.core.ForgeNative`.
//! Every method exchanges clean JSON payloads (`{"ok":true,"data":...}` or `{"ok":false,"error":"..."}`).

#[cfg(target_os = "android")]
mod jni_impl {
    use crate::config::AppSettings;
    use crate::model::registry;
    use crate::storage::database::ConversationRecord;
    use crate::ForgeCore;
    use chrono::Utc;
    use jni::objects::{GlobalRef, JClass, JObject, JString, JValue};
    use jni::signature::{Primitive, ReturnType};
    use jni::sys::{jboolean, jint, jstring};
    use jni::JNIEnv;
    use once_cell::sync::OnceCell;
    use serde_json::json;
    use std::path::Path;
    use std::sync::Arc;
    use tokio::runtime::Runtime;
    use uuid::Uuid;

    static CORE: OnceCell<Arc<ForgeCore>> = OnceCell::new();
    static TOKIO_RT: OnceCell<Runtime> = OnceCell::new();

    fn ok_json<T: serde::Serialize>(val: &T) -> String {
        json!({ "ok": true, "data": val }).to_string()
    }

    fn err_json(msg: impl ToString) -> String {
        json!({ "ok": false, "error": msg.to_string() }).to_string()
    }

    fn to_jstring(env: &mut JNIEnv, s: String) -> jstring {
        env.new_string(s)
            .map(|js| js.into_raw())
            .unwrap_or(std::ptr::null_mut())
    }

    fn get_str(env: &mut JNIEnv, js: &JString) -> Result<String, String> {
        env.get_string(js)
            .map(|s| s.into())
            .map_err(|e| format!("JNI string error: {e}"))
    }

    fn get_core() -> Result<&'static Arc<ForgeCore>, String> {
        CORE.get()
            .ok_or_else(|| "FORGE core is not initialized".to_string())
    }

    fn get_rt() -> &'static Runtime {
        TOKIO_RT.get_or_init(|| {
            tokio::runtime::Builder::new_multi_thread()
                .worker_threads(2)
                .enable_all()
                .build()
                .expect("Failed to create Tokio runtime")
        })
    }

    #[no_mangle]
    pub extern "system" fn Java_com_forgeai_app_core_ForgeNative_nativeInit(
        mut env: JNIEnv,
        _cls: JClass,
        data_dir: JString,
        android_version: JString,
        device_model: JString,
    ) -> jstring {
        let _ = android_logger::init_once(
            android_logger::Config::default()
                .with_max_level(log::LevelFilter::Info)
                .with_tag("ForgeCore"),
        );
        let dir = match get_str(&mut env, &data_dir) {
            Ok(s) => s,
            Err(e) => return to_jstring(&mut env, err_json(e)),
        };
        let av = get_str(&mut env, &android_version).unwrap_or_else(|_| "Unknown".to_string());
        let dm = get_str(&mut env, &device_model).unwrap_or_else(|_| "Android ARM64".to_string());

        let result = if CORE.get().is_some() {
            ok_json(&json!({ "initialized": true }))
        } else {
            match ForgeCore::initialize(Path::new(&dir), &av, &dm) {
                Ok(core) => {
                    let _ = CORE.set(Arc::new(core));
                    ok_json(&json!({ "initialized": true }))
                }
                Err(e) => err_json(e),
            }
        };
        to_jstring(&mut env, result)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_forgeai_app_core_ForgeNative_nativeGetDashboard(
        mut env: JNIEnv,
        _cls: JClass,
    ) -> jstring {
        let out = get_core()
            .and_then(|c| c.dashboard().map_err(|e| e.to_string()))
            .map(|d| ok_json(&d))
            .unwrap_or_else(err_json);
        to_jstring(&mut env, out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_forgeai_app_core_ForgeNative_nativeListModels(
        mut env: JNIEnv,
        _cls: JClass,
        search: JString,
        format_filter: JString,
        sort_by: JString,
    ) -> jstring {
        let q = get_str(&mut env, &search).unwrap_or_default();
        let f = get_str(&mut env, &format_filter).unwrap_or_default();
        let s = get_str(&mut env, &sort_by).unwrap_or_else(|_| "recent".to_string());
        let out = get_core()
            .and_then(|c| {
                c.list_models(Some(&q), Some(&f), Some(&s))
                    .map_err(|e| e.to_string())
            })
            .map(|m| ok_json(&m))
            .unwrap_or_else(err_json);
        to_jstring(&mut env, out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_forgeai_app_core_ForgeNative_nativeCheckCompatibility(
        mut env: JNIEnv,
        _cls: JClass,
        model_id: JString,
    ) -> jstring {
        let id = match get_str(&mut env, &model_id) {
            Ok(s) => s,
            Err(e) => return to_jstring(&mut env, err_json(e)),
        };
        let out = get_core()
            .and_then(|c| c.check_model_compatibility(&id).map_err(|e| e.to_string()))
            .map(|r| ok_json(&r))
            .unwrap_or_else(err_json);
        to_jstring(&mut env, out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_forgeai_app_core_ForgeNative_nativeImportModel(
        mut env: JNIEnv,
        _cls: JClass,
        source_path: JString,
        display_name: JString,
    ) -> jstring {
        let sp = match get_str(&mut env, &source_path) {
            Ok(s) => s,
            Err(e) => return to_jstring(&mut env, err_json(e)),
        };
        let dn = match get_str(&mut env, &display_name) {
            Ok(s) => s,
            Err(e) => return to_jstring(&mut env, err_json(e)),
        };
        let out = get_core()
            .and_then(|c| {
                c.import_model_file(Path::new(&sp), &dn, None, |_, _| {})
                    .map_err(|e| e.to_string())
            })
            .map(|r| ok_json(&r))
            .unwrap_or_else(err_json);
        to_jstring(&mut env, out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_forgeai_app_core_ForgeNative_nativeDownloadModel(
        mut env: JNIEnv,
        _cls: JClass,
        url: JString,
        preferred_name: JString,
        expected_sha256: JString,
        callback: JObject,
    ) -> jstring {
        let u = match get_str(&mut env, &url) {
            Ok(s) => s,
            Err(e) => return to_jstring(&mut env, err_json(e)),
        };
        let pn = get_str(&mut env, &preferred_name).unwrap_or_default();
        let sha = get_str(&mut env, &expected_sha256).unwrap_or_default();
        let jvm = env.get_java_vm().ok();
        let cb_ref: Option<GlobalRef> = if !callback.is_null() {
            env.new_global_ref(callback).ok()
        } else {
            None
        };

        let out = get_core()
            .and_then(|c| {
                let name_opt = if pn.is_empty() { None } else { Some(pn.as_str()) };
                let sha_opt = if sha.is_empty() { None } else { Some(sha.as_str()) };
                get_rt()
                    .block_on(c.download_model(&u, name_opt, sha_opt, |prog| {
                        if let (Some(vm), Some(cb)) = (&jvm, &cb_ref) {
                            if let Ok(mut e) = vm.attach_current_thread() {
                                if let Ok(payload) = serde_json::to_string(&prog) {
                                    if let Ok(jpayload) = e.new_string(payload) {
                                        let _ = e.call_method(
                                            cb.as_obj(),
                                            "onProgress",
                                            "(Ljava/lang/String;)V",
                                            &[JValue::Object(&jpayload)],
                                        );
                                    }
                                }
                            }
                        }
                    }))
                    .map_err(|e| e.to_string())
            })
            .map(|r| ok_json(&r))
            .unwrap_or_else(err_json);
        to_jstring(&mut env, out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_forgeai_app_core_ForgeNative_nativePauseDownload(
        _env: JNIEnv,
        _cls: JClass,
    ) {
        if let Some(c) = CORE.get() {
            c.pause_active_download();
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_forgeai_app_core_ForgeNative_nativeCancelDownload(
        _env: JNIEnv,
        _cls: JClass,
    ) {
        if let Some(c) = CORE.get() {
            c.cancel_active_download();
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_forgeai_app_core_ForgeNative_nativeListDownloads(
        mut env: JNIEnv,
        _cls: JClass,
    ) -> jstring {
        let out = get_core()
            .and_then(|c| c.list_downloads().map_err(|e| e.to_string()))
            .map(|d| ok_json(&d))
            .unwrap_or_else(err_json);
        to_jstring(&mut env, out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_forgeai_app_core_ForgeNative_nativeLoadModel(
        mut env: JNIEnv,
        _cls: JClass,
        model_id: JString,
        confirmed_risk: jboolean,
    ) -> jstring {
        let id = match get_str(&mut env, &model_id) {
            Ok(s) => s,
            Err(e) => return to_jstring(&mut env, err_json(e)),
        };
        let out = get_core()
            .and_then(|c| {
                c.load_model(&id, confirmed_risk != 0)
                    .map_err(|e| e.to_string())
            })
            .map(|r| ok_json(&r))
            .unwrap_or_else(err_json);
        to_jstring(&mut env, out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_forgeai_app_core_ForgeNative_nativeUnloadModel(
        _env: JNIEnv,
        _cls: JClass,
    ) {
        if let Some(c) = CORE.get() {
            c.unload_model();
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_forgeai_app_core_ForgeNative_nativeOnTrimMemory(
        _env: JNIEnv,
        _cls: JClass,
        level: jint,
    ) {
        if let Some(c) = CORE.get() {
            c.handle_memory_pressure(level);
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_forgeai_app_core_ForgeNative_nativeRenameModel(
        mut env: JNIEnv,
        _cls: JClass,
        model_id: JString,
        new_name: JString,
    ) -> jstring {
        let id = match get_str(&mut env, &model_id) {
            Ok(s) => s,
            Err(e) => return to_jstring(&mut env, err_json(e)),
        };
        let name = match get_str(&mut env, &new_name) {
            Ok(s) => s,
            Err(e) => return to_jstring(&mut env, err_json(e)),
        };
        let out = get_core()
            .and_then(|c| registry::rename_model(&c.db, &id, &name).map_err(|e| e.to_string()))
            .map(|_| ok_json(&json!({ "renamed": true })))
            .unwrap_or_else(err_json);
        to_jstring(&mut env, out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_forgeai_app_core_ForgeNative_nativeDeleteModel(
        mut env: JNIEnv,
        _cls: JClass,
        model_id: JString,
    ) -> jstring {
        let id = match get_str(&mut env, &model_id) {
            Ok(s) => s,
            Err(e) => return to_jstring(&mut env, err_json(e)),
        };
        let out = get_core()
            .and_then(|c| {
                if c.memory_guard.lock().loaded_model_id.as_deref() == Some(id.as_str()) {
                    c.unload_model();
                }
                registry::delete_model(&c.db, &id, &c.models_dir).map_err(|e| e.to_string())
            })
            .map(|_| ok_json(&json!({ "deleted": true })))
            .unwrap_or_else(err_json);
        to_jstring(&mut env, out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_forgeai_app_core_ForgeNative_nativeCreateConversation(
        mut env: JNIEnv,
        _cls: JClass,
        title: JString,
        system_prompt: JString,
    ) -> jstring {
        let t = get_str(&mut env, &title).unwrap_or_else(|_| "Offline Chat".to_string());
        let sp = get_str(&mut env, &system_prompt).unwrap_or_default();
        let out = get_core()
            .and_then(|c| {
                let now = Utc::now().to_rfc3339();
                let conv = ConversationRecord {
                    id: Uuid::new_v4().to_string(),
                    title: t,
                    model_id: c.memory_guard.lock().loaded_model_id.clone(),
                    system_prompt: sp,
                    created_at: now.clone(),
                    updated_at: now,
                };
                c.db.create_conversation(&conv).map_err(|e| e.to_string())?;
                Ok(conv)
            })
            .map(|r| ok_json(&r))
            .unwrap_or_else(err_json);
        to_jstring(&mut env, out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_forgeai_app_core_ForgeNative_nativeListConversations(
        mut env: JNIEnv,
        _cls: JClass,
    ) -> jstring {
        let out = get_core()
            .and_then(|c| c.db.list_conversations().map_err(|e| e.to_string()))
            .map(|r| ok_json(&r))
            .unwrap_or_else(err_json);
        to_jstring(&mut env, out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_forgeai_app_core_ForgeNative_nativeListMessages(
        mut env: JNIEnv,
        _cls: JClass,
        conv_id: JString,
    ) -> jstring {
        let id = match get_str(&mut env, &conv_id) {
            Ok(s) => s,
            Err(e) => return to_jstring(&mut env, err_json(e)),
        };
        let out = get_core()
            .and_then(|c| c.db.list_messages(&id).map_err(|e| e.to_string()))
            .map(|r| ok_json(&r))
            .unwrap_or_else(err_json);
        to_jstring(&mut env, out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_forgeai_app_core_ForgeNative_nativeClearConversations(
        mut env: JNIEnv,
        _cls: JClass,
    ) -> jstring {
        let out = get_core()
            .and_then(|c| c.db.clear_all_conversations().map_err(|e| e.to_string()))
            .map(|_| ok_json(&json!({ "cleared": true })))
            .unwrap_or_else(err_json);
        to_jstring(&mut env, out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_forgeai_app_core_ForgeNative_nativeGenerateChat(
        mut env: JNIEnv,
        _cls: JClass,
        conv_id: JString,
        user_msg: JString,
        callback: JObject,
    ) -> jstring {
        let id = match get_str(&mut env, &conv_id) {
            Ok(s) => s,
            Err(e) => return to_jstring(&mut env, err_json(e)),
        };
        let msg = match get_str(&mut env, &user_msg) {
            Ok(s) => s,
            Err(e) => return to_jstring(&mut env, err_json(e)),
        };
        // Cache JMethodID once and reuse the current thread's JNIEnv inside the synchronous callback.
        // Eliminates per-token attach_current_thread() + GetMethodID reflection lookups and frees local refs.
        let cb_ctx = if !callback.is_null() {
            env.new_global_ref(&callback).ok().and_then(|cb_ref| {
                let cls = env.get_object_class(&callback).ok()?;
                let mid = env
                    .get_method_id(&cls, "onToken", "(Ljava/lang/String;)V")
                    .ok()?;
                let _ = env.delete_local_ref(cls);
                Some((cb_ref, mid))
            })
        } else {
            None
        };
        let mut cb_env = unsafe { env.unsafe_clone() };

        let out = get_core()
            .and_then(|c| {
                c.generate_chat_reply(&id, &msg, |tok| {
                    if let Some((cb, mid)) = &cb_ctx {
                        if let Ok(jtok) = cb_env.new_string(tok) {
                            unsafe {
                                let _ = cb_env.call_method_unchecked(
                                    cb.as_obj(),
                                    *mid,
                                    ReturnType::Primitive(Primitive::Void),
                                    &[JValue::Object(&jtok).as_jni()],
                                );
                            }
                            let _ = cb_env.delete_local_ref(jtok);
                        }
                    }
                })
                .map_err(|e| e.to_string())
            })
            .map(|r| ok_json(&r))
            .unwrap_or_else(err_json);
        to_jstring(&mut env, out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_forgeai_app_core_ForgeNative_nativeStopGeneration(
        _env: JNIEnv,
        _cls: JClass,
    ) {
        if let Some(c) = CORE.get() {
            c.stop_generation();
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_forgeai_app_core_ForgeNative_nativePrefillChat(
        mut env: JNIEnv,
        _cls: JClass,
        conv_id: JString,
        draft_text: JString,
    ) -> jni::sys::jboolean {
        let cid = match get_str(&mut env, &conv_id) {
            Ok(s) => s,
            Err(_) => return 0,
        };
        let draft = match get_str(&mut env, &draft_text) {
            Ok(s) => s,
            Err(_) => return 0,
        };
        let ok = CORE
            .get()
            .and_then(|c| c.prefill_chat_draft(&cid, &draft).ok())
            .unwrap_or(false);
        if ok { 1 } else { 0 }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_forgeai_app_core_ForgeNative_nativeRunBenchmark(
        mut env: JNIEnv,
        _cls: JClass,
        max_tokens: jint,
    ) -> jstring {
        let out = get_core()
            .and_then(|c| c.run_benchmark(max_tokens.max(16) as u32).map_err(|e| e.to_string()))
            .map(|r| ok_json(&r))
            .unwrap_or_else(err_json);
        to_jstring(&mut env, out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_forgeai_app_core_ForgeNative_nativeListBenchmarks(
        mut env: JNIEnv,
        _cls: JClass,
    ) -> jstring {
        let out = get_core()
            .and_then(|c| c.db.list_benchmarks().map_err(|e| e.to_string()))
            .map(|r| ok_json(&r))
            .unwrap_or_else(err_json);
        to_jstring(&mut env, out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_forgeai_app_core_ForgeNative_nativeCleanupTempFiles(
        mut env: JNIEnv,
        _cls: JClass,
    ) -> jstring {
        let out = get_core()
            .and_then(|c| c.cleanup_storage().map_err(|e| e.to_string()))
            .map(|bytes| ok_json(&json!({ "freed_bytes": bytes })))
            .unwrap_or_else(err_json);
        to_jstring(&mut env, out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_forgeai_app_core_ForgeNative_nativeGetSettings(
        mut env: JNIEnv,
        _cls: JClass,
    ) -> jstring {
        let out = get_core()
            .and_then(|c| c.get_settings().map_err(|e| e.to_string()))
            .map(|s| ok_json(&s))
            .unwrap_or_else(err_json);
        to_jstring(&mut env, out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_forgeai_app_core_ForgeNative_nativeSaveSettings(
        mut env: JNIEnv,
        _cls: JClass,
        settings_json: JString,
    ) -> jstring {
        let raw = match get_str(&mut env, &settings_json) {
            Ok(s) => s,
            Err(e) => return to_jstring(&mut env, err_json(e)),
        };
        let parsed: AppSettings = match serde_json::from_str::<AppSettings>(&raw) {
            Ok(s) => s,
            Err(e) => return to_jstring(&mut env, err_json(format!("Invalid settings JSON: {e}"))),
        };
        let out = get_core()
            .and_then(|c| c.update_settings(&parsed).map_err(|e| e.to_string()))
            .map(|_| ok_json(&json!({ "saved": true })))
            .unwrap_or_else(err_json);
        to_jstring(&mut env, out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_forgeai_app_core_ForgeNative_nativeExportMetadata(
        mut env: JNIEnv,
        _cls: JClass,
    ) -> jstring {
        let out = get_core()
            .and_then(|c| registry::export_metadata_json(&c.db).map_err(|e| e.to_string()))
            .map(|s| ok_json(&json!({ "json": s })))
            .unwrap_or_else(err_json);
        to_jstring(&mut env, out)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_forgeai_app_core_ForgeNative_nativeExportConversation(
        mut env: JNIEnv,
        _cls: JClass,
        conv_id: JString,
    ) -> jstring {
        let id = match get_str(&mut env, &conv_id) {
            Ok(s) => s,
            Err(e) => return to_jstring(&mut env, err_json(e)),
        };
        let out = get_core()
            .and_then(|c| c.export_conversation_markdown(&id).map_err(|e| e.to_string()))
            .map(|md| ok_json(&json!({ "markdown": md })))
            .unwrap_or_else(err_json);
        to_jstring(&mut env, out)
    }
}

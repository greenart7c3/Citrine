use jni::{jni_sig, jni_str, EnvUnowned};
use jni::errors::{LogErrorAndDefault, Result as JniResult, ThrowRuntimeExAndDefault};
use jni::objects::{Global, JClass, JObject, JString};
use jni::sys::jint;
use jni::JavaVM;

use arti_client::{BootstrapBehavior, DormantMode, TorClient};
use arti_client::config::TorClientConfigBuilder;
use tor_config::PaddingLevel;
// `kind()` is a trait method (tor_error::HasKind), not inherent, so the trait has to be in
// scope wherever we classify a connect failure. Both are re-exported by arti-client.
use arti_client::HasKind;
use tor_rtcompat::PreferredRuntime;

use futures::StreamExt;
use safelog::DisplayRedacted as _;
use tor_cell::relaycell::msg::{Connected, End, EndReason};
use tor_hscrypto::pk::{HsId, HsIdKey, HsIdKeypair};
use tor_hsservice::{
    handle_rend_requests, HsIdKeypairSpecifier, HsNickname, RunningOnionService, StreamRequest,
};
use tor_proto::stream::IncomingStreamRequest;
use arti_client::config::onion_service::OnionServiceConfigBuilder;
use fs_mistrust::Mistrust;
use std::str::FromStr;
use tor_keymgr::{CTorServiceKeystore, KeyMgrBuilder, KeystoreId, KeystoreSelector};

use std::sync::{Arc, Mutex, Once};
use std::path::{Path, PathBuf};
use anyhow::Result;

// ============================================================================
// Global State
// ============================================================================

static ARTI_CLIENT: Mutex<Option<Arc<TorClient<PreferredRuntime>>>> = Mutex::new(None);
static TOKIO_RUNTIME: Mutex<Option<tokio::runtime::Runtime>> = Mutex::new(None);
static JAVA_VM: Mutex<Option<JavaVM>> = Mutex::new(None);
static LOG_CALLBACK: Mutex<Option<Global<JObject<'static>>>> = Mutex::new(None);
static SOCKS_TASK: Mutex<Option<tokio::task::JoinHandle<()>>> = Mutex::new(None);
// The background directory download started by initialize(). It holds an Arc<TorClient>, so
// destroy() must abort it too — otherwise the client cannot drop, the state file lock is never
// released, and the next initialize() fails.
static BOOTSTRAP_TASK: Mutex<Option<tokio::task::JoinHandle<()>>> = Mutex::new(None);
// Per-connection handler tasks. Tracked so destroy() can abort in-flight handlers
// — otherwise their Arc<TorClient> clones keep the client alive and the
// state file lock would not be released for the next initialize().
static HANDLER_TASKS: Mutex<Vec<tokio::task::JoinHandle<()>>> = Mutex::new(Vec::new());
// The relay's onion service handle. Dropping the last Arc stops the service
// (introduction points and descriptor publishing go down with it).
static RUNNING_ONION: Mutex<Option<Arc<RunningOnionService>>> = Mutex::new(None);
// The task consuming RendRequests and forwarding streams to the local relay port.
static ONION_TASK: Mutex<Option<tokio::task::JoinHandle<()>>> = Mutex::new(None);
// The nickname the relay's onion service uses. It keys the identity key in the
// keystore, so it must never change or the .onion address would change with it.
static ONION_NICKNAME: &str = "citrine";
static INIT_ONCE: Once = Once::new();

const MAX_CONCURRENT_SOCKS_CONNECTIONS: usize = 64;
const SOCKS_HANDSHAKE_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(10);
const SOCKS_ACCEPT_RETRY_DELAY: std::time::Duration = std::time::Duration::from_millis(50);
const MAX_CONCURRENT_ONION_STREAMS: usize = 64;
const ONION_LOCAL_CONNECT_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(10);
const ONION_MAX_STREAMS_PER_CIRCUIT: u32 = 64;

// ============================================================================
// Logging
// ============================================================================

fn send_log_to_java(message: String) {
    let vm_opt = JAVA_VM.lock().unwrap();
    let callback_opt = LOG_CALLBACK.lock().unwrap();

    if let (Some(vm), Some(callback)) = (vm_opt.as_ref(), callback_opt.as_ref()) {
        // jni 0.22 only hands out an `Env` inside a closure, borrowed from an
        // attachment pinned to the stack; it also pushes a local-reference frame
        // per call, so `jmessage` is released when the closure returns instead of
        // accumulating on this long-lived logging thread.
        // Scoped: a Tokio worker attached here is detached again when the
        // closure returns. A permanent attachment registers it as a non-daemon
        // Java thread, and on the desktop those keep the JVM from exiting when
        // the app quits. (Log lines are rare, so re-attaching is cheap enough;
        // a thread that was already attached, e.g. a JNI caller, stays so.)
        let _ = vm.attach_current_thread_for_scope(|env| -> JniResult<()> {
            if let Ok(jmessage) = env.new_string(&message) {
                let _ = env.call_method(
                    &**callback,
                    jni_str!("onLogLine"),
                    jni_sig!("(Ljava/lang/String;)V"),
                    &[(&jmessage).into()],
                );
            }
            Ok(())
        });
    }
}

macro_rules! log_info {
    ($($arg:tt)*) => {{
        let msg = format!($($arg)*);
        send_log_to_java(msg);
    }};
}

macro_rules! log_error {
    ($($arg:tt)*) => {{
        let msg = format!("ERROR: {}", format!($($arg)*));
        send_log_to_java(msg);
    }};
}

// ============================================================================
// JNI Functions — package: com.greenart7c3.citrine.tor
// ============================================================================

#[no_mangle]
pub extern "C" fn Java_com_greenart7c3_citrine_tor_ArtiNative_getVersion<'caller>(
    mut env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
) -> JString<'caller> {
    // jni 0.22: the raw environment pointer is FFI-only (`EnvUnowned`); JNI calls
    // need the `Env` that `with_env` borrows for the closure. `resolve` maps an
    // `Err` to the policy — here a Java RuntimeException plus a null return —
    // rather than losing it.
    //
    // Only the `Err` half is live: the policy's panic half runs through
    // `catch_unwind`, which catches nothing under this crate's
    // `panic = "abort"` release profile, so a panic in here still takes the
    // process down exactly as it did before the migration.
    env.with_env(|env| -> JniResult<JString<'caller>> {
        if JAVA_VM.lock().unwrap().is_none() {
            if let Ok(vm) = env.get_java_vm() {
                *JAVA_VM.lock().unwrap() = Some(vm);
            }
        }

        let version = format!("Arti {} (custom build with rustls)", env!("CARGO_PKG_VERSION"));
        env.new_string(version)
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "C" fn Java_com_greenart7c3_citrine_tor_ArtiNative_setLogCallback<'caller>(
    mut env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
    callback: JObject<'caller>,
) {
    env.with_env(|env| -> JniResult<()> {
        if JAVA_VM.lock().unwrap().is_none() {
            if let Ok(vm) = env.get_java_vm() {
                *JAVA_VM.lock().unwrap() = Some(vm);
            }
        }

        if let Ok(global_ref) = env.new_global_ref(&callback) {
            *LOG_CALLBACK.lock().unwrap() = Some(global_ref);
            log_info!("Log callback registered");
        }
        Ok(())
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

/// Initialize Arti runtime and bootstrap the TorClient.
/// The TorClient is created once and reused for the app's lifetime.
///
/// [legacy_hs_dir] is the kmp-tor-era hidden service directory (empty when
/// absent). If it holds a C tor identity key, the key is imported into the
/// Arti keystore first — the .onion address is the relay's identity and must
/// survive the upgrade — and only then is the legacy directory removed. Any
/// failure keeps the legacy directory for the next attempt.
#[no_mangle]
pub extern "C" fn Java_com_greenart7c3_citrine_tor_ArtiNative_initialize<'caller>(
    mut env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
    data_dir: JString<'caller>,
    legacy_hs_dir: JString<'caller>,
) -> jint {
    // Everything JNI-owned is read inside this closure; the rest of the function
    // is pure Rust that blocks on Tokio, which must not hold an `Env`.
    //
    // `None` carries a failed read, because it is `Option::default()` and so is
    // also what the policy yields for an `Err`. Both end at the same `-1` the
    // old `Err` arm returned. Resolving to `jint` directly would have defaulted
    // to `0`, the value this API reports as success.
    //
    // The already-initialized check deliberately stays *outside* the closure,
    // against the whole `Option`: threading it through as a sentinel value
    // would leave that sentinel to be re-tested after the closure, and a
    // concurrent destroy() landing in between would let it through as the data
    // directory.
    let dir_strings: Option<(String, String)> = env
        .with_env(|env| -> JniResult<Option<(String, String)>> {
            if JAVA_VM.lock().unwrap().is_none() {
                if let Ok(vm) = env.get_java_vm() {
                    *JAVA_VM.lock().unwrap() = Some(vm);
                }
            }

            let data_dir = match data_dir.try_to_string(env) {
                Ok(s) => s,
                Err(e) => {
                    log_error!("Failed to convert data_dir: {:?}", e);
                    return Ok(None);
                }
            };
            let legacy_hs_dir = legacy_hs_dir.try_to_string(env).unwrap_or_default();
            Ok(Some((data_dir, legacy_hs_dir)))
        })
        .resolve::<LogErrorAndDefault>();

    // Already initialized — skip
    if ARTI_CLIENT.lock().unwrap().is_some() {
        log_info!("Arti already initialized, reusing existing client");
        return 0;
    }

    let (data_dir_str, legacy_hs_dir): (String, String) = match dir_strings {
        Some(pair) => pair,
        None => return -1,
    };

    log_info!("Initializing Arti with data directory: {}", data_dir_str);

    INIT_ONCE.call_once(|| {
        // arti-v2.3.0's tor-rtcompat no longer installs a rustls CryptoProvider
        // implicitly — without this, TorClient::create_bootstrapped panics on
        // first TLS handshake. install_default() returns Err if a provider is
        // already installed, which is fine; we just want at-least-one.
        let _ = rustls::crypto::ring::default_provider().install_default();

        match tokio::runtime::Builder::new_multi_thread()
            // Cap the pool on mobile: the default spawns one OS thread per CPU
            // core (typically 8 on Android phones) for a single Tor client.
            .worker_threads(2)
            .thread_name("arti-tokio")
            .enable_all()
            .build()
        {
            Ok(rt) => {
                log_info!("Tokio runtime created successfully");
                *TOKIO_RUNTIME.lock().unwrap() = Some(rt);
            }
            Err(e) => {
                log_error!("Failed to create Tokio runtime: {:?}", e);
            }
        }
    });

    let runtime_guard = TOKIO_RUNTIME.lock().unwrap();
    let runtime = match runtime_guard.as_ref() {
        Some(rt) => rt,
        None => {
            log_error!("Tokio runtime not initialized");
            return -2;
        }
    };

    let data_path = PathBuf::from(data_dir_str);
    let cache_dir = data_path.join("cache");
    let state_dir = data_path.join("state");

    std::fs::create_dir_all(&cache_dir).ok();
    std::fs::create_dir_all(&state_dir).ok();

    let outcome: jint = runtime.block_on(async {
        log_info!("Creating Arti client...");

        let config = match build_tor_config(state_dir, cache_dir) {
            Ok(c) => c,
            Err(e) => {
                log_error!("Failed to build Tor config: {:?}", e);
                return -3;
            }
        };

        // Create the client WITHOUT waiting for the directory.
        //
        // `create_bootstrapped` used to block this JNI call — and the Kotlin lifecycle lock it
        // holds — for the entire directory download: 12.6-33.8s measured on a cold install. The
        // app treated Tor as absent for all of it, because `activePortOrNull` stays null until
        // status flips to Active, so every relay dial fell back to 127.0.0.1:9050 (the Orbot
        // default) where nothing listens, and failed instantly into backoff.
        //
        // With `BootstrapBehavior::OnDemand` the client is usable the moment it exists and each
        // stream waits for the directory itself. The SOCKS proxy binds right away, so a dial
        // issued mid-download queues on its own circuit instead of failing. Readiness stops being
        // a global gate the app has to poll and becomes a property of individual connections.
        //
        // The `_async` variant is deliberate: it allows a short grace period for the state file
        // lock, which a destroy()/initialize() cycle needs, where the sync one waits not at all.
        let client = match TorClient::builder()
            .config(config)
            .bootstrap_behavior(BootstrapBehavior::OnDemand)
            .create_unbootstrapped_async()
            .await
        {
            // Arti 2.4.0 made every TorClient constructor return an Arc<TorClient>
            // (TorClient itself is no longer Clone), so there is nothing to wrap here.
            Ok(c) => c,
            Err(e) => {
                log_error!("Failed to create Tor client: {:?}", e);
                return -3;
            }
        };

        *ARTI_CLIENT.lock().unwrap() = Some(Arc::clone(&client));

        // Carry over the kmp-tor onion identity before anything can generate a
        // fresh key for the nickname: the .onion address is the relay's public
        // identity and must survive the Arti switch.
        if !legacy_hs_dir.is_empty() {
            match import_legacy_identity(&client, Path::new(&legacy_hs_dir)) {
                Ok(true) => {
                    // Import done (or nothing importable): the legacy tree has
                    // no unique data left.
                    if let Some(parent) = Path::new(&legacy_hs_dir).parent() {
                        let path = parent.display().to_string();
                        match std::fs::remove_dir_all(parent) {
                            Ok(()) => log_info!("Removed legacy Tor directory {}", path),
                            Err(e) => log_error!("Failed to remove legacy Tor directory {}: {}", path, e),
                        }
                    }
                }
                Ok(false) => {
                    // The Arti keystore already owns an identity key for this
                    // nickname: never overwrite it, keep the legacy dir around.
                    log_info!("Legacy Tor directory kept (Arti already has an identity key)");
                }
                Err(e) => {
                    log_error!("Onion address carry-over failed, keeping legacy dir: {:?}", e);
                }
            }
        }

        // Start the download now rather than leaving it for the first stream to trigger, so it
        // overlaps the login screen exactly as it used to, and publish the outcome so Kotlin can
        // move the status from Bootstrapping to Active at the right moment.
        let handle = tokio::spawn(async move {
            let started = std::time::Instant::now();
            match client.bootstrap().await {
                Ok(()) => log_info!(
                    "Arti directory bootstrap complete after {}ms",
                    started.elapsed().as_millis()
                ),
                // Not fatal and deliberately not latched anywhere: with OnDemand the next stream
                // retries the bootstrap on its own, and isBootstrapped() reports live readiness, so
                // a recovery after this point is picked up without us having to model it.
                Err(e) => log_error!(
                    "Arti directory bootstrap failed after {}ms (streams will retry): {:?}",
                    started.elapsed().as_millis(),
                    e
                ),
            }
        });
        if let Some(previous) = BOOTSTRAP_TASK.lock().unwrap().replace(handle) {
            previous.abort();
        }

        log_info!("Arti client created (unbootstrapped; directory downloading in background)");
        0
    });

    if outcome == 0 {
        log_info!("Arti initialized successfully");
    }
    outcome
}

/// Builds the Arti client configuration tuned for a mobile foreground relay:
/// - Reduced channel padding (`PaddingLevel::Reduced`, matching C tor's mobile
///   `ReducedConnectionPadding 1`): disables inbound guard padding cells that
///   otherwise wake the cellular/Wi-Fi radio every few seconds when idle.
/// - Disables preemptive exit circuits (`[80, 443]`): Citrine is a relay and
///   onion service, not an interactive browser, so waking every 10s to build
///   and rotate unused 3-hop exit circuits only burns CPU and radio battery.
///   Outbound streams still build circuits on demand.
fn build_tor_config(
    state_dir: PathBuf,
    cache_dir: PathBuf,
) -> std::result::Result<arti_client::TorClientConfig, arti_client::config::ConfigBuildError> {
    let mut builder = TorClientConfigBuilder::from_directories(state_dir, cache_dir);

    builder.channel().padding(PaddingLevel::Reduced);
    builder
        .preemptive_circuits()
        .disable_at_threshold(0)
        .min_exit_circs_for_port(0)
        .set_initial_predicted_ports(vec![]);

    // Arti's fs-mistrust walks every parent of the state dir and rejects any
    // that has an "unsafe" owner. On Android the app's private filesDir is
    // sandboxed by the OS, so the default strict check is correct. On the
    // desktop the data dir is already restricted to its owner by the app
    // (AppDirs.restrictToOwner), but the ancestor walk trips on setups the
    // old C tor accepted (group-writable homes, container-style ownership of
    // `/`, sandboxed packages), which would leave built-in Tor dead. Only
    // the Android build keeps the strict check.
    #[cfg(not(target_os = "android"))]
    {
        builder.storage().permissions().dangerously_trust_everyone();
    }

    builder.build()
}

/// Imports the kmp-tor (C tor) hidden service identity key into the Arti
/// keystore so the relay keeps its .onion address across the Arti switch.
///
/// Reads `hs_ed25519_secret_key` from [legacy_dir] through arti's own
/// `CTorServiceKeystore` parser and writes it into the primary keystore
/// (without overwriting an existing key). Returns `Ok(true)` when the legacy
/// directory has no unique data left (import done, or nothing to import) and
/// the caller may delete it; `Ok(false)` means an Arti-generated key already
/// exists — the legacy directory must be kept, never both keys discarded.
fn import_legacy_identity(
    client: &TorClient<PreferredRuntime>,
    legacy_dir: &Path,
) -> Result<bool> {
    let nickname = ONION_NICKNAME.parse::<HsNickname>()?;
    let spec = HsIdKeypairSpecifier::new(nickname.clone());

    let keymgr = client.keymgr().map_err(|e| anyhow::anyhow!("{:?}", e))?;
    if keymgr.get::<HsIdKeypair>(&spec)?.is_some() {
        return Ok(false);
    }

    let key_file = legacy_dir.join("hs_ed25519_secret_key");
    if !key_file.exists() {
        log_info!("No legacy hidden service key to carry over");
        return Ok(true);
    }

    // C tor wrote this directory inside the app's sandbox with owner-only
    // permissions, so the default strict Mistrust check applies, exactly as it
    // does for Arti's own state directory on Android.
    let store = CTorServiceKeystore::from_path_and_mistrust(
        legacy_dir,
        &Mistrust::default(),
        KeystoreId::from_str("citrine-legacy")?,
        nickname,
    )
    .map_err(|e| anyhow::anyhow!("legacy hidden service dir unusable: {:?}", e))?;

    let legacy_keymgr = KeyMgrBuilder::default()
        .primary_store(Box::new(store))
        .build()
        .map_err(|_| anyhow::anyhow!("failed to build legacy keymgr"))?;

    let keypair: HsIdKeypair = legacy_keymgr.get(&spec)?.ok_or_else(|| {
        anyhow::anyhow!("legacy dir has no usable identity key")
    })?;

    let hsid = HsId::from(HsIdKey::from(&keypair));
    let address = hsid.display_unredacted().to_string();
    log_info!("Carrying over onion address {}", address);

    keymgr
        .insert(keypair, &spec, KeystoreSelector::Primary, false)
        .map_err(|e| anyhow::anyhow!("failed to import legacy key: {:?}", e))?;
    Ok(true)
}

/// Username and password a SOCKS client must present (RFC 1929). Fresh for every
/// listener, so other apps on the device can neither use Amber's Tor client nor
/// confirm that the port is it.
struct SocksCredentials {
    username: Vec<u8>,
    password: Vec<u8>,
}

/// Start the SOCKS5 proxy on the specified port, accepting only clients that
/// authenticate with `username` / `password`.
/// Can be called multiple times — stops any existing listener first.
#[no_mangle]
pub extern "C" fn Java_com_greenart7c3_citrine_tor_ArtiNative_startSocksProxy<'caller>(
    mut env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
    port: jint,
    username: JString<'caller>,
    password: JString<'caller>,
) -> jint {
    log_info!("Starting SOCKS proxy on port {}", port);

    // `None` for a failed read, as in initialize(): the policy's default.
    let credentials: Option<SocksCredentials> = env
        .with_env(|env| -> JniResult<Option<SocksCredentials>> {
            Ok(match (username.try_to_string(env), password.try_to_string(env)) {
                (Ok(u), Ok(p)) => Some(SocksCredentials { username: u.into_bytes(), password: p.into_bytes() }),
                _ => None,
            })
        })
        .resolve::<LogErrorAndDefault>();
    // An empty secret would let anyone in; refuse rather than run open.
    let credentials = match credentials {
        Some(c) if !c.username.is_empty() && !c.password.is_empty() && c.username.len() <= 255 && c.password.len() <= 255 => Arc::new(c),
        _ => {
            log_error!("Invalid SOCKS credentials");
            return -4;
        }
    };

    // Stop any existing SOCKS server first
    if let Some(handle) = SOCKS_TASK.lock().unwrap().take() {
        log_info!("Aborting previous SOCKS server task");
        handle.abort();
    }

    let client_guard = ARTI_CLIENT.lock().unwrap();
    let client = match client_guard.as_ref() {
        Some(c) => Arc::clone(c),
        None => {
            log_error!("Arti client not initialized — call initialize() first");
            return -1;
        }
    };
    drop(client_guard);

    let runtime_guard = TOKIO_RUNTIME.lock().unwrap();
    let runtime = match runtime_guard.as_ref() {
        Some(rt) => rt,
        None => {
            log_error!("Tokio runtime not initialized");
            return -2;
        }
    };

    let addr = format!("127.0.0.1:{}", port);

    let bind_result = runtime.block_on(async {
        tokio::net::TcpListener::bind(&addr).await
    });

    let listener = match bind_result {
        Ok(l) => {
            log_info!("SOCKS proxy bound to {}", addr);
            l
        }
        Err(e) => {
            log_error!("Failed to bind SOCKS proxy to {}: {:?}", addr, e);
            return -3;
        }
    };

    let handle = runtime.spawn(async move {
        log_info!("Sufficiently bootstrapped; system SOCKS now functional");
        let permits = Arc::new(tokio::sync::Semaphore::new(MAX_CONCURRENT_SOCKS_CONNECTIONS));

        loop {
            match listener.accept().await {
                Ok((stream, _peer_addr)) => {
                    let permit = match Arc::clone(&permits).try_acquire_owned() {
                        Ok(p) => p,
                        Err(_) => {
                            log_error!(
                                "SOCKS connection limit ({}) reached; dropping connection",
                                MAX_CONCURRENT_SOCKS_CONNECTIONS
                            );
                            drop(stream);
                            continue;
                        }
                    };
                    let client_clone = Arc::clone(&client);
                    let credentials = Arc::clone(&credentials);
                    let h = tokio::spawn(async move {
                        let _permit = permit;
                        if let Err(e) = handle_socks_connection(stream, client_clone, credentials).await {
                            log_error!("SOCKS connection error: {:?}", e);
                        }
                    });
                    let mut handlers = HANDLER_TASKS.lock().unwrap();
                    handlers.retain(|h| !h.is_finished());
                    handlers.push(h);
                }
                Err(e) => {
                    log_error!("Transient error accepting SOCKS connection (retrying): {:?}", e);
                    tokio::time::sleep(SOCKS_ACCEPT_RETRY_DELAY).await;
                }
            }
        }
    });

    *SOCKS_TASK.lock().unwrap() = Some(handle);
    log_info!("SOCKS proxy started on port {}", port);
    0
}

/// Handle a single SOCKS5 connection through Tor.
/// Maps an Arti connect failure onto the SOCKS5 reply code that means the same thing.
///
/// Why this matters: every failure used to be reported as 0x05 (connection refused), so a
/// domain that no longer exists, an exit that timed out, and a genuinely refused port were
/// indistinguishable to the client. Java's SOCKS client renders 0x05 as
/// `SocketException("SOCKS: Connection refused")`, so the whole failure taxonomy collapsed
/// into one opaque string and the caller could only apply its most generic retry policy.
/// Measured on a cold start: 639 of ~768 relay failures arrived this way.
///
/// The codes below are the ones Java surfaces with distinct messages, which is what lets the
/// caller tell "this relay is gone" from "this circuit had a bad minute":
///   0x01 general failure     -> "SOCKS server general failure"
///   0x02 not allowed         -> "SOCKS: Connection not allowed by ruleset"
///   0x03 network unreachable -> "SOCKS: Network unreachable"
///   0x04 host unreachable    -> "SOCKS: Host unreachable"
///   0x05 connection refused  -> "SOCKS: Connection refused"
///   0x06 TTL expired         -> "SOCKS: TTL expired"
///
/// Note on name-resolution failures: Arti documents `RemoteHostResolutionFailed` as
/// retryable, because an exit's resolver failing is not proof the name is dead. We still map
/// it to 0x04 rather than 0x01, because the caller's response to 0x04 is a bounded backoff,
/// not permanent condemnation — which *is* a retry, just a slower one. Probing the relays
/// that produced this error found 17 of 21 to be NXDOMAIN from a normal resolver, so the
/// conservative reading costs far more than it saves. `RemoteHostNotFound` (the unambiguous
/// case) maps to 0x04 too.
fn socks_reply_for(e: &arti_client::Error) -> u8 {
    use arti_client::ErrorKind::*;

    match e.kind() {
        // The name does not resolve, or the exit could not resolve it.
        RemoteHostNotFound | RemoteHostResolutionFailed => 0x04,
        // The host answered and said no. A real, specific refusal.
        RemoteConnectionRefused => 0x05,
        // The exit refuses this destination by policy; another exit may allow it.
        ExitPolicyRejected => 0x02,
        // No route from the exit.
        RemoteNetworkFailed => 0x03,
        // Timed out — transient by nature, at the exit or against our own threshold.
        ExitTimeout | RemoteNetworkTimeout => 0x06,
        // Anything else stays deliberately vague rather than being mislabelled.
        _ => 0x01,
    }
}

/// Compares without an early exit, so the time taken does not reveal how much of
/// a guess matched.
fn constant_time_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    a.iter().zip(b).fold(0u8, |acc, (x, y)| acc | (x ^ y)) == 0
}

/// Runs the SOCKS5 greeting and the RFC 1929 username/password exchange.
/// Only the username/password method is offered; a client that cannot do it,
/// or presents the wrong credentials, is refused before any Tor use.
async fn authenticate_socks_client(
    stream: &mut tokio::net::TcpStream,
    credentials: &SocksCredentials,
) -> Result<()> {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};

    // Greeting: VER, NMETHODS, METHODS...
    let mut header = [0u8; 2];
    stream.read_exact(&mut header).await?;
    if header[0] != 0x05 {
        return Err(anyhow::anyhow!("Unsupported SOCKS version: {}", header[0]));
    }
    let mut methods = vec![0u8; header[1] as usize];
    stream.read_exact(&mut methods).await?;
    if !methods.contains(&0x02) {
        stream.write_all(&[0x05, 0xFF]).await?;
        return Err(anyhow::anyhow!("SOCKS client did not offer username/password authentication"));
    }
    stream.write_all(&[0x05, 0x02]).await?;

    // RFC 1929: VER(1), ULEN, UNAME, PLEN, PASSWD
    let mut ver_ulen = [0u8; 2];
    stream.read_exact(&mut ver_ulen).await?;
    if ver_ulen[0] != 0x01 {
        stream.write_all(&[0x01, 0x01]).await?;
        return Err(anyhow::anyhow!("Unsupported SOCKS auth version: {}", ver_ulen[0]));
    }
    let mut username = vec![0u8; ver_ulen[1] as usize];
    stream.read_exact(&mut username).await?;
    let mut plen = [0u8; 1];
    stream.read_exact(&mut plen).await?;
    let mut password = vec![0u8; plen[0] as usize];
    stream.read_exact(&mut password).await?;

    // Both compared in full, so a wrong username takes as long as a wrong password.
    let username_ok = constant_time_eq(&username, &credentials.username);
    let password_ok = constant_time_eq(&password, &credentials.password);
    if !(username_ok & password_ok) {
        stream.write_all(&[0x01, 0x01]).await?;
        return Err(anyhow::anyhow!("SOCKS authentication failed"));
    }
    stream.write_all(&[0x01, 0x00]).await?;
    Ok(())
}

async fn authenticate_and_read_request(
    stream: &mut tokio::net::TcpStream,
    credentials: &SocksCredentials,
    timeout: std::time::Duration,
) -> Result<(String, u16)> {
    tokio::time::timeout(timeout, async {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};

        authenticate_socks_client(stream, credentials).await?;

        let mut buf = [0u8; 512];
        let n = stream.read(&mut buf).await?;
        if n < 10 {
            return Err(anyhow::anyhow!("Invalid SOCKS request"));
        }

        let version = buf[0];
        let cmd = buf[1];
        let atyp = buf[3];

        if version != 0x05 {
            return Err(anyhow::anyhow!("Unsupported SOCKS version: {}", version));
        }

        if cmd != 0x01 {
            stream.write_all(&[0x05, 0x07, 0x00, 0x01, 0, 0, 0, 0, 0, 0]).await?;
            return Err(anyhow::anyhow!("Unsupported SOCKS command: {}", cmd));
        }

        match atyp {
            0x01 => {
                let ip = format!("{}.{}.{}.{}", buf[4], buf[5], buf[6], buf[7]);
                let port = u16::from_be_bytes([buf[8], buf[9]]);
                Ok((ip, port))
            }
            0x03 => {
                let len = buf[4] as usize;
                if n < 5 + len + 2 {
                    return Err(anyhow::anyhow!("Invalid domain name length"));
                }
                let domain = String::from_utf8_lossy(&buf[5..5 + len]).to_string();
                let port = u16::from_be_bytes([buf[5 + len], buf[5 + len + 1]]);
                Ok((domain, port))
            }
            0x04 => {
                if n < 22 {
                    stream.write_all(&[0x05, 0x01, 0x00, 0x01, 0, 0, 0, 0, 0, 0]).await?;
                    return Err(anyhow::anyhow!("Truncated IPv6 request"));
                }
                let ip = format!(
                    "{:02x}{:02x}:{:02x}{:02x}:{:02x}{:02x}:{:02x}{:02x}:{:02x}{:02x}:{:02x}{:02x}:{:02x}{:02x}:{:02x}{:02x}",
                    buf[4], buf[5], buf[6], buf[7], buf[8], buf[9], buf[10], buf[11],
                    buf[12], buf[13], buf[14], buf[15], buf[16], buf[17], buf[18], buf[19]
                );
                let port = u16::from_be_bytes([buf[20], buf[21]]);
                Ok((ip, port))
            }
            _ => {
                stream.write_all(&[0x05, 0x08, 0x00, 0x01, 0, 0, 0, 0, 0, 0]).await?;
                Err(anyhow::anyhow!("Unsupported address type: {}", atyp))
            }
        }
    })
    .await
    .map_err(|_| anyhow::anyhow!("SOCKS handshake timed out"))?
}

async fn handle_socks_connection(
    mut stream: tokio::net::TcpStream,
    client: Arc<TorClient<PreferredRuntime>>,
    credentials: Arc<SocksCredentials>,
) -> Result<()> {
    use tokio::io::AsyncWriteExt;

    let (target_host, target_port) =
        authenticate_and_read_request(&mut stream, &credentials, SOCKS_HANDSHAKE_TIMEOUT).await?;

    let tor_stream = match client.connect((target_host.as_str(), target_port)).await {
        Ok(s) => s,
        Err(e) => {
            let reply = socks_reply_for(&e);
            log_error!(
                "Failed to connect through Tor to {}:{}: kind={:?} socks_reply=0x{:02x} {:?}",
                target_host, target_port, e.kind(), reply, e
            );
            stream.write_all(&[0x05, reply, 0x00, 0x01, 0, 0, 0, 0, 0, 0]).await?;
            return Err(e.into());
        }
    };

    // SOCKS5 success
    stream.write_all(&[0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0]).await?;

    // Bidirectional forwarding
    let (mut client_read, mut client_write) = stream.split();
    let (mut tor_read, mut tor_write) = tor_stream.split();

    tokio::select! {
        r = tokio::io::copy(&mut client_read, &mut tor_write) => {
            if let Err(ref e) = r { log_error!("Client->Tor error: {:?}", e); }
        }
        r = tokio::io::copy(&mut tor_read, &mut client_write) => {
            if let Err(ref e) = r { log_error!("Tor->Client error: {:?}", e); }
        }
    };

    Ok(())
}

/// Stop the SOCKS proxy listener. The TorClient stays alive.
#[no_mangle]
pub extern "C" fn Java_com_greenart7c3_citrine_tor_ArtiNative_stopSocksProxy(
    _env: EnvUnowned,
    _class: JClass,
) -> jint {
    log_info!("Stopping SOCKS proxy...");

    if let Some(handle) = SOCKS_TASK.lock().unwrap().take() {
        handle.abort();
    }

    let rt_handle = TOKIO_RUNTIME
        .lock()
        .unwrap()
        .as_ref()
        .map(|rt| rt.handle().clone());
    if let Some(rh) = rt_handle {
        rh.block_on(async {
            tokio::time::sleep(tokio::time::Duration::from_millis(100)).await;
        });
    }

    // NOTE: TorClient is NOT destroyed — it persists for reuse.

    log_info!("SOCKS proxy stopped");
    0
}

/// Launch the relay's onion service, forwarding its virtual port to
/// 127.0.0.1:[target_port] where the WebSocket server listens.
///
/// Can be called repeatedly: a running service is torn down first and
/// relaunched with the new target port. The identity key is read from (or
/// generated into) the client keystore, so the .onion address survives
/// restarts; read it with [getOnionHostname].
///
/// @return 0 on success, negative on error (-1: no client, -2: no runtime,
/// -5: bad config, -6: launch failed).
#[no_mangle]
pub extern "C" fn Java_com_greenart7c3_citrine_tor_ArtiNative_startOnionService<'caller>(
    _env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
    virtual_port: jint,
    target_port: jint,
) -> jint {
    log_info!(
        "Starting onion service (virtual {} -> local {})",
        virtual_port,
        target_port
    );

    let client_guard = ARTI_CLIENT.lock().unwrap();
    let client = match client_guard.as_ref() {
        Some(c) => Arc::clone(c),
        None => {
            log_error!("Arti client not initialized — call initialize() first");
            return -1;
        }
    };
    drop(client_guard);

    let runtime_guard = TOKIO_RUNTIME.lock().unwrap();
    let runtime = match runtime_guard.as_ref() {
        Some(rt) => rt,
        None => {
            log_error!("Tokio runtime not initialized");
            return -2;
        }
    };

    let nickname: HsNickname = match ONION_NICKNAME.parse() {
        Ok(n) => n,
        Err(e) => {
            log_error!("Invalid onion service nickname: {:?}", e);
            return -5;
        }
    };

    let svc_config = match build_onion_service_config(nickname) {
        Ok(c) => c,
        Err(e) => {
            log_error!("Failed to build onion service config: {:?}", e);
            return -5;
        }
    };

    let virtual_port = virtual_port as u16;
    let target_port = target_port as u16;

    let outcome: jint = runtime.block_on(async {
        // A previous service (relay restart with a new target port) must be
        // gone before relaunching: its shutdown tasks release the nickname's
        // state lock asynchronously, so failures here are retried briefly.
        if let Some(handle) = ONION_TASK.lock().unwrap().take() {
            handle.abort();
        }
        let _ = RUNNING_ONION.lock().unwrap().take();

        // launch_onion_service bootstraps the client on demand: the service
        // cannot build its descriptor before the directory consensus is in.
        let mut attempts = 0u8;
        let (service, rend_requests) = loop {
            attempts += 1;
            match client.launch_onion_service(svc_config.clone()) {
                Ok(Some(pair)) => break pair,
                Ok(None) => {
                    log_error!("Onion service disabled in config");
                    return -6;
                }
                Err(e) if attempts >= 3 => {
                    log_error!("Failed to launch onion service after {} attempts: {:?}", attempts, e);
                    return -6;
                }
                Err(e) => {
                    log_error!("Onion service launch failed (attempt {}/3): {:?}", attempts, e);
                }
            }
            tokio::time::sleep(tokio::time::Duration::from_millis(500)).await;
        };

        let handle = runtime.spawn(async move {
            // Per-stream work runs in its own task, bounded by a semaphore so
            // remote onion clients cannot exhaust local file descriptors or tasks.
            let permits = Arc::new(tokio::sync::Semaphore::new(MAX_CONCURRENT_ONION_STREAMS));
            let mut stream_requests = handle_rend_requests(rend_requests);
            while let Some(request) = stream_requests.next().await {
                let permit = match Arc::clone(&permits).try_acquire_owned() {
                    Ok(p) => p,
                    Err(_) => {
                        log_error!(
                            "Onion service stream limit ({}) reached; rejecting stream",
                            MAX_CONCURRENT_ONION_STREAMS
                        );
                        let end = End::new_with_reason(EndReason::RESOURCELIMIT);
                        let _ = request.reject(end).await;
                        continue;
                    }
                };
                let h = tokio::spawn(async move {
                    let _permit = permit;
                    if let Err(e) = handle_onion_stream(request, virtual_port, target_port).await {
                        log_error!("Onion service stream error: {:?}", e);
                    }
                });
                let mut handlers = HANDLER_TASKS.lock().unwrap();
                handlers.retain(|h| !h.is_finished());
                handlers.push(h);
            }
            log_info!("Onion service request stream ended");
        });

        if let Some(previous) = ONION_TASK.lock().unwrap().replace(handle) {
            previous.abort();
        }
        *RUNNING_ONION.lock().unwrap() = Some(service);
        0
    });

    if outcome == 0 {
        log_info!("Onion service launched");
    }
    outcome
}

fn build_onion_service_config(
    nickname: HsNickname,
) -> std::result::Result<arti_client::config::onion_service::OnionServiceConfig, tor_config::ConfigBuildError> {
    OnionServiceConfigBuilder::default()
        .nickname(nickname)
        .max_concurrent_streams_per_circuit(ONION_MAX_STREAMS_PER_CIRCUIT)
        .build()
}

/// Forwards one onion service stream request to the local relay port.
///
/// Only BEGIN cells for the published virtual port are accepted — like the C
/// tor daemon did. Anything else (BEGIN for another port, BEGIN DIR, ...) is
/// rejected with DONE, so Citrine is not distinguishable from a C tor hidden
/// service by how it answers malformed requests.
async fn handle_onion_stream(
    request: StreamRequest,
    virtual_port: u16,
    target_port: u16,
) -> Result<()> {
    let begin_port = match request.request() {
        IncomingStreamRequest::Begin(begin) => Some(begin.port()),
        other => {
            log_error!("Rejecting onion service request: {:?}", other);
            None
        }
    };
    let request = match begin_port {
        Some(port) if port == virtual_port => request,
        _ => {
            let end = End::new_with_reason(EndReason::DONE);
            let _ = request.reject(end).await;
            return Ok(());
        }
    };

    let mut local_stream = match tokio::time::timeout(
        ONION_LOCAL_CONNECT_TIMEOUT,
        tokio::net::TcpStream::connect(("127.0.0.1", target_port)),
    )
    .await
    {
        Ok(Ok(s)) => s,
        Ok(Err(e)) => {
            let end = End::new_with_reason(EndReason::DONE);
            let _ = request.reject(end).await;
            return Err(anyhow::anyhow!(
                "Local relay connect to 127.0.0.1:{} failed: {}",
                target_port,
                e
            ));
        }
        Err(_) => {
            let end = End::new_with_reason(EndReason::TIMEOUT);
            let _ = request.reject(end).await;
            return Err(anyhow::anyhow!(
                "Local relay connect to 127.0.0.1:{} timed out",
                target_port
            ));
        }
    };

    let tor_stream = request
        .accept(Connected::new_empty())
        .await
        .map_err(|e| anyhow::anyhow!("Accept failed: {:?}", e))?;

    let (mut local_read, mut local_write) = local_stream.split();
    let (mut tor_read, mut tor_write) = tor_stream.split();

    tokio::select! {
        r = tokio::io::copy(&mut local_read, &mut tor_write) => {
            if let Err(ref e) = r { log_error!("Local->Tor error: {:?}", e); }
        }
        r = tokio::io::copy(&mut tor_read, &mut local_write) => {
            if let Err(ref e) = r { log_error!("Tor->Local error: {:?}", e); }
        }
    };

    Ok(())
}

/// The .onion address of the relay's onion service (e.g. "<56 chars>.onion"),
/// from the identity key in the client keystore; empty while no such key
/// exists yet (it is generated shortly after launch, and again on every
/// process lifetime once cached).
#[no_mangle]
pub extern "C" fn Java_com_greenart7c3_citrine_tor_ArtiNative_getOnionHostname<'caller>(
    mut env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
) -> JString<'caller> {
    env.with_env(|env| -> JniResult<JString<'caller>> {
        let hostname = onion_hostname().unwrap_or_default();
        env.new_string(hostname)
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

/// Reads the service's identity key from the client keystore and renders it
/// as a v3 onion address. `None` without a client, keystore or key.
fn onion_hostname() -> Option<String> {
    let client = Arc::clone(ARTI_CLIENT.lock().unwrap().as_ref()?);
    let keymgr = client.keymgr().ok()?;
    let nickname = ONION_NICKNAME.parse::<HsNickname>().ok()?;
    let keypair: HsIdKeypair = keymgr.get(&HsIdKeypairSpecifier::new(nickname)).ok()??;
    let hsid = HsId::from(HsIdKey::from(&keypair));
    let address = hsid.display_unredacted().to_string();
    Some(address)
}

/// Stop the onion service: the rendezvous loop and the service handle are
/// dropped, which takes down the introduction points and descriptor uploads.
/// The TorClient stays alive.
#[no_mangle]
pub extern "C" fn Java_com_greenart7c3_citrine_tor_ArtiNative_stopOnionService(
    _env: EnvUnowned,
    _class: JClass,
) -> jint {
    log_info!("Stopping onion service...");

    if let Some(handle) = ONION_TASK.lock().unwrap().take() {
        handle.abort();
    }
    let _ = RUNNING_ONION.lock().unwrap().take();

    log_info!("Onion service stopped");
    0
}

/// Directory-download progress in permille (0..1000), or -1 when there is no client.
///
/// Lets Kotlin tell a slow download from a stalled one. A timeout cannot: measured cold downloads
/// ran 12.6-34.4s on the same hardware and network, so any fixed patience is either short enough to
/// kill healthy ones or long enough to sit on a dead one. Forward progress separates them exactly.
///
/// Deliberately does NOT surface `BootstrapStatus::blocked()`. Arti documents it as best-effort and
/// warns it "may declare that Arti is stuck for reasons that are incorrect; or it may declare that
/// the client is not stuck when in fact no progress is being made" — acting on that would trade a
/// measurable signal for a guess.
#[no_mangle]
pub extern "C" fn Java_com_greenart7c3_citrine_tor_ArtiNative_bootstrapProgressPermille(
    _env: EnvUnowned,
    _class: JClass,
) -> jint {
    match ARTI_CLIENT.lock().unwrap().as_ref() {
        Some(client) => (client.bootstrap_status().as_frac() * 1000.0).clamp(0.0, 1000.0) as jint,
        None => -1,
    }
}

/// Live readiness: 1 = ready for traffic, 0 = not yet, -1 = no client at all.
///
/// Asks Arti itself (`bootstrap_status().ready_for_traffic()`, a cheap borrow-and-clone of a small
/// struct) rather than latching the outcome of the one background `bootstrap()` call. That call can
/// fail while the client stays perfectly usable — with OnDemand the next stream just retries — so a
/// latched failure would report "not bootstrapped" forever against a Tor that actually works,
/// leaving the UI wrong and the exit-rotation self-heal disabled.
#[no_mangle]
pub extern "C" fn Java_com_greenart7c3_citrine_tor_ArtiNative_isBootstrapped(
    _env: EnvUnowned,
    _class: JClass,
) -> jint {
    match ARTI_CLIENT.lock().unwrap().as_ref() {
        Some(client) => {
            if client.bootstrap_status().ready_for_traffic() {
                1
            } else {
                0
            }
        }
        None => -1,
    }
}

/// Put the TorClient into soft dormancy (`dormant != 0`) or wake it back to normal
/// operation (`dormant == 0`). Soft dormancy pauses periodic background tasks
/// (preemptive circuits, directory refreshes) and disables channel padding while the
/// relay is stopped, without throwing away the bootstrapped client across quick restarts.
#[no_mangle]
pub extern "C" fn Java_com_greenart7c3_citrine_tor_ArtiNative_setDormant(
    _env: EnvUnowned,
    _class: JClass,
    dormant: jint,
) -> jint {
    let mode = if dormant != 0 {
        DormantMode::Soft
    } else {
        DormantMode::Normal
    };
    match ARTI_CLIENT.lock().unwrap().as_ref() {
        Some(client) => {
            client.set_dormant(mode);
            log_info!("Arti dormant mode set to {:?}", mode);
            0
        }
        None => -1,
    }
}

/// Destroy the TorClient — used by self-heal paths in Kotlin when Tor is
/// stuck and the in-memory state (guards, circuits) needs to be rebuilt
/// from scratch. Aborts the SOCKS listener and all in-flight per-connection
/// handlers, then drops the static Arc so Arti's state file lock can be
/// released. The next call to [initialize] will create a fresh TorClient
/// (and re-bootstrap).
#[no_mangle]
pub extern "C" fn Java_com_greenart7c3_citrine_tor_ArtiNative_destroy(
    _env: EnvUnowned,
    _class: JClass,
) -> jint {
    log_info!("Destroying Arti client");

    // Clone the runtime handle and release the TOKIO_RUNTIME mutex immediately —
    // we will hold it for ~500ms below, and other JNI calls that need the runtime
    // (e.g. a Kotlin start() racing with us) would otherwise block on this mutex.
    let rt_handle = TOKIO_RUNTIME
        .lock()
        .unwrap()
        .as_ref()
        .map(|rt| rt.handle().clone());

    // Abort the listener and wait for it to actually terminate before draining
    // HANDLER_TASKS. The accept loop has no .await between `accept` and
    // `HANDLER_TASKS.push(h)`, so abort() alone is racy: a handler can be spawned
    // and pushed AFTER our drain. Awaiting the JoinHandle (with timeout) closes
    // that window — no new handlers can be pushed once the listener task is gone.
    let socks_handle = SOCKS_TASK.lock().unwrap().take();
    if let (Some(h), Some(rh)) = (socks_handle, rt_handle.as_ref()) {
        h.abort();
        rh.block_on(async {
            let _ = tokio::time::timeout(tokio::time::Duration::from_secs(1), h).await;
        });
    }

    // The onion service holds rendezvous circuits and per-stream handler tasks;
    // tear it down alongside the SOCKS listener.
    if let Some(h) = ONION_TASK.lock().unwrap().take() {
        h.abort();
    }
    let _ = RUNNING_ONION.lock().unwrap().take();

    // The background directory download holds an Arc<TorClient> too, for as long as it runs —
    // which on a dead network is indefinitely. Abort it with the handlers or the state file lock
    // outlives this destroy() and the next initialize() cannot take it.
    if let Some(h) = BOOTSTRAP_TASK.lock().unwrap().take() {
        h.abort();
    }

    // Abort all in-flight handlers — each holds an Arc<TorClient> clone, and
    // the client cannot drop (state file lock cannot release) while any clone
    // is alive.
    let handlers = std::mem::take(&mut *HANDLER_TASKS.lock().unwrap());
    for h in &handlers {
        h.abort();
    }
    drop(handlers);

    // Give tokio a moment to actually cancel and drop the task frames so the
    // handler Arcs are released before we drop our static one.
    if let Some(rh) = rt_handle {
        rh.block_on(async {
            tokio::time::sleep(tokio::time::Duration::from_millis(500)).await;
        });
    }

    // Drop the static Arc. If any handler is still holding a clone, the TorClient stays alive
    // until that handler finishes — in which case the next initialize() fails and Kotlin leaves
    // status Connecting for TorManager's startup retries to try again. (It does not wipe the Arti
    // data inline: that would turn a transient failure into a lost guard sample and consensus.)
    let _ = ARTI_CLIENT.lock().unwrap().take();

    log_info!("Arti client destroyed");
    0
}
#[cfg(test)]
mod tests {
    use super::*;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};

    fn credentials() -> SocksCredentials {
        SocksCredentials { username: b"user".to_vec(), password: b"secret".to_vec() }
    }

    /// Runs the server side on one end of a loopback pair and `client` on the other;
    /// returns whether the server accepted, plus every byte it wrote back.
    async fn handshake(client_bytes: Vec<u8>) -> (bool, Vec<u8>) {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let server = tokio::spawn(async move {
            let (mut stream, _) = listener.accept().await.unwrap();
            authenticate_socks_client(&mut stream, &credentials()).await.is_ok()
        });
        let mut client = tokio::net::TcpStream::connect(addr).await.unwrap();
        client.write_all(&client_bytes).await.unwrap();
        let accepted = server.await.unwrap();
        let mut reply = Vec::new();
        client.read_to_end(&mut reply).await.unwrap();
        (accepted, reply)
    }

    fn auth_request(username: &[u8], password: &[u8]) -> Vec<u8> {
        let mut bytes = vec![0x05, 0x02, 0x00, 0x02, 0x01, username.len() as u8];
        bytes.extend_from_slice(username);
        bytes.push(password.len() as u8);
        bytes.extend_from_slice(password);
        bytes
    }

    #[tokio::test]
    async fn correct_credentials_are_accepted() {
        let (accepted, reply) = handshake(auth_request(b"user", b"secret")).await;
        assert!(accepted);
        assert_eq!(reply, vec![0x05, 0x02, 0x01, 0x00]);
    }

    #[tokio::test]
    async fn wrong_password_is_refused() {
        let (accepted, reply) = handshake(auth_request(b"user", b"guess")).await;
        assert!(!accepted);
        assert_eq!(reply, vec![0x05, 0x02, 0x01, 0x01]);
    }

    #[tokio::test]
    async fn wrong_username_is_refused() {
        let (accepted, reply) = handshake(auth_request(b"other", b"secret")).await;
        assert!(!accepted);
        assert_eq!(reply, vec![0x05, 0x02, 0x01, 0x01]);
    }

    #[tokio::test]
    async fn client_without_password_auth_is_refused() {
        // The pre-auth behavior: offer only "no authentication".
        let (accepted, reply) = handshake(vec![0x05, 0x01, 0x00]).await;
        assert!(!accepted);
        assert_eq!(reply, vec![0x05, 0xFF]);
    }

    #[test]
    fn constant_time_eq_compares_whole_values() {
        assert!(constant_time_eq(b"secret", b"secret"));
        assert!(!constant_time_eq(b"secret", b"secreT"));
        assert!(!constant_time_eq(b"secret", b"secret2"));
        assert!(!constant_time_eq(b"", b"x"));
    }

    #[test]
    fn mobile_tor_config_builds_cleanly() {
        use arti_client::config::circ::{CircMgrConfig, PreemptiveCircuitConfig};

        let base = std::env::temp_dir().join("citrine_arti_config_test");
        let config = build_tor_config(base.join("state"), base.join("cache"))
            .expect("mobile TorClientConfig should build cleanly");
        let mut expected_preemptive = PreemptiveCircuitConfig::builder();
        expected_preemptive
            .disable_at_threshold(0)
            .min_exit_circs_for_port(0)
            .set_initial_predicted_ports(vec![]);
        assert_eq!(
            config.preemptive_circuits(),
            &expected_preemptive.build().unwrap(),
            "preemptive exit circuits should be disabled to avoid idle circuit churn"
        );
    }

    #[tokio::test]
    async fn slow_preauth_client_times_out_before_tor_use() {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let server = tokio::spawn(async move {
            let (mut stream, _) = listener.accept().await.unwrap();
            authenticate_and_read_request(
                &mut stream,
                &credentials(),
                std::time::Duration::from_millis(50),
            )
            .await
        });
        let _idle_client = tokio::net::TcpStream::connect(addr).await.unwrap();
        let res = server.await.unwrap();
        assert!(res.is_err());
        assert!(res.unwrap_err().to_string().contains("timed out"));
    }

    #[test]
    fn onion_service_config_builds_with_stream_cap() {
        let nickname: HsNickname = ONION_NICKNAME.parse().unwrap();
        let cfg = build_onion_service_config(nickname)
            .expect("onion service config with stream cap should build cleanly");
        assert_eq!(*cfg.max_concurrent_streams_per_circuit(), ONION_MAX_STREAMS_PER_CIRCUIT);
    }
}

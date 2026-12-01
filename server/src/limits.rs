//! Limits on the device API (design 22 §3.1, QA High 2), on both listeners. Two key kinds:
//!
//! - **A valid token** (the device): a bucket of [TOKEN_BURST] requests refilling at
//!   [TOKEN_REFILL_PER_SEC], and in-flight caps - [LONG_IN_FLIGHT] for file downloads,
//!   [GENERAL_IN_FLIGHT] for the rest (the SSE stream is bounded by its own cap instead), while `policy`, `status`,
//!   `command-result` and `command-receipt` are always admitted (the bucket still applies), so a ring, a lock or a
//!   wipe's receipt never waits behind downloads.
//! - **A client IP** (`net::limit_key`: IPv4 address, IPv6 /56), counted only for failed requests -
//!   a bad or missing token, a typed-shaped enrollment code that didn't match: [IP_FAILURES] in
//!   [IP_WINDOW] get 429 for [IP_BLOCK]. **A valid token never touches this bucket**, so a
//!   carrier-CGNAT neighbour, or every client looking like the Docker gateway, can't lock a phone
//!   out.
//!
//! There is no global bucket before auth (one internet host could otherwise starve every phone);
//! [UNAUTHENTICATED_IN_FLIGHT] is a memory guard for requests without a valid token only - a phone
//! with one never waits behind it (QA 22 M2). Every map is capped at [MAX_KEYS] keys, the
//! oldest dropped first. Nothing here touches the database.

use std::collections::{HashMap, VecDeque};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use chrono::{DateTime, Utc};

pub const TOKEN_BURST: f64 = 600.0;
pub const TOKEN_REFILL_PER_SEC: f64 = 2.0;
pub const GENERAL_IN_FLIGHT: u32 = 8;
pub const LONG_IN_FLIGHT: u32 = 4;
pub const IP_FAILURES: u32 = 30;
pub const IP_WINDOW: Duration = Duration::from_secs(10 * 60);
pub const IP_BLOCK: Duration = Duration::from_secs(10 * 60);
/// Requests without a valid token (enroll, bad or missing tokens) in flight at once, both listeners
/// together: a memory guard. A valid token never counts here (QA 22 M2).
pub const UNAUTHENTICATED_IN_FLIGHT: usize = 64;
pub const MAX_KEYS: usize = 10_000;
/// Device request bodies (status reports, DNS events, crash reports are far smaller).
pub const DEVICE_BODY_LIMIT: usize = 512 * 1024;
/// Non-streaming device requests get this long to answer.
pub const REQUEST_TIMEOUT: Duration = Duration::from_secs(30);
/// Public client IPs remembered per device for the device page.
pub const LAST_IPS: usize = 5;

/// What kind of device request this is, by path.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum RouteClass {
    /// `policy`, `status`, `command-result`, `command-receipt`: never refused for being in flight.
    Always,
    /// The SSE stream: no in-flight slot and no timeout. `CommandStreams` bounds it (2 per phone, a
    /// third closes the oldest), so a phone that changed networks while downloading never gets
    /// 429 for its new stream while half-open old ones still count (QA 22 Low 3).
    Stream,
    /// File downloads (APKs, music files): their own cap, and no timeout.
    Long,
    General,
}

pub fn route_class(path: &str) -> RouteClass {
    match path {
        "/api/devices/policy"
        | "/api/devices/status"
        | "/api/devices/command-result"
        | "/api/devices/command-receipt" => RouteClass::Always,
        "/api/devices/commands/stream" => RouteClass::Stream,
        _ if (path.starts_with("/api/devices/apps/") && path.ends_with("/download"))
            || path.starts_with("/api/devices/music/files/")
            // Design 154 §3.5: a keyboard dictionary, streamed through.
            || path.starts_with("/api/devices/keyboard/dictionaries/") =>
        {
            RouteClass::Long
        }
        _ => RouteClass::General,
    }
}

/// One phone's last access as kept: the public IPs once, as a deque ([LastAccess] is built from
/// it on read).
struct Access {
    at: DateTime<Utc>,
    via: Via,
    public_ips: VecDeque<String>,
}

/// Why a request was refused: 429 with `Retry-After` (seconds).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Refused {
    pub retry_after_secs: u64,
}

struct Bucket {
    tokens: f64,
    last: Instant,
}

#[derive(Default, Clone, Copy)]
struct InFlight {
    general: u32,
    long: u32,
}

struct IpFailures {
    window_start: Instant,
    count: u32,
    blocked_until: Option<Instant>,
}

/// How a phone last reached this server, for the device page (§3.1 "last access").
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct LastAccess {
    pub at: DateTime<Utc>,
    pub via: Via,
    /// The last [LAST_IPS] distinct public client IPs, newest first.
    pub public_ips: Vec<String>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Via {
    Tailnet,
    Loopback,
    Public,
}

pub struct Limits {
    buckets: Mutex<HashMap<i64, Bucket>>,
    in_flight: Mutex<HashMap<i64, InFlight>>,
    ip_failures: Mutex<HashMap<String, IpFailures>>,
    last_access: Mutex<HashMap<i64, Access>>,
    /// In flight at once for requests without a valid token (enroll, bad tokens) - a memory
    /// guard that a phone with a valid token never waits behind (QA 22 M2).
    unauthenticated: Arc<tokio::sync::Semaphore>,
    exposure: ExposureWatch,
}

impl Default for Limits {
    fn default() -> Self {
        Limits {
            buckets: Default::default(),
            in_flight: Default::default(),
            ip_failures: Default::default(),
            last_access: Default::default(),
            unauthenticated: Arc::new(tokio::sync::Semaphore::new(UNAUTHENTICATED_IN_FLIGHT)),
            exposure: Default::default(),
        }
    }
}

impl Limits {
    /// One request from a device with a valid token: refused when its bucket is empty.
    pub fn take_token(&self, device_id: i64) -> Result<(), Refused> {
        self.take_token_at(device_id, Instant::now())
    }

    fn take_token_at(&self, device_id: i64, now: Instant) -> Result<(), Refused> {
        let mut buckets = self.buckets.lock().unwrap_or_else(|e| e.into_inner());
        if buckets.len() >= MAX_KEYS && !buckets.contains_key(&device_id) {
            evict_oldest(&mut buckets, |bucket| bucket.last);
        }
        let bucket = buckets.entry(device_id).or_insert(Bucket {
            tokens: TOKEN_BURST,
            last: now,
        });
        let elapsed = now.saturating_duration_since(bucket.last).as_secs_f64();
        bucket.tokens = (bucket.tokens + elapsed * TOKEN_REFILL_PER_SEC).min(TOKEN_BURST);
        bucket.last = now;
        if bucket.tokens >= 1.0 {
            bucket.tokens -= 1.0;
            Ok(())
        } else {
            let wait = ((1.0 - bucket.tokens) / TOKEN_REFILL_PER_SEC).ceil() as u64;
            Err(Refused {
                retry_after_secs: wait.max(1),
            })
        }
    }

    /// A slot for one request of `class` from a device; the permit frees it when dropped (the
    /// response body finished). `Always` requests get a permit that counts nothing.
    pub fn enter(self: &Arc<Self>, device_id: i64, class: RouteClass) -> Result<Permit, Refused> {
        if matches!(class, RouteClass::Always | RouteClass::Stream) {
            return Ok(Permit {
                limits: None,
                device_id,
                class,
            });
        }
        let mut in_flight = self.in_flight.lock().unwrap_or_else(|e| e.into_inner());
        let entry = in_flight.entry(device_id).or_default();
        let (count, cap) = match class {
            RouteClass::Long => (&mut entry.long, LONG_IN_FLIGHT),
            _ => (&mut entry.general, GENERAL_IN_FLIGHT),
        };
        if *count >= cap {
            return Err(Refused {
                retry_after_secs: if class == RouteClass::Long { 30 } else { 2 },
            });
        }
        *count += 1;
        Ok(Permit {
            limits: Some(Arc::clone(self)),
            device_id,
            class,
        })
    }

    fn leave(&self, device_id: i64, class: RouteClass) {
        let mut in_flight = self.in_flight.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(entry) = in_flight.get_mut(&device_id) {
            match class {
                RouteClass::Long => entry.long = entry.long.saturating_sub(1),
                _ => entry.general = entry.general.saturating_sub(1),
            }
            if entry.long == 0 && entry.general == 0 {
                in_flight.remove(&device_id);
            }
        }
    }

    /// Whether failed requests from this client are refused right now (429, not 401).
    pub fn ip_blocked(&self, key: &str) -> Option<Refused> {
        self.ip_blocked_at(key, Instant::now())
    }

    fn ip_blocked_at(&self, key: &str, now: Instant) -> Option<Refused> {
        let failures = self.ip_failures.lock().unwrap_or_else(|e| e.into_inner());
        let until = failures.get(key)?.blocked_until?;
        (until > now).then(|| Refused {
            retry_after_secs: (until.duration_since(now).as_secs_f64().ceil() as u64).max(1),
        })
    }

    /// Counts one failed request from this client. `true` when that blocks it.
    pub fn ip_failed(&self, key: &str) -> bool {
        self.ip_failed_at(key, Instant::now())
    }

    fn ip_failed_at(&self, key: &str, now: Instant) -> bool {
        let mut failures = self.ip_failures.lock().unwrap_or_else(|e| e.into_inner());
        if failures.len() >= MAX_KEYS && !failures.contains_key(key) {
            evict_oldest(&mut failures, |f| f.window_start);
        }
        let entry = failures.entry(key.to_string()).or_insert(IpFailures {
            window_start: now,
            count: 0,
            blocked_until: None,
        });
        if entry.blocked_until.is_some_and(|until| until <= now) {
            entry.blocked_until = None;
            entry.count = 0;
            entry.window_start = now;
        }
        if now.saturating_duration_since(entry.window_start) >= IP_WINDOW {
            entry.window_start = now;
            entry.count = 0;
        }
        entry.count += 1;
        if entry.count >= IP_FAILURES && entry.blocked_until.is_none() {
            entry.blocked_until = Some(now + IP_BLOCK);
            return true;
        }
        false
    }

    /// The guard over device requests without a valid token (both listeners).
    pub fn unauthenticated(&self) -> Arc<tokio::sync::Semaphore> {
        Arc::clone(&self.unauthenticated)
    }

    /// Notes a phone's authenticated request from `client` (`peer` is the TCP peer).
    pub fn record_access(&self, device_id: i64, client: &crate::net::Client) {
        let via = match client.ip {
            Some(ip) if crate::net::is_tailnet(ip) => Via::Tailnet,
            Some(ip) if crate::net::is_loopback(ip) => Via::Loopback,
            _ => Via::Public,
        };
        let mut access = self.last_access.lock().unwrap_or_else(|e| e.into_inner());
        if access.len() >= MAX_KEYS && !access.contains_key(&device_id) {
            evict_oldest(&mut access, |entry| entry.at);
        }
        let entry = access.entry(device_id).or_insert_with(|| Access {
            at: Utc::now(),
            via,
            public_ips: VecDeque::new(),
        });
        entry.at = Utc::now();
        entry.via = via;
        if via == Via::Public {
            let ip = client.describe();
            entry.public_ips.retain(|known| *known != ip);
            entry.public_ips.push_front(ip);
            entry.public_ips.truncate(LAST_IPS);
        }
    }

    pub fn last_access(&self, device_id: i64) -> Option<LastAccess> {
        self.last_access
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .get(&device_id)
            .map(|entry| LastAccess {
                at: entry.at,
                via: entry.via,
                public_ips: entry.public_ips.iter().cloned().collect(),
            })
    }

    pub fn forget_device(&self, device_id: i64) {
        self.buckets
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .remove(&device_id);
        self.last_access
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .remove(&device_id);
    }

    /// Notes an untrusted peer that sent `X-Forwarded-For` (any device request).
    pub fn observe_peer(&self, client: &crate::net::Client) {
        self.exposure.observe_untrusted_forward(client);
    }

    /// The exposure warning, if any (startup log, the Connection page).
    pub fn exposure_warning(&self) -> Option<String> {
        self.exposure.warning()
    }
}

impl Via {
    /// About This Phone's "Network" value (design 31 §3.2; it replaces the Access card's "Last
    /// access" sentence).
    pub fn label(self, lang: crate::i18n::Lang) -> &'static str {
        crate::i18n::t(
            lang,
            match self {
                Via::Tailnet => "device.about.via.tailnet",
                Via::Loopback => "device.about.via.loopback",
                Via::Public => "device.about.via.public",
            },
        )
    }
}

impl LastAccess {
    /// The ⓘ under the "Network" row: the outside addresses, or why it says "This machine".
    pub fn detail(&self, lang: crate::i18n::Lang) -> Option<String> {
        if !self.public_ips.is_empty() {
            return Some(crate::i18n::t_params(
                lang,
                "device.about.via.public_sub",
                &[("addresses", &self.public_ips.join(", "))],
            ));
        }
        (self.via == Via::Loopback)
            .then(|| crate::i18n::t(lang, "device.about.via.loopback_sub").to_string())
    }
}

/// Held for one device request; dropping it frees the in-flight slot.
pub struct Permit {
    limits: Option<Arc<Limits>>,
    device_id: i64,
    class: RouteClass,
}

impl Drop for Permit {
    fn drop(&mut self) {
        if let Some(limits) = &self.limits {
            limits.leave(self.device_id, self.class);
        }
    }
}

/// A response body that holds `guard` until it is done (or dropped): the in-flight slot of an
/// SSE stream or a download lasts as long as the transfer, not just the handler.
pub struct GuardedBody<G> {
    inner: axum::body::Body,
    _guard: G,
}

impl<G: Send + Unpin + 'static> http_body::Body for GuardedBody<G> {
    type Data = axum::body::Bytes;
    type Error = axum::Error;

    fn poll_frame(
        mut self: std::pin::Pin<&mut Self>,
        cx: &mut std::task::Context<'_>,
    ) -> std::task::Poll<Option<Result<http_body::Frame<Self::Data>, Self::Error>>> {
        std::pin::Pin::new(&mut self.inner).poll_frame(cx)
    }

    fn is_end_stream(&self) -> bool {
        self.inner.is_end_stream()
    }

    fn size_hint(&self) -> http_body::SizeHint {
        self.inner.size_hint()
    }
}

pub fn hold_until_done<G: Send + Unpin + 'static>(
    response: axum::response::Response,
    guard: G,
) -> axum::response::Response {
    response.map(|inner| {
        axum::body::Body::new(GuardedBody {
            inner,
            _guard: guard,
        })
    })
}

/// A device response's `Cache-Control`: `no-store` unless the route set one; an `ETag` route
/// without one gets `private, no-cache` (revalidate every time); `private` is added to any other
/// value - everything here is one phone's.
pub fn device_cache_control(existing: Option<&str>, has_etag: bool) -> String {
    match existing {
        None if has_etag => "private, no-cache".to_string(),
        None => "no-store".to_string(),
        Some(value) if value.contains("private") || value.contains("no-store") => value.to_string(),
        Some(value) => format!("private, {value}"),
    }
}

/// The outer layer of every device route (both listeners, enroll included):
/// - a request without a valid token (looked up in memory: one SHA-256) takes one of
///   [UNAUTHENTICATED_IN_FLIGHT] slots (503 past it); a valid token takes none, so slow junk from
///   the internet can't keep phones out (QA 22 M2) - the per-token limits bound them instead;
/// - [REQUEST_TIMEOUT] for everything but the SSE stream and file downloads;
/// - the response headers: `Cache-Control` (`no-store` unless the route set one; an `ETag` route
///   gets `private, no-cache`; `private` is added to any other), `X-Content-Type-Options: nosniff`
///   and `Content-Security-Policy: default-src 'none'; sandbox` - on the tailnet the phone site
///   shares the admin's hostname, and cookies aren't scoped by port.
pub async fn device_edge(
    axum::extract::State(state): axum::extract::State<crate::AppState>,
    request: axum::extract::Request,
    next: axum::middleware::Next,
) -> axum::response::Response {
    use axum::http::{HeaderValue, StatusCode, header};
    use axum::response::IntoResponse;

    let mut request = request;
    let bearer_device = request
        .headers()
        .get(header::AUTHORIZATION)
        .and_then(|v| v.to_str().ok())
        .and_then(|v| v.strip_prefix("Bearer "))
        .and_then(|token| state.tokens.lookup(token));
    // Design 129 code QA L6: without a valid bearer, a blocked client is refused and the request takes its
    // unauthenticated slot before any signature is verified.
    let mut permit = None;
    if bearer_device.is_none() {
        if request
            .headers()
            .contains_key(crate::device_key::SIGNATURE_HEADER)
        {
            let key = crate::gate::peer_of(&request)
                .map(|peer| state.net.client(request.headers(), peer.ip()).key())
                .unwrap_or_default();
            if let Some(refused) = state.limits.ip_blocked(&key) {
                return with_time(
                    &state,
                    (
                        StatusCode::TOO_MANY_REQUESTS,
                        [(header::RETRY_AFTER, refused.retry_after_secs.to_string())],
                    )
                        .into_response(),
                );
            }
        }
        match state.limits.unauthenticated().try_acquire_owned() {
            Ok(slot) => permit = Some(slot),
            Err(_) => {
                return with_time(
                    &state,
                    (
                        StatusCode::SERVICE_UNAVAILABLE,
                        [(header::RETRY_AFTER, "5")],
                    )
                        .into_response(),
                );
            }
        }
    }
    // Design 129 §4.5: a signature is checked from the headers alone, before the body is read; only one that verifies
    // (its nonce new) authenticates.
    let signature = state
        .device_keys
        .check(request.method(), request.uri(), request.headers());
    // S1 never acts against a phone whose own bearer came along (code QA M2): no 429 for its key's nonces, and its
    // body's hash is only logged.
    let own_bearer = |device_id: i64| bearer_device == Some(device_id);
    if let Some(crate::device_key::SigCheck::TooMany { device_id }) = signature
        && !own_bearer(device_id)
    {
        return with_time(
            &state,
            (StatusCode::TOO_MANY_REQUESTS, [(header::RETRY_AFTER, "5")]).into_response(),
        );
    }
    let (signed, strict) = match &signature {
        Some(crate::device_key::SigCheck::Valid { device_id, .. }) => {
            (true, !own_bearer(*device_id))
        }
        _ => (false, true),
    };
    if signed {
        // Authenticated: the unauthenticated slot goes back at once.
        permit = None;
    }
    // §4.5 step 3: the body hashed as it streams, outside any decompression; a body that is empty already is
    // compared here (a route that never reads its body still can't take one that wasn't signed).
    let mismatch = std::sync::Arc::new(std::sync::atomic::AtomicBool::new(false));
    if let Some(crate::device_key::SigCheck::Valid { body_sha256, .. }) = &signature {
        use http_body::Body as _;
        if request.body().is_end_stream() {
            if *body_sha256 != crate::device_key::empty_body_sha256() {
                mismatch.store(true, std::sync::atomic::Ordering::Relaxed);
            }
        } else {
            let expected = *body_sha256;
            let flag = mismatch.clone();
            request = request.map(|body| {
                axum::body::Body::new(crate::device_key::HashingBody::new(
                    body, expected, flag, strict,
                ))
            });
        }
    }
    if let Some(check) = signature {
        request.extensions_mut().insert(check);
    }
    // What a body that fails its hash is logged under: the client and the path, read before the request moves on.
    let body_check = signed.then(|| {
        (
            crate::gate::peer_of(&request)
                .map(|peer| state.net.client(request.headers(), peer.ip())),
            request.uri().path().to_string(),
            match request.extensions().get::<crate::device_key::SigCheck>() {
                Some(crate::device_key::SigCheck::Valid { device_id, .. }) => Some(*device_id),
                _ => None,
            },
        )
    });
    let class = route_class(request.uri().path());
    let mut response = if strict && mismatch.load(std::sync::atomic::Ordering::Relaxed) {
        // An empty body that isn't the signed one: the handler never runs.
        StatusCode::BAD_REQUEST.into_response()
    } else if matches!(class, RouteClass::Long | RouteClass::Stream) {
        next.run(request).await
    } else {
        match tokio::time::timeout(REQUEST_TIMEOUT, next.run(request)).await {
            Ok(response) => response,
            Err(_) => (
                StatusCode::SERVICE_UNAVAILABLE,
                [(header::RETRY_AFTER, "30")],
            )
                .into_response(),
        }
    };
    // §4.5 step 3: a body that didn't hash to the signed value failed its extractor; the answer says why.
    if mismatch.load(std::sync::atomic::Ordering::Relaxed)
        && let Some((client, path, device_id)) = body_check
    {
        if strict {
            response = crate::security::refuse_signature(
                &state,
                crate::device_key::AuthReason::BadBody,
                device_id,
                client.as_ref(),
                &path,
            )
            .await;
        } else {
            // Observe (M2): the phone's own bearer came with it - the audit row, nothing more.
            crate::security::log_signature_failure(
                &state,
                crate::device_key::AuthReason::BadBody,
                client.as_ref(),
                &path,
                false,
            )
            .await;
        }
    }
    let headers = response.headers_mut();
    let cache = device_cache_control(
        headers
            .get(header::CACHE_CONTROL)
            .and_then(|v| v.to_str().ok()),
        headers.contains_key(header::ETAG),
    );
    if let Ok(value) = HeaderValue::from_str(&cache) {
        headers.insert(header::CACHE_CONTROL, value);
    }
    headers.insert(
        header::X_CONTENT_TYPE_OPTIONS,
        HeaderValue::from_static("nosniff"),
    );
    headers.insert(
        header::CONTENT_SECURITY_POLICY,
        HeaderValue::from_static("default-src 'none'; sandbox"),
    );
    hold_until_done(with_time(&state, response), permit)
}

/// Design 129 §4.3 (L4): every device answer carries the signature clock, `Vibb-Time` (ms) - the route's, the auth
/// layer's 401s and the edge's own 429 and 503.
fn with_time(
    state: &crate::AppState,
    mut response: axum::response::Response,
) -> axum::response::Response {
    if let Ok(value) =
        axum::http::HeaderValue::from_str(&state.device_keys.clock.now_ms().to_string())
    {
        response
            .headers_mut()
            .insert(crate::device_key::TIME_HEADER, value);
    }
    response
}

/// Drops the entry `age` says is oldest (maps capped at their key limit).
pub(crate) fn evict_oldest<K: Clone + Eq + std::hash::Hash, V, T: Ord>(
    map: &mut HashMap<K, V>,
    age: impl Fn(&V) -> T,
) {
    if let Some(oldest) = map
        .iter()
        .min_by_key(|(_, value)| age(value))
        .map(|(key, _)| key.clone())
    {
        map.remove(&oldest);
    }
}

/// "Every public request resolves to one private IP" (§3.1): an untrusted proxy sending
/// `X-Forwarded-For` (a proxy missing from `TRUSTED_PROXIES`, or Docker's gateway), logged once.
/// (A second signal - two phones behind one private address - waits for S5's Connection page,
/// the only place that would show it: QA 22 Simplification 7.)
#[derive(Default)]
struct ExposureWatch {
    warning: Mutex<Option<String>>,
    logged_proxy: AtomicBool,
}

impl ExposureWatch {
    fn observe_untrusted_forward(&self, client: &crate::net::Client) {
        if !client.untrusted_forward {
            return;
        }
        let text = format!(
            "{} sends X-Forwarded-For but isn't in TRUSTED_PROXIES: every request through it \
             counts as {} (limits, bans, last access). Add it to TRUSTED_PROXIES if it is your \
             proxy.",
            client.peer, client.peer
        );
        if !self.logged_proxy.swap(true, Ordering::Relaxed) {
            tracing::warn!("{text}");
        }
        *self.warning.lock().unwrap_or_else(|e| e.into_inner()) = Some(text);
    }

    fn warning(&self) -> Option<String> {
        self.warning
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .clone()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn routes_are_classed_by_path() {
        assert_eq!(route_class("/api/devices/policy"), RouteClass::Always);
        assert_eq!(route_class("/api/devices/status"), RouteClass::Always);
        assert_eq!(
            route_class("/api/devices/command-result"),
            RouteClass::Always
        );
        assert_eq!(
            route_class("/api/devices/command-receipt"),
            RouteClass::Always
        );
        assert_eq!(
            route_class("/api/devices/commands/stream"),
            RouteClass::Stream
        );
        assert_eq!(
            route_class("/api/devices/apps/7/download"),
            RouteClass::Long
        );
        assert_eq!(route_class("/api/devices/music/files/3"), RouteClass::Long);
        assert_eq!(route_class("/api/devices/apps"), RouteClass::General);
        assert_eq!(
            route_class("/api/devices/music/library"),
            RouteClass::General
        );
    }

    #[test]
    fn device_responses_are_never_shared_caches() {
        assert_eq!(device_cache_control(None, false), "no-store");
        assert_eq!(device_cache_control(None, true), "private, no-cache");
        // The music library's ETag answers say "no-cache" themselves.
        assert_eq!(
            device_cache_control(Some("no-cache"), true),
            "private, no-cache"
        );
        assert_eq!(device_cache_control(Some("no-store"), false), "no-store");
        assert_eq!(
            device_cache_control(Some("private, max-age=60"), false),
            "private, max-age=60"
        );
    }

    #[test]
    fn the_token_bucket_refills() {
        let limits = Limits::default();
        let start = Instant::now();
        for _ in 0..600 {
            assert!(limits.take_token_at(1, start).is_ok());
        }
        let refused = limits.take_token_at(1, start).unwrap_err();
        assert_eq!(refused.retry_after_secs, 1);
        // Another device has its own bucket.
        assert!(limits.take_token_at(2, start).is_ok());
        // Two a second come back.
        let later = start + Duration::from_secs(1);
        assert!(limits.take_token_at(1, later).is_ok());
        assert!(limits.take_token_at(1, later).is_ok());
        assert!(limits.take_token_at(1, later).is_err());
    }

    #[test]
    fn in_flight_caps_per_class() {
        let limits = Arc::new(Limits::default());
        let general: Vec<_> = (0..GENERAL_IN_FLIGHT)
            .map(|_| limits.enter(1, RouteClass::General).unwrap())
            .collect();
        assert!(limits.enter(1, RouteClass::General).is_err());
        // Downloads have their own slots, and policy/status/command-result always get in.
        let long: Vec<_> = (0..LONG_IN_FLIGHT)
            .map(|_| limits.enter(1, RouteClass::Long).unwrap())
            .collect();
        assert!(limits.enter(1, RouteClass::Long).is_err());
        for _ in 0..50 {
            assert!(limits.enter(1, RouteClass::Always).is_ok());
        }
        assert!(limits.enter(2, RouteClass::General).is_ok(), "per device");
        drop(general);
        assert!(limits.enter(1, RouteClass::General).is_ok());
        drop(long);
        assert!(limits.enter(1, RouteClass::Long).is_ok());
    }

    #[test]
    fn ip_failures_block_for_ten_minutes() {
        let limits = Limits::default();
        let start = Instant::now();
        for n in 1..IP_FAILURES {
            assert!(!limits.ip_failed_at("203.0.113.7", start), "failure {n}");
        }
        assert!(limits.ip_blocked_at("203.0.113.7", start).is_none());
        assert!(limits.ip_failed_at("203.0.113.7", start));
        let refused = limits.ip_blocked_at("203.0.113.7", start).unwrap();
        assert_eq!(refused.retry_after_secs, 600);
        assert!(limits.ip_blocked_at("203.0.113.8", start).is_none());
        let after = start + IP_BLOCK + Duration::from_secs(1);
        assert!(limits.ip_blocked_at("203.0.113.7", after).is_none());
        // A slow trickle never blocks: the window starts over.
        let limits = Limits::default();
        for n in 0..100u64 {
            let at = start + Duration::from_secs(n * 60);
            assert!(!limits.ip_failed_at("198.51.100.1", at));
        }
    }

    #[test]
    fn last_access_keeps_five_public_ips() {
        let limits = Limits::default();
        let client = |ip: &str| crate::net::Client {
            ip: Some(ip.parse().unwrap()),
            peer: "127.0.0.1".parse().unwrap(),
            forwarded: true,
            untrusted_forward: false,
        };
        assert_eq!(limits.last_access(1), None);
        for n in 1..=7 {
            limits.record_access(1, &client(&format!("203.0.113.{n}")));
        }
        limits.record_access(1, &client("203.0.113.5"));
        let last = limits.last_access(1).unwrap();
        assert_eq!(last.via, Via::Public);
        assert_eq!(
            last.public_ips,
            [
                "203.0.113.5",
                "203.0.113.7",
                "203.0.113.6",
                "203.0.113.4",
                "203.0.113.3"
            ]
        );
        limits.record_access(1, &client("100.101.102.103"));
        let last = limits.last_access(1).unwrap();
        assert_eq!(last.via, Via::Tailnet);
        assert_eq!(last.public_ips.len(), 5, "kept from before");
    }

    #[test]
    fn the_network_row() {
        let at = DateTime::from_timestamp(1_790_000_000, 0).unwrap();
        let outside = LastAccess {
            at,
            via: Via::Public,
            public_ips: vec!["203.0.113.7".into(), "198.51.100.2".into()],
        };
        assert_eq!(
            outside.via.label(crate::i18n::Lang::En),
            "Outside the tailnet"
        );
        assert_eq!(
            outside.detail(crate::i18n::Lang::En).unwrap(),
            "Addresses outside the tailnet, newest first: 203.0.113.7, 198.51.100.2."
        );
        // Over the tailnet now, the outside addresses from before still show.
        let tailnet = LastAccess {
            via: Via::Tailnet,
            ..outside
        };
        assert_eq!(tailnet.via.label(crate::i18n::Lang::En), "Over the tailnet");
        assert!(
            tailnet
                .detail(crate::i18n::Lang::En)
                .unwrap()
                .contains("203.0.113.7")
        );
        let clean = LastAccess {
            at,
            via: Via::Tailnet,
            public_ips: Vec::new(),
        };
        assert_eq!(clean.detail(crate::i18n::Lang::En), None);
        let local = LastAccess {
            via: Via::Loopback,
            ..clean
        };
        assert_eq!(local.via.label(crate::i18n::Lang::En), "This machine");
        assert!(
            local
                .detail(crate::i18n::Lang::En)
                .unwrap()
                .contains("no client address")
        );
    }

    #[test]
    fn an_untrusted_proxy_warns() {
        let limits = Limits::default();
        limits.observe_peer(&crate::net::Client {
            ip: Some("172.30.0.5".parse().unwrap()),
            peer: "172.30.0.5".parse().unwrap(),
            forwarded: false,
            untrusted_forward: true,
        });
        assert!(
            limits
                .exposure_warning()
                .unwrap()
                .contains("isn't in TRUSTED_PROXIES")
        );
    }
}

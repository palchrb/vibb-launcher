//! Design 154 §3.5 (rev 3, the owner's (b)): the keyboard dictionaries a phone hands to HeliBoard, streamed through
//! from their pinned URL - the server never stores or caches one (no file, no prefetch, no background fetch).
//!
//! `GET /api/devices/keyboard/dictionaries/{sha256}`: the hash is checked against [DICTIONARIES] before any IO (404
//! `unknown_dictionary`); the pinned URL is fetched through `fdroid::client()` and must answer within
//! [ANSWER_TIMEOUT] with a success and no other length than the entry's (else 502, empty). The answer is 200 with the
//! entry's `Content-Length`; while it streams, the bytes are counted and hashed: past the size the stream aborts, and
//! the last chunk is held back until the end and sent only when the size and the SHA-256 match - so a wrong file never
//! arrives whole. At most [MAX_STREAMS] at once (503, `Retry-After: 30`). The contract is
//! `contracts/core/keyboard_dictionary.json`.

use std::sync::{Arc, LazyLock};
use std::time::Duration;

use axum::body::{Body, Bytes};
use axum::extract::Path;
use axum::http::{StatusCode, header};
use axum::response::{IntoResponse, Response};
use sha2::{Digest, Sha256};
use tokio::sync::{OwnedSemaphorePermit, Semaphore};

/// One dictionary the phones may fetch: pinned by its size and SHA-256 at a fixed upstream URL.
#[derive(Debug)]
pub struct Dictionary {
    pub lang: &'static str,
    pub sha256: &'static str,
    pub size: u64,
    pub url: &'static str,
}

/// The contract's `dictionaries`, in its order (`keyboard_dictionary::tests` pins them).
pub const DICTIONARIES: &[Dictionary] = &[Dictionary {
    lang: "nb",
    sha256: "144907462cf2a4c0d3b7c6e2aa67687a448a3f665ca449072ec433e85ff1b745",
    size: 7_582_271,
    url: "https://codeberg.org/Helium314/aosp-dictionaries/raw/commit/5fc377b7d1bd6514f3183d751f0205946a47701d/dictionaries/main_nb__experimental.dict",
}];

/// Streams at once, server-wide; a third request gets 503.
pub const MAX_STREAMS: usize = 2;
/// The upstream answers (its headers) within this - under the phone's 10 s read wait, so the phone gets a 502, not a
/// timeout.
const ANSWER_TIMEOUT: Duration = Duration::from_secs(8);
/// No byte from upstream for this long aborts the stream.
const STALL_TIMEOUT: Duration = Duration::from_secs(30);
/// The whole stream within this (the F-Droid index's overall figure).
const TOTAL_TIMEOUT: Duration = Duration::from_secs(10 * 60);
/// A busy answer's `Retry-After`.
const RETRY_AFTER_SECS: &str = "30";

static STREAMS: LazyLock<Arc<Semaphore>> = LazyLock::new(|| Arc::new(Semaphore::new(MAX_STREAMS)));

/// The listed dictionary with `sha256` (64 lowercase hex), checked before any IO; `None` for anything else.
pub fn listed(sha256: &str) -> Option<&'static Dictionary> {
    let hex = sha256.len() == 64
        && sha256
            .bytes()
            .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b));
    if !hex {
        return None;
    }
    DICTIONARIES.iter().find(|d| d.sha256 == sha256)
}

/// `GET /api/devices/keyboard/dictionaries/{sha256}` (device-authenticated by its layer).
pub async fn dictionary(Path(sha256): Path<String>) -> Response {
    let Some(entry) = listed(&sha256) else {
        return (
            StatusCode::NOT_FOUND,
            axum::Json(serde_json::json!({"error": "unknown_dictionary"})),
        )
            .into_response();
    };
    let Ok(permit) = STREAMS.clone().try_acquire_owned() else {
        return busy();
    };
    let client = match crate::fdroid::client() {
        Ok(client) => client,
        Err(err) => {
            tracing::warn!(
                lang = entry.lang,
                ?err,
                "no client for the keyboard dictionary"
            );
            return StatusCode::BAD_GATEWAY.into_response();
        }
    };
    stream_from(&client, entry.url, entry.size, entry.sha256, permit).await
}

/// 503 with `Retry-After`, empty.
fn busy() -> Response {
    (
        StatusCode::SERVICE_UNAVAILABLE,
        [(header::RETRY_AFTER, RETRY_AFTER_SECS)],
    )
        .into_response()
}

/// Fetches `url` and streams it through, `size` bytes hashing to `sha256` or cut short (module doc). `permit` is held
/// until the stream ends.
async fn stream_from(
    client: &reqwest::Client,
    url: &str,
    size: u64,
    sha256: &str,
    permit: OwnedSemaphorePermit,
) -> Response {
    let mut upstream = match tokio::time::timeout(ANSWER_TIMEOUT, client.get(url).send()).await {
        Ok(Ok(response)) => response,
        Ok(Err(err)) => {
            tracing::warn!(%err, "the keyboard dictionary's source failed");
            return StatusCode::BAD_GATEWAY.into_response();
        }
        Err(_) => {
            tracing::warn!("the keyboard dictionary's source didn't answer in time");
            return StatusCode::BAD_GATEWAY.into_response();
        }
    };
    if !upstream.status().is_success() {
        tracing::warn!(status = %upstream.status(), "the keyboard dictionary's source refused");
        return StatusCode::BAD_GATEWAY.into_response();
    }
    if upstream.content_length().is_some_and(|len| len != size) {
        tracing::warn!(
            length = upstream.content_length(),
            size,
            "the keyboard dictionary's source has another length"
        );
        return StatusCode::BAD_GATEWAY.into_response();
    }
    let (tx, rx) = tokio::sync::mpsc::channel::<Result<Bytes, std::io::Error>>(4);
    let wanted = sha256.to_string();
    tokio::spawn(async move {
        let _permit = permit;
        let deadline = tokio::time::Instant::now() + TOTAL_TIMEOUT;
        let mut digest = Sha256::new();
        let mut written: u64 = 0;
        let mut held: Option<Bytes> = None;
        let failed = |why: &str| std::io::Error::other(why.to_string());
        // Code QA L4: a phone that stops reading holds its slot no longer than a stall (and never past the deadline).
        let send_wait =
            || STALL_TIMEOUT.min(deadline.saturating_duration_since(tokio::time::Instant::now()));
        let outcome: Result<Bytes, std::io::Error> = loop {
            let wait =
                STALL_TIMEOUT.min(deadline.saturating_duration_since(tokio::time::Instant::now()));
            let chunk = match tokio::time::timeout(wait, upstream.chunk()).await {
                Ok(Ok(chunk)) => chunk,
                Ok(Err(err)) => break Err(failed(&err.to_string())),
                Err(_) => break Err(failed("stalled or too slow")),
            };
            let Some(chunk) = chunk else {
                let hash = hex::encode(digest.finalize());
                break if written != size {
                    Err(failed("short"))
                } else if hash != wanted {
                    Err(failed("another hash"))
                } else {
                    Ok(held.take().unwrap_or_default())
                };
            };
            written += chunk.len() as u64;
            if written > size {
                break Err(failed("longer than its size"));
            }
            digest.update(&chunk);
            // The chunk before goes out now; this one waits for the next (the last one for the checks).
            if let Some(previous) = held.replace(chunk)
                && !matches!(
                    tokio::time::timeout(send_wait(), tx.send(Ok(previous))).await,
                    Ok(Ok(()))
                )
            {
                tracing::warn!(written, "the phone stopped reading the keyboard dictionary");
                return; // the phone went away or stalled: the slot goes
            }
        };
        if let Err(err) = &outcome {
            tracing::warn!(%err, written, "the keyboard dictionary was cut short");
        }
        let _ = tokio::time::timeout(send_wait(), tx.send(outcome)).await;
    });
    (
        StatusCode::OK,
        [
            (header::CONTENT_TYPE, "application/octet-stream".to_string()),
            (header::CONTENT_LENGTH, size.to_string()),
        ],
        Body::from_stream(tokio_stream::wrappers::ReceiverStream::new(rx)),
    )
        .into_response()
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::Value;

    fn contract() -> Value {
        serde_json::from_str(crate::contracts::contract!("core/keyboard_dictionary.json")).unwrap()
    }

    #[test]
    fn the_list_is_the_contracts() {
        let contract = contract();
        let rows = contract["dictionaries"].as_array().unwrap();
        assert_eq!(rows.len(), DICTIONARIES.len());
        for (row, entry) in rows.iter().zip(DICTIONARIES) {
            assert_eq!(row["lang"], entry.lang);
            assert_eq!(row["sha256"], entry.sha256);
            assert_eq!(row["size"], entry.size);
            assert_eq!(row["url"], entry.url);
            assert!(entry.url.starts_with("https://codeberg.org/"));
            assert!(listed(entry.sha256).is_some());
        }
        assert_eq!(
            contract["route"],
            "/api/devices/keyboard/dictionaries/{sha256}"
        );
        for unknown in contract["unknown"].as_array().unwrap() {
            assert!(listed(unknown.as_str().unwrap()).is_none(), "{unknown}");
        }
    }

    /// A stub upstream on 127.0.0.1 serving `body` with `status`: with its length, or `chunked` (no length, in 4 KiB
    /// chunks - so only the stream's own count can catch a wrong size).
    async fn upstream(status: u16, body: Vec<u8>, chunked: bool) -> String {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let app = axum::Router::new().route(
            "/d.dict",
            axum::routing::get(move || {
                let body = body.clone();
                async move {
                    let body = if chunked {
                        let chunks: Vec<Result<Bytes, std::io::Error>> = body
                            .chunks(4096)
                            .map(|c| Ok(Bytes::copy_from_slice(c)))
                            .collect();
                        Body::from_stream(tokio_stream::iter(chunks))
                    } else {
                        Body::from(body)
                    };
                    let mut response = Response::new(body);
                    *response.status_mut() = StatusCode::from_u16(status).unwrap();
                    response
                }
            }),
        );
        tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
        format!("http://{addr}/d.dict")
    }

    fn sha(bytes: &[u8]) -> String {
        hex::encode(Sha256::digest(bytes))
    }

    /// The answer's status and, for a 200, its body read whole (`None` when the stream was cut short).
    async fn fetch(url: &str, size: u64, hash: &str) -> (StatusCode, Option<Bytes>) {
        // As `main` does (a test may run alone, before any other installed it).
        let _ = rustls::crypto::ring::default_provider().install_default();
        let permit = Arc::new(Semaphore::new(1)).try_acquire_owned().unwrap();
        let client = crate::fdroid::client().unwrap();
        let response = stream_from(&client, url, size, hash, permit).await;
        let status = response.status();
        if status == StatusCode::OK {
            assert_eq!(response.headers()[header::CONTENT_LENGTH], size.to_string());
        }
        let body = axum::body::to_bytes(response.into_body(), usize::MAX)
            .await
            .ok();
        (status, body)
    }

    #[tokio::test]
    async fn the_right_file_streams_whole() {
        let file: Vec<u8> = (0..200_000u32).map(|i| (i % 251) as u8).collect();
        for chunked in [false, true] {
            let url = upstream(200, file.clone(), chunked).await;
            let (status, body) = fetch(&url, file.len() as u64, &sha(&file)).await;
            assert_eq!(status, StatusCode::OK);
            assert_eq!(body.unwrap().as_ref(), file.as_slice());
        }
    }

    #[tokio::test]
    async fn a_wrong_file_never_arrives_whole() {
        let file: Vec<u8> = (0..100_000u32).map(|i| (i % 7) as u8).collect();
        let size = file.len() as u64;
        // Another hash, the same size: the last chunk is never sent.
        let url = upstream(200, file.clone(), false).await;
        let (status, body) = fetch(&url, size, &sha(b"something else")).await;
        assert_eq!(status, StatusCode::OK);
        assert!(body.is_none(), "cut short");
        // One byte short, with no length to refuse it first.
        let url = upstream(200, file[..file.len() - 1].to_vec(), true).await;
        let (status, body) = fetch(&url, size, &sha(&file)).await;
        assert_eq!(status, StatusCode::OK);
        assert!(body.is_none(), "short");
        // One byte too many.
        let mut longer = file.clone();
        longer.push(0);
        let url = upstream(200, longer, true).await;
        let (status, body) = fetch(&url, size, &sha(&file)).await;
        assert_eq!(status, StatusCode::OK);
        assert!(body.is_none(), "longer");
    }

    #[tokio::test]
    async fn upstream_failures_are_a_502_before_any_byte() {
        let file = vec![1u8; 1000];
        let url = upstream(404, file.clone(), false).await;
        assert_eq!(
            fetch(&url, 1000, &sha(&file)).await.0,
            StatusCode::BAD_GATEWAY
        );
        // A length other than the listed size.
        let mut longer = file.clone();
        longer.push(1);
        let url = upstream(200, longer, false).await;
        assert_eq!(
            fetch(&url, 1000, &sha(&file)).await.0,
            StatusCode::BAD_GATEWAY
        );
        // Nothing listening.
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        drop(listener);
        let url = format!("http://{addr}/d.dict");
        assert_eq!(
            fetch(&url, 1000, &sha(&file)).await.0,
            StatusCode::BAD_GATEWAY
        );
    }

    /// The route: the phone's token first; an unlisted or malformed hash is a 404 before any fetch.
    #[tokio::test]
    async fn the_route_refuses_what_isnt_listed() {
        use axum::http::Method;
        let app = crate::tests::TestApp::new().await;
        let (_, token) = app.enrolled_device("Fake Kid Phone").await;
        let listed = format!(
            "/api/devices/keyboard/dictionaries/{}",
            DICTIONARIES[0].sha256
        );
        assert_eq!(
            app.request(Method::GET, &listed, None, None).await.status,
            StatusCode::UNAUTHORIZED
        );
        for unknown in contract()["unknown"].as_array().unwrap() {
            let uri = format!(
                "/api/devices/keyboard/dictionaries/{}",
                unknown.as_str().unwrap()
            );
            let res = app.request(Method::GET, &uri, Some(&token), None).await;
            assert_eq!(res.status, StatusCode::NOT_FOUND, "{uri}");
            assert_eq!(
                res.json(),
                serde_json::json!({"error": "unknown_dictionary"})
            );
        }
        assert_eq!(
            crate::limits::route_class(&listed),
            crate::limits::RouteClass::Long
        );
    }

    #[tokio::test]
    async fn a_third_stream_is_busy() {
        // The handler takes its slot from the server-wide semaphore: with every slot held, a listed hash is a 503 before
        // any fetch (code QA nit: the wiring, not only the answer). No other test reaches the semaphore.
        let held: Vec<_> = (0..MAX_STREAMS)
            .map(|_| STREAMS.clone().try_acquire_owned().unwrap())
            .collect();
        let response = dictionary(Path(DICTIONARIES[0].sha256.to_string())).await;
        drop(held);
        assert_eq!(response.status(), StatusCode::SERVICE_UNAVAILABLE);
        assert_eq!(response.headers()[header::RETRY_AFTER], RETRY_AFTER_SECS);
        assert_eq!(busy().status(), StatusCode::SERVICE_UNAVAILABLE);
        assert_eq!(
            contract()["answers"][3]["retry_after"],
            RETRY_AFTER_SECS.parse::<u64>().unwrap()
        );
    }
}

//! An F-Droid repo as a release source for catalog apps (PLAN "An F-Droid repo as a release
//! source; Etar first"; docs/notes/server/play-and-updates.md, "F-Droid source"). A catalog app
//! of source `fdroid` is a repo address and a package id there; its sync is
//! `handlers::tracked_apps::sync_fdroid`, which stores the release as a GitHub one is stored.
//!
//! Two paths to the newest version, by the repo:
//! - **f-droid.org** ([API_HOSTS]): its per-package API, `https://f-droid.org/api/v1/packages/<id>`
//!   (`suggestedVersionCode`, else the highest listed `versionCode`). A 404 is a package F-Droid
//!   doesn't know; a version that is cached already ends the check without the index.
//! - **any other repo** (IzzyOnDroid's `https://apt.izzysoft.de/fdroid/repo`, a self-hosted one):
//!   the per-package API may not exist there, so the repo's index alone - its highest
//!   `versionCode` outside a release channel (a beta).
//!
//! Either way the APK's SHA-256 and size come from the repo's index: entry.json (read out of
//! `<repo>/entry.jar`, never fetched unsigned) names the
//! index (`index-v2.json`) with its SHA-256 and size; the index is downloaded only when that
//! SHA-256 changed ([index_file]: at most [MAX_INDEX_BYTES], checked against entry.json before it
//! is used, cached under `data/tracked_apps/fdroid/` keyed by the repo and that SHA-256; the
//! entry's daily diffs are never applied - a full fetch when it changes is fine at one repo a day).
//! The APK, `<repo>/<id>_<versionCode>.apk`, is checked against the index's SHA-256 before it is
//! stored (`tracked_apps::stream_to_file`): never an unverified file.
//!
//! Trust (round S4): `entry.jar`'s JAR signature by the repo's key is verified
//! (`jar_signature::verify_entry_jar`) and the key must be the repo's pin ([RepoKey]: compiled in
//! for f-droid.org and IzzyOnDroid, [KNOWN_REPO_KEYS]; any other repo's pinned at its first fetch,
//! `fdroid_repo_keys`), so the index's hash - and through it the APK's - comes from the repo's key,
//! not from its TLS certificate alone. A bad signature or another key fails closed: nothing is
//! downloaded or replaced, the last good index and release stay. The index and the APK still come
//! over HTTPS (a redirect may not leave https), and the APK's hash must be the index's.

use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::time::Duration;

use serde::Deserialize;
use serde::de::{DeserializeSeed, Deserializer, IgnoredAny, MapAccess, Visitor};
use sha2::{Digest, Sha256};
use tokio::io::AsyncWriteExt;

use crate::handlers::tracked_apps::{Failure, SyncProblem, TempDownload};
use crate::i18n::{Lang, t, t_params};

/// The repo the add form starts with: F-Droid's own.
pub const DEFAULT_REPO: &str = "https://f-droid.org/repo";
/// The cached indexes' directory, under `AppState.tracked_apps_dir` (never a number, so never an
/// app's directory; `remove_partial_downloads` cleans its `.part` files too).
pub const CACHE_DIR: &str = "fdroid";
/// The largest index a sync downloads (f-droid.org's was 67 MB in October 2026).
pub const MAX_INDEX_BYTES: u64 = 100_000_000;
/// The largest entry.json or API answer read.
const MAX_SMALL_BYTES: usize = 1 << 20;
/// The longest repo address the forms accept.
const MAX_REPO_CHARS: usize = 200;
/// The longest versionName taken into a release tag.
const MAX_VERSION_NAME_CHARS: usize = 64;
const REQUEST_TIMEOUT: Duration = Duration::from_secs(15);
const STALL_TIMEOUT: Duration = Duration::from_secs(60);
const INDEX_TOTAL_TIMEOUT: Duration = Duration::from_secs(10 * 60);

/// The hosts whose per-package API is used; every other repo takes the index path.
#[cfg(not(test))]
const API_HOSTS: &[&str] = &["f-droid.org"];
/// In the tests the fake repo on 127.0.0.1 has the API, the one on `localhost` hasn't.
#[cfg(test)]
const API_HOSTS: &[&str] = &["f-droid.org", "127.0.0.1"];

/// The repo keys known before any fetch, by the repo's host: the SHA-256 of the repo's signing
/// certificate (F-Droid's "fingerprint"; docs/notes/server/play-and-updates.md, "The repo's
/// signature", has the sources). f-droid.org's: F-Droid's client
/// (`fdroidclient/app/src/main/assets/default_repos.json`, `https://f-droid.org/repo`'s
/// `certificate`) and the `?fingerprint=` on https://f-droid.org/repo/; IzzyOnDroid's: its own page,
/// https://apt.izzysoft.de/fdroid/. Both were the certificate in the live `entry.jar` on 2026-11-01
/// (`testdata/fdroid/`). Any path on these hosts takes the host's key; a stored pin for them is
/// never read.
pub const KNOWN_REPO_KEYS: &[(&str, &str)] = &[
    (
        "f-droid.org",
        "43238d512c1e5eb2d6569f4a3afbf5523418b82e0a3ed1552770abb9a9c9ccab",
    ),
    (
        "apt.izzysoft.de",
        "3bf0d6abfeae2f401707b6d966be743bf0eee49c2561b9ba39073711f628937a",
    ),
];

/// The key a repo's `entry.jar` must be signed by.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum RepoKey {
    /// A host of [KNOWN_REPO_KEYS].
    Known(&'static str),
    /// Pinned at this server's first fetch of the repo (`fdroid_repo_keys`).
    Pinned(String),
    /// No pin yet: the first good signature's key is pinned (trust on first use).
    FirstUse,
}

impl RepoKey {
    /// [RepoKey::Known] for a host of [KNOWN_REPO_KEYS], else `None` (the stored pin decides).
    pub fn known(repo_url: &str) -> Option<RepoKey> {
        // A fully qualified name's trailing dot (`f-droid.org.`) is the same host (S4 fix L1).
        let url = reqwest::Url::parse(repo_url).ok()?;
        let host = url.host_str()?.trim_end_matches('.').to_ascii_lowercase();
        KNOWN_REPO_KEYS
            .iter()
            .find(|(known, _)| *known == host)
            .map(|(_, key)| RepoKey::Known(key))
    }

    /// Whether `signer` (an entry.jar's certificate SHA-256) is this key; a refusal names both.
    pub fn check(&self, signer: &str) -> Result<(), Failure> {
        let (pinned, whose) = match self {
            RepoKey::FirstUse => return Ok(()),
            RepoKey::Known(key) => (*key, "the key this server knows for this repo"),
            RepoKey::Pinned(key) => (key.as_str(), "the key pinned at this server's first fetch"),
        };
        if signer == pinned {
            return Ok(());
        }
        Err(Failure::new(
            SyncProblem::RepoKey,
            format!(
                "refused: the repo's entry.jar is signed by key {}, not {whose} ({}) - the index \
                 isn't used, the last good one and the cached release stay",
                short_key(signer),
                short_key(pinned)
            ),
        ))
    }
}

/// `43238d51…a9c9ccab`.
fn short_key(key: &str) -> String {
    if key.len() > 16 && key.is_ascii() {
        format!("{}…{}", &key[..8], &key[key.len() - 8..])
    } else {
        key.to_string()
    }
}

/// A repo address as typed: blank = [DEFAULT_REPO]; else an `https://` URL without a user,
/// query or fragment, stored without its trailing slash (`https://f-droid.org/repo/` ->
/// `https://f-droid.org/repo`). `Err` is the form's sentence, in `lang`.
pub fn normalize_repo(lang: Lang, input: &str) -> Result<String, String> {
    let text = input.trim();
    if text.is_empty() {
        return Ok(DEFAULT_REPO.to_string());
    }
    let refused = || {
        t_params(
            lang,
            "apps.fdroid.repo_invalid",
            &[
                ("max", &MAX_REPO_CHARS.to_string()),
                ("example", DEFAULT_REPO),
            ],
        )
    };
    if text.chars().count() > MAX_REPO_CHARS {
        return Err(refused());
    }
    let mut url = reqwest::Url::parse(text).map_err(|_| refused())?;
    // `f-droid.org.` is f-droid.org: stored without the dot, so the API, the label and the known
    // key see the same host (S4 fix L1).
    if let Some(host) = url
        .host_str()
        .filter(|h| h.ends_with('.'))
        .map(|h| h.trim_end_matches('.').to_string())
        && !host.is_empty()
    {
        url.set_host(Some(&host)).map_err(|_| refused())?;
    }
    let plain = url.scheme() == "https"
        && url.host_str().is_some_and(|host| !host.is_empty())
        && url.username().is_empty()
        && url.password().is_none()
        && url.query().is_none()
        && url.fragment().is_none();
    if !plain {
        return Err(refused());
    }
    if private_literal(&url) {
        return Err(t(lang, "apps.fdroid.repo_private").to_string());
    }
    Ok(url.as_str().trim_end_matches('/').to_string())
}

/// The URL's host is an IP literal in a private, loopback, link-local, tailnet or other
/// non-public range (`music_net::is_private`; qa-fdroid-source-code Q-2). Names stay allowed: a
/// self-hosted repo on the LAN or the tailnet is a stated use, and no repo has a certificate for
/// an IP literal anyway.
fn private_literal(url: &reqwest::Url) -> bool {
    url.host_str()
        .and_then(crate::music_net::literal_ip)
        .is_some_and(crate::music_net::is_private)
}

/// A package id as typed: an Android package name (`ws.xsoh.etar`). `Err` is the form's sentence,
/// in `lang`.
pub fn parse_package(lang: Lang, input: &str) -> Result<String, String> {
    let package = input.trim();
    if crate::app_display::valid_package_name(package) {
        Ok(package.to_string())
    } else {
        Err(t(lang, "apps.fdroid.package_invalid").to_string())
    }
}

/// A stored repo, ready to sync.
#[derive(Debug, PartialEq, Eq)]
pub struct Repo {
    /// `https://f-droid.org/repo`, no trailing slash.
    pub url: String,
    /// The per-package API's base (`https://f-droid.org/api/v1/packages`); `None` = the index path.
    pub api: Option<String>,
}

impl Repo {
    /// A stored repo address (the forms keep it https; loopback http too in the tests), `None`
    /// for anything else.
    pub fn from_stored(stored: &str) -> Option<Repo> {
        let url = reqwest::Url::parse(stored).ok()?;
        let host = url.host_str()?.to_string();
        let loopback_http = cfg!(test)
            && url.scheme() == "http"
            && matches!(host.as_str(), "127.0.0.1" | "localhost");
        if (url.scheme() != "https" || private_literal(&url)) && !loopback_http {
            return None;
        }
        let port = url.port().map(|p| format!(":{p}")).unwrap_or_default();
        Some(Repo {
            url: stored.trim_end_matches('/').to_string(),
            api: API_HOSTS
                .contains(&host.as_str())
                .then(|| format!("{}://{host}{port}/api/v1/packages", url.scheme())),
        })
    }
}

/// What the app's page calls the repo: "F-Droid" for f-droid.org, else its host
/// ("apt.izzysoft.de").
pub fn repo_label(stored: &str) -> String {
    match reqwest::Url::parse(stored)
        .ok()
        .and_then(|url| url.host_str().map(str::to_string))
    {
        Some(host) if host == "f-droid.org" => "F-Droid".to_string(),
        Some(host) => host,
        None => stored.to_string(),
    }
}

/// The package's page on f-droid.org (`https://f-droid.org/packages/ws.xsoh.etar/`); `None` for
/// another repo.
pub fn package_page(stored: &str, package: &str) -> Option<String> {
    (repo_label(stored) == "F-Droid" && crate::app_display::valid_package_name(package))
        .then(|| format!("https://f-droid.org/packages/{package}/"))
}

/// The release tag of a version: `v<versionName>` ("v1.0.57", shown as "1.0.57" like a GitHub
/// tag); `v<versionCode>` when the name is blank, too long or has control characters.
pub fn tag_of(version_name: &str, version_code: i64) -> String {
    let name = version_name.trim();
    let usable = !name.is_empty()
        && name.chars().count() <= MAX_VERSION_NAME_CHARS
        && !name.chars().any(char::is_control);
    if usable {
        format!("v{name}")
    } else {
        format!("v{version_code}")
    }
}

/// The client for the repo's API, entry.json and index: no proxy from the environment in the
/// trust path (Q-2, as `music_net`).
pub fn client() -> Result<reqwest::Client, Failure> {
    reqwest::Client::builder()
        .user_agent(crate::net::USER_AGENT)
        .no_proxy()
        .connect_timeout(REQUEST_TIMEOUT)
        .redirect(crate::handlers::tracked_apps::https_redirects())
        .build()
        .map_err(|e| Failure::new(SyncProblem::Server, e.to_string()))
}

/// GETs a small document (entry.json, an API answer): its status and, on a success, at most
/// [MAX_SMALL_BYTES] of body.
async fn get_small(
    client: &reqwest::Client,
    url: &str,
) -> Result<(reqwest::StatusCode, Vec<u8>), Failure> {
    let unreachable = |e: String| Failure::new(SyncProblem::RepoUnreachable, format!("{url}: {e}"));
    let mut response = client
        .get(url)
        .timeout(REQUEST_TIMEOUT)
        .send()
        .await
        .map_err(|e| unreachable(e.to_string()))?;
    let status = response.status();
    if !status.is_success() {
        return Ok((status, Vec::new()));
    }
    let mut body = Vec::new();
    while let Some(chunk) = response
        .chunk()
        .await
        .map_err(|e| unreachable(e.to_string()))?
    {
        body.extend_from_slice(&chunk);
        if body.len() > MAX_SMALL_BYTES {
            return Err(Failure::new(
                SyncProblem::RepoError,
                format!("{url} is over {} KB", MAX_SMALL_BYTES / 1024),
            ));
        }
    }
    Ok((status, body))
}

/// The per-package API's answer (only what is used).
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct ApiPackage {
    #[serde(default)]
    suggested_version_code: Option<i64>,
    #[serde(default)]
    packages: Vec<ApiVersion>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct ApiVersion {
    #[serde(default)]
    version_name: String,
    version_code: i64,
}

/// The API's version: `suggestedVersionCode` when it has one (with its listed name), else - and
/// always when `newest` (the app's "Newest", 2026-12-22) - the highest listed `versionCode`. The API
/// lists only built versions but not their release channel: with `newest` its pick may be a beta,
/// so it only says whether the stored release is still the newest ([fdroid_target] and [pick]
/// decide from the signed index).
pub(crate) fn pick_api(
    answer: &ApiPackage,
    package: &str,
    newest: bool,
) -> Result<(i64, String), Failure> {
    let name_of = |code: i64| {
        answer
            .packages
            .iter()
            .find(|v| v.version_code == code)
            .map(|v| v.version_name.clone())
    };
    let code = match answer.suggested_version_code.filter(|_| !newest) {
        Some(code) => code,
        None => answer
            .packages
            .iter()
            .map(|v| v.version_code)
            .max()
            .ok_or_else(|| {
                Failure::new(
                    SyncProblem::NoRelease,
                    format!("F-Droid lists no version of {package}"),
                )
            })?,
    };
    Ok((code, name_of(code).unwrap_or_default()))
}

/// The versionCode [pick] is asked for: `None` (the index's highest stable build) without the
/// API's word or when the app follows the newest build; else the API's suggested `api` code - but
/// never below the `stored` release while the index still lists it as a stable build (a phone
/// can't go back: after "Newest" is turned off the stored release stays until the suggested
/// version passes it).
pub(crate) fn fdroid_target(
    api: Option<i64>,
    newest: bool,
    stored: Option<i64>,
    versions: &[IndexVersion],
) -> Option<i64> {
    let suggested = api.filter(|_| !newest)?;
    match stored {
        Some(stored)
            if stored > suggested && versions.iter().any(|v| v.code == stored && !v.beta) =>
        {
            Some(stored)
        }
        _ => Some(suggested),
    }
}

impl ApiPackage {
    /// The API lists `code`: F-Droid has that build (it lists only built versions).
    pub(crate) fn lists(&self, code: i64) -> bool {
        self.packages.iter().any(|v| v.version_code == code)
    }
}

/// The repo's per-package API's answer for `package` (`<api>/<package>`; [pick_api] reads its
/// version): a 404 is a package the repo doesn't know.
pub(crate) async fn api_package(
    client: &reqwest::Client,
    api: &str,
    package: &str,
) -> Result<ApiPackage, Failure> {
    let url = format!("{api}/{package}");
    let (status, body) = get_small(client, &url).await?;
    if status == reqwest::StatusCode::NOT_FOUND {
        return Err(Failure::new(
            SyncProblem::FdroidUnknown,
            format!("{url} answered 404: the repo has no package {package}"),
        ));
    }
    if !status.is_success() {
        return Err(Failure::new(
            SyncProblem::RepoUnreachable,
            format!("{url} answered {status}"),
        ));
    }
    serde_json::from_slice(&body).map_err(|e| {
        Failure::new(
            SyncProblem::RepoError,
            format!("{url} isn't F-Droid's package answer: {e}"),
        )
    })
}

/// entry.json's index: the file, its SHA-256 (lower-case hex) and size.
#[derive(Debug, PartialEq, Eq)]
pub(crate) struct EntryIndex {
    /// "index-v2.json", without the leading slash entry.json has.
    pub name: String,
    pub sha256: String,
    pub size: u64,
    /// entry.json's `timestamp` (ms; 0 when it has none): a signed entry.json older than the last
    /// one accepted is refused (round S4's fix round M1, [index_file]).
    pub timestamp: i64,
}

#[derive(Deserialize)]
struct Entry {
    #[serde(default)]
    timestamp: i64,
    index: EntryFile,
}

#[derive(Deserialize)]
struct EntryFile {
    name: String,
    sha256: String,
    size: u64,
}

/// A plain file name (`index-v2.json`, `ws.xsoh.etar_57.apk`) from a repo, its leading slash
/// dropped; `None` for a path, `..` or anything else.
fn plain_file_name(name: &str, extension: &str) -> Option<String> {
    let name = name.strip_prefix('/').unwrap_or(name);
    let plain = !name.is_empty()
        && name.len() <= 255
        && !name.starts_with('.')
        && name
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, '.' | '_' | '-'))
        && name.to_ascii_lowercase().ends_with(extension);
    plain.then(|| name.to_string())
}

/// Lower-case hex of a 64-digit SHA-256, `None` for anything else.
fn sha256_hex(text: &str) -> Option<String> {
    (text.len() == 64 && text.chars().all(|c| c.is_ascii_hexdigit()))
        .then(|| text.to_ascii_lowercase())
}

pub(crate) fn parse_entry(body: &[u8]) -> Result<EntryIndex, Failure> {
    let bad = |why: String| Failure::new(SyncProblem::RepoError, why);
    let entry: Entry = serde_json::from_slice(body)
        .map_err(|e| bad(format!("entry.json isn't an F-Droid index entry (v2): {e}")))?;
    let name = plain_file_name(&entry.index.name, ".json")
        .ok_or_else(|| bad(format!("entry.json names the index {:?}", entry.index.name)))?;
    let sha256 = sha256_hex(&entry.index.sha256)
        .ok_or_else(|| bad("entry.json's index SHA-256 isn't one".to_string()))?;
    if entry.index.size > MAX_INDEX_BYTES {
        return Err(bad(format!(
            "the repo's index is {} MB, over the {} MB limit - not downloaded",
            entry.index.size / 1_000_000,
            MAX_INDEX_BYTES / 1_000_000
        )));
    }
    Ok(EntryIndex {
        name,
        sha256,
        size: entry.index.size,
        timestamp: entry.timestamp,
    })
}

/// The cache file of `repo`'s index with this SHA-256: `<dir>/<key>-<sha256>.json`, the key the
/// first 16 hex digits of the repo address's SHA-256. Named by the hash, so two syncs at once
/// can't pair one index with another's hash.
fn cache_path(dir: &Path, repo_url: &str, sha256: &str) -> PathBuf {
    dir.join(format!("{}-{sha256}.json", cache_key(repo_url)))
}

fn cache_key(repo_url: &str) -> String {
    hex::encode(Sha256::digest(repo_url.as_bytes()))[..16].to_string()
}

/// The repo's current index on disk and the key its entry.jar is signed by: entry.jar is fetched
/// every time and its signature checked against `key` before entry.json is read
/// (`jar_signature::verify_entry_jar`, [RepoKey::check]: a bad one fails closed, nothing
/// downloaded or replaced); the index only when no cached copy has entry.json's SHA-256 (then
/// downloaded and checked; [repo_package] removes the repo's older copies after its read). An
/// index that didn't match entry.json [MISMATCHES_TO_REFUSE] times in a row is downloaded again
/// only when `forced`. A signed entry.json whose `timestamp` is below `not_before` (the newest this
/// server accepted for the repo, `fdroid_repo_state`; 0 = none) is refused as a rollback - an old,
/// genuinely signed entry.jar replayed to freeze or roll the repo back (S4 fix round M1).
/// `Ok` is the path, the signer and entry.json's timestamp.
pub async fn index_file(
    client: &reqwest::Client,
    repo: &Repo,
    cache_dir: &Path,
    key: &RepoKey,
    not_before: i64,
    forced: bool,
) -> Result<(PathBuf, String, i64), Failure> {
    let entry_url = format!("{}/entry.jar", repo.url);
    let (status, body) = get_small(client, &entry_url).await?;
    if status == reqwest::StatusCode::NOT_FOUND {
        return Err(Failure::new(
            SyncProblem::RepoError,
            format!("{entry_url} answered 404: not an F-Droid repo (index v2) at this address"),
        ));
    }
    if !status.is_success() {
        return Err(Failure::new(
            SyncProblem::RepoUnreachable,
            format!("{entry_url} answered {status}"),
        ));
    }
    let signed = crate::jar_signature::verify_entry_jar(&body).map_err(|why| {
        Failure::new(
            SyncProblem::RepoSignature,
            format!(
                "refused: {why} - the index isn't used, the last good one and the cached release \
                 stay"
            ),
        )
    })?;
    key.check(&signed.signer_sha256)?;
    let entry = parse_entry(&signed.entry_json)?;
    if entry.timestamp < not_before {
        return Err(Failure::new(
            SyncProblem::RepoRollback,
            format!(
                "refused: the repo's signed entry.json is from {} (timestamp {}), older than the \
                 {} (timestamp {not_before}) this server already took - a replayed older index; \
                 the last good one and the cached release stay",
                entry_time(entry.timestamp),
                entry.timestamp,
                entry_time(not_before)
            ),
        ));
    }
    let path = cache_path(cache_dir, &repo.url, &entry.sha256);
    if tokio::fs::metadata(&path)
        .await
        .is_ok_and(|meta| meta.is_file() && meta.len() == entry.size)
    {
        return Ok((path, signed.signer_sha256, entry.timestamp));
    }
    let mismatch_key = (repo.url.clone(), entry.sha256.clone());
    if !forced && index_mismatches(&mismatch_key, None) >= MISMATCHES_TO_REFUSE {
        return Err(Failure::new(
            SyncProblem::ChecksumMismatch,
            format!(
                "the repo's index didn't match entry.json in {MISMATCHES_TO_REFUSE} checks in a row \
                 - not downloaded again until entry.json changes; \"Check Now\" tries again"
            ),
        ));
    }
    tokio::fs::create_dir_all(cache_dir)
        .await
        .map_err(|e| Failure::new(SyncProblem::Server, e.to_string()))?;
    let index_url = format!("{}/{}", repo.url, entry.name);
    let downloaded = tokio::time::timeout(
        INDEX_TOTAL_TIMEOUT,
        download_index(client, &index_url, &path, &entry),
    )
    .await
    .map_err(|_| {
        Failure::new(
            SyncProblem::RepoUnreachable,
            format!(
                "the index download stopped after {} minutes",
                INDEX_TOTAL_TIMEOUT.as_secs() / 60
            ),
        )
    })?;
    match downloaded {
        Ok(()) => {
            index_mismatches(&mismatch_key, Some(false));
            Ok((path, signed.signer_sha256, entry.timestamp))
        }
        Err(err) => {
            if err.problem == SyncProblem::ChecksumMismatch {
                index_mismatches(&mismatch_key, Some(true));
            }
            Err(err)
        }
    }
}

/// An index download that didn't match entry.json this many times in a row (per repo and
/// entry.json SHA-256) isn't downloaded again by the hourly sync (qa-fdroid-source-code Q-3: 67 MB
/// an hour for f-droid.org); "Check Now" (`forced`) still tries. The APK's own count is
/// `tracked_apps`' (`AppSyncs`), with the same number.
pub const MISMATCHES_TO_REFUSE: u32 = 3;

/// The index mismatches in a row, in memory (a restart forgets them, as `AppSyncs` does): `None`
/// reads the count, `Some(true)` adds one, `Some(false)` clears it; returns the count.
fn index_mismatches(key: &(String, String), change: Option<bool>) -> u32 {
    static COUNTS: std::sync::LazyLock<std::sync::Mutex<HashMap<(String, String), u32>>> =
        std::sync::LazyLock::new(Default::default);
    let mut counts = COUNTS
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    match change {
        None => counts.get(key).copied().unwrap_or(0),
        Some(true) => {
            let count = counts.entry(key.clone()).or_insert(0);
            *count += 1;
            *count
        }
        Some(false) => {
            counts.remove(key);
            0
        }
    }
}

/// The package's versions in the repo's current index ([index_file], then [read_package]); then
/// the repo's older cached copies are removed - after the read, so this sync's copy can't go
/// under it. A copy another sync of the same repo removed between its resolve and its read
/// (qa-fdroid-source-code Q-8) is resolved once more, held to the first resolve's key and
/// timestamp. The caller stores [RepoRead::new_key] and [RepoRead::timestamp]
/// (`tracked_apps::pin_repo_key`, `tracked_apps::note_repo_timestamp`).
pub async fn repo_package(
    client: &reqwest::Client,
    repo: &Repo,
    cache_dir: &Path,
    package: &str,
    key: &RepoKey,
    not_before: i64,
    forced: bool,
) -> Result<RepoRead, Failure> {
    let (mut path, signer, mut timestamp) =
        index_file(client, repo, cache_dir, key, not_before, forced).await?;
    let mut read = read_package(path.clone(), package).await?;
    if read.is_none() {
        let held = match key {
            RepoKey::FirstUse => RepoKey::Pinned(signer.clone()),
            other => other.clone(),
        };
        (path, _, timestamp) =
            index_file(client, repo, cache_dir, &held, timestamp, forced).await?;
        read = read_package(path.clone(), package).await?;
    }
    let versions = read.ok_or_else(|| {
        Failure::new(
            SyncProblem::RepoError,
            "the repo's cached index went away twice while it was read",
        )
    })?;
    remove_older_copies(cache_dir, &repo.url, &path).await;
    Ok(RepoRead {
        versions,
        new_key: (*key == RepoKey::FirstUse).then_some(signer),
        timestamp,
    })
}

/// What [repo_package] read.
#[derive(Debug)]
pub struct RepoRead {
    pub versions: Vec<IndexVersion>,
    /// With [RepoKey::FirstUse]: the key to pin; else `None`.
    pub new_key: Option<String>,
    /// The accepted entry.json's `timestamp`: the repo's new `not_before`.
    pub timestamp: i64,
}

/// An entry.json timestamp (ms) as a UTC time for a refusal's detail.
fn entry_time(ms: i64) -> String {
    chrono::DateTime::from_timestamp_millis(ms)
        .map(|at| at.format("%Y-%m-%d %H:%M UTC").to_string())
        .unwrap_or_else(|| "an unreadable time".to_string())
}

/// Streams the index to `path` through a temp file, renamed into place only when it has exactly
/// entry.json's size and SHA-256.
async fn download_index(
    client: &reqwest::Client,
    url: &str,
    path: &Path,
    entry: &EntryIndex,
) -> Result<(), Failure> {
    use SyncProblem::{ChecksumMismatch, RepoError, RepoUnreachable, Server};
    let unreachable = |e: String| Failure::new(RepoUnreachable, format!("{url}: {e}"));
    let mut response = tokio::time::timeout(STALL_TIMEOUT, client.get(url).send())
        .await
        .map_err(|_| unreachable(format!("no answer for {} s", STALL_TIMEOUT.as_secs())))?
        .map_err(|e| unreachable(e.to_string()))?
        .error_for_status()
        .map_err(|e| unreachable(e.to_string()))?;
    if response
        .content_length()
        .is_some_and(|len| len > entry.size)
    {
        return Err(Failure::new(
            RepoError,
            format!(
                "{url} is longer than the {} bytes entry.json lists",
                entry.size
            ),
        ));
    }
    let temp = TempDownload::new(format!(
        "{}.{}.part",
        path.display(),
        crate::handlers::tracked_apps::random_label()
    ));
    let mut file = tokio::fs::File::create(&temp.path)
        .await
        .map_err(|e| Failure::new(Server, format!("can't create {}: {e}", temp.path)))?;
    let mut digest = Sha256::new();
    let mut written: u64 = 0;
    loop {
        let chunk = tokio::time::timeout(STALL_TIMEOUT, response.chunk())
            .await
            .map_err(|_| {
                unreachable(format!(
                    "stalled: no data for {} s",
                    STALL_TIMEOUT.as_secs()
                ))
            })?
            .map_err(|e| unreachable(e.to_string()))?;
        let Some(chunk) = chunk else { break };
        written += chunk.len() as u64;
        if written > entry.size {
            return Err(Failure::new(
                RepoError,
                format!(
                    "{url} is longer than the {} bytes entry.json lists",
                    entry.size
                ),
            ));
        }
        digest.update(&chunk);
        file.write_all(&chunk)
            .await
            .map_err(|e| Failure::new(Server, format!("can't write {}: {e}", temp.path)))?;
    }
    if written != entry.size {
        return Err(Failure::new(
            RepoError,
            format!("{url} has {written} bytes, entry.json lists {}", entry.size),
        ));
    }
    let sha256 = hex::encode(digest.finalize());
    if sha256 != entry.sha256 {
        return Err(Failure::new(
            ChecksumMismatch,
            format!(
                "the index's SHA-256 is {sha256}, entry.json says {} - not used",
                entry.sha256
            ),
        ));
    }
    let server = |e: std::io::Error| Failure::new(Server, e.to_string());
    file.flush().await.map_err(server)?;
    file.sync_all().await.map_err(server)?;
    drop(file);
    tokio::fs::rename(&temp.path, path)
        .await
        .map_err(|e| Failure::new(Server, format!("can't move the index into place: {e}")))?;
    temp.keep();
    Ok(())
}

/// Removes the repo's cached indexes other than `current`. Best-effort.
async fn remove_older_copies(dir: &Path, repo_url: &str, current: &Path) {
    let prefix = format!("{}-", cache_key(repo_url));
    let Ok(mut files) = tokio::fs::read_dir(dir).await else {
        return;
    };
    while let Ok(Some(file)) = files.next_entry().await {
        let name = file.file_name().to_string_lossy().into_owned();
        if name.starts_with(&prefix) && name.ends_with(".json") && file.path() != current {
            tokio::fs::remove_file(file.path()).await.ok();
        }
    }
}

/// One APK of the package in the repo's index.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct IndexVersion {
    /// Lower-case hex; the index's key for the version.
    pub sha256: String,
    pub code: i64,
    pub name: String,
    /// "ws.xsoh.etar_57.apk", at `<repo>/<file>`.
    pub file: String,
    /// Bytes; 0 if the index has none.
    pub size: u64,
    /// In a release channel (a beta): never picked by the index path.
    pub beta: bool,
    /// The APK's signing certificates as the index lists them (`manifest.signer.sha256`, lower-case hex): `None`
    /// when it lists none; `Some` of the readable ones otherwise - empty when none of the listed values is a
    /// SHA-256, which is refused, not skipped (S4 fix L3). Checked against the APK's at the first pin
    /// (`tracked_apps::check_fdroid_package`, Q32).
    pub signers: Option<Vec<String>>,
    /// When the repo added the version (ms since the epoch; the index is signed): design 90's
    /// wait counts from it. `None` when the index has none.
    pub added: Option<i64>,
}

#[derive(Deserialize)]
struct RawPackage {
    #[serde(default)]
    versions: HashMap<String, RawVersion>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct RawVersion {
    /// Any type: a value that isn't a whole number is no time (the wait counts from first sight),
    /// never an unreadable index.
    #[serde(default)]
    added: Option<serde_json::Value>,
    file: RawFile,
    manifest: RawManifest,
    #[serde(default)]
    release_channels: Vec<String>,
}

#[derive(Deserialize)]
struct RawFile {
    name: String,
    #[serde(default)]
    sha256: Option<String>,
    #[serde(default)]
    size: u64,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct RawManifest {
    version_code: i64,
    #[serde(default)]
    version_name: String,
    #[serde(default)]
    signer: Option<RawSigner>,
}

#[derive(Deserialize)]
struct RawSigner {
    #[serde(default)]
    sha256: Vec<String>,
}

/// Reads only `packages.<package>` of an index-v2 document, skipping every other package without
/// keeping it (the whole of f-droid.org's index parsed would be hundreds of MB).
struct IndexSeed<'a>(&'a str);

impl<'de> DeserializeSeed<'de> for IndexSeed<'_> {
    type Value = Option<RawPackage>;

    fn deserialize<D: Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for IndexSeed<'_> {
    type Value = Option<RawPackage>;

    fn expecting(&self, f: &mut std::fmt::Formatter) -> std::fmt::Result {
        f.write_str("an F-Droid index (v2)")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut found = None;
        while let Some(key) = map.next_key::<String>()? {
            if key == "packages" {
                found = map.next_value_seed(PackagesSeed(self.0))?;
            } else {
                map.next_value::<IgnoredAny>()?;
            }
        }
        Ok(found)
    }
}

struct PackagesSeed<'a>(&'a str);

impl<'de> DeserializeSeed<'de> for PackagesSeed<'_> {
    type Value = Option<RawPackage>;

    fn deserialize<D: Deserializer<'de>>(self, deserializer: D) -> Result<Self::Value, D::Error> {
        deserializer.deserialize_map(self)
    }
}

impl<'de> Visitor<'de> for PackagesSeed<'_> {
    type Value = Option<RawPackage>;

    fn expecting(&self, f: &mut std::fmt::Formatter) -> std::fmt::Result {
        f.write_str("the index's packages")
    }

    fn visit_map<A: MapAccess<'de>>(self, mut map: A) -> Result<Self::Value, A::Error> {
        let mut found = None;
        while let Some(key) = map.next_key::<String>()? {
            if key == self.0 {
                found = Some(map.next_value::<RawPackage>()?);
            } else {
                map.next_value::<IgnoredAny>()?;
            }
        }
        Ok(found)
    }
}

/// The package's APKs in an index-v2 document, `None` when the index doesn't have the package. A
/// version whose key isn't a SHA-256, whose `file.sha256` is another, or whose file isn't a plain
/// `.apk` name is left out (never trusted).
pub(crate) fn package_versions(
    reader: impl std::io::Read,
    package: &str,
) -> Result<Option<Vec<IndexVersion>>, serde_json::Error> {
    let mut deserializer = serde_json::Deserializer::from_reader(reader);
    let Some(raw) = IndexSeed(package).deserialize(&mut deserializer)? else {
        return Ok(None);
    };
    let mut versions: Vec<IndexVersion> = raw
        .versions
        .into_iter()
        .filter_map(|(key, version)| {
            let sha256 = sha256_hex(&key)?;
            if let Some(listed) = &version.file.sha256
                && listed.to_ascii_lowercase() != sha256
            {
                return None;
            }
            Some(IndexVersion {
                sha256,
                code: version.manifest.version_code,
                name: version.manifest.version_name,
                file: plain_file_name(&version.file.name, ".apk")?,
                size: version.file.size,
                beta: !version.release_channels.is_empty(),
                signers: version
                    .manifest
                    .signer
                    .filter(|signer| !signer.sha256.is_empty())
                    .map(|signer| signer.sha256.iter().filter_map(|s| sha256_hex(s)).collect()),
                added: version.added.as_ref().and_then(serde_json::Value::as_i64),
            })
        })
        .collect();
    versions.sort_by(|a, b| b.code.cmp(&a.code).then_with(|| a.file.cmp(&b.file)));
    Ok(Some(versions))
}

/// [package_versions] of a cached index file, off the async threads.
/// `Ok(None)`: the cached file is gone (another sync of the repo removed it; [repo_package]
/// resolves it again).
pub async fn read_package(
    path: PathBuf,
    package: &str,
) -> Result<Option<Vec<IndexVersion>>, Failure> {
    let wanted = package.to_string();
    let read = tokio::task::spawn_blocking(move || {
        let file = match std::fs::File::open(&path) {
            Ok(file) => file,
            Err(err) if err.kind() == std::io::ErrorKind::NotFound => return Ok(None),
            Err(err) => return Err(err),
        };
        package_versions(std::io::BufReader::with_capacity(1 << 16, file), &wanted)
            .map(Some)
            .map_err(std::io::Error::other)
    })
    .await
    .map_err(|e| Failure::new(SyncProblem::Server, e.to_string()))?;
    match read {
        Ok(None) => Ok(None),
        Ok(Some(Some(versions))) => Ok(Some(versions)),
        Ok(Some(None)) => Err(Failure::new(
            SyncProblem::NotInRepo,
            format!("the repo's index has no package {package}"),
        )),
        Err(err) => Err(Failure::new(
            SyncProblem::RepoError,
            format!("the repo's index can't be read: {err}"),
        )),
    }
}

/// Removes the cached indexes of every repo not in `repos` (qa-fdroid-source-code Q-8: the last
/// app of a repo removed, or moved to another repo): only files named as [cache_path] names them.
/// At startup and after a delete or a repo change; best-effort.
pub async fn remove_unused_indexes(cache_dir: &Path, repos: &[String]) {
    let keep: std::collections::HashSet<String> = repos.iter().map(|r| cache_key(r)).collect();
    let Ok(mut files) = tokio::fs::read_dir(cache_dir).await else {
        return;
    };
    while let Ok(Some(file)) = files.next_entry().await {
        let name = file.file_name().to_string_lossy().into_owned();
        let Some((key, rest)) = name.split_once('-') else {
            continue;
        };
        let ours = key.len() == 16
            && key.chars().all(|c| c.is_ascii_hexdigit())
            && rest
                .strip_suffix(".json")
                .is_some_and(|sha| sha256_hex(sha).is_some());
        if ours && !keep.contains(key) {
            tokio::fs::remove_file(file.path()).await.ok();
        }
    }
}

/// The version to sync: the one with `code` (the API's pick; the APK named `<id>_<code>.apk`
/// first), else the highest `versionCode` outside a release channel.
pub fn pick<'a>(
    versions: &'a [IndexVersion],
    package: &str,
    code: Option<i64>,
) -> Result<&'a IndexVersion, Failure> {
    match code {
        Some(code) => {
            let named = format!("{package}_{code}.apk");
            versions
                .iter()
                .find(|v| v.code == code && v.file == named)
                .or_else(|| versions.iter().find(|v| v.code == code))
                .ok_or_else(|| {
                    Failure::new(
                        SyncProblem::RepoError,
                        format!("the repo's index has no APK of version {code} of {package}"),
                    )
                })
        }
        None => versions
            .iter()
            .filter(|v| !v.beta)
            .max_by_key(|v| v.code)
            .ok_or_else(|| {
                Failure::new(
                    SyncProblem::NoRelease,
                    format!("the repo lists no stable version of {package}"),
                )
            }),
    }
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;

    #[test]
    fn a_repo_address_is_https_without_its_trailing_slash() {
        assert_eq!(normalize_repo(Lang::En, "").unwrap(), DEFAULT_REPO);
        assert_eq!(normalize_repo(Lang::En, "  ").unwrap(), DEFAULT_REPO);
        assert_eq!(
            normalize_repo(Lang::En, " https://f-droid.org/repo/ ").unwrap(),
            "https://f-droid.org/repo"
        );
        assert_eq!(
            normalize_repo(Lang::En, "https://APT.izzysoft.de/fdroid/repo//").unwrap(),
            "https://apt.izzysoft.de/fdroid/repo"
        );
        // S4 fix L1: a trailing dot is the same host - stored without it, and an older row with it
        // still gets the known key.
        assert_eq!(
            normalize_repo(Lang::En, "https://f-droid.org./repo").unwrap(),
            "https://f-droid.org/repo"
        );
        assert_eq!(
            RepoKey::known("https://F-Droid.org./repo"),
            Some(RepoKey::Known(KNOWN_REPO_KEYS[0].1))
        );
        for refused in [
            "http://f-droid.org/repo",
            "f-droid.org/repo",
            "ftp://f-droid.org/repo",
            "https://user:pw@f-droid.org/repo",
            "https://f-droid.org/repo?x=1",
            "https://f-droid.org/repo#top",
            "javascript:alert(1)",
        ] {
            let error = normalize_repo(Lang::En, refused).unwrap_err();
            assert!(error.contains("https://"), "{refused}: {error}");
            assert!(error.ends_with("Nothing was saved."), "{error}");
        }
        assert!(
            normalize_repo(
                Lang::En,
                &format!("https://f-droid.org/{}", "a".repeat(200))
            )
            .is_err()
        );
        // Q-2: no private, loopback, link-local or tailnet IP literal; names stay allowed.
        for refused in [
            "https://127.0.0.1/repo",
            "https://[::1]/repo",
            "https://169.254.169.254/repo",
            "https://100.100.1.1/repo",
            "https://192.168.1.10/fdroid/repo",
            "https://10.0.0.2:8443/repo",
            "https://[fd00::1]/repo",
        ] {
            let error = normalize_repo(Lang::En, refused).unwrap_err();
            assert!(
                error.contains("private, loopback or link-local"),
                "{refused}: {error}"
            );
            assert_eq!(Repo::from_stored(refused), None, "{refused}");
        }
        for allowed in [
            "https://nas.local/fdroid/repo",
            "https://repo.tail1234.ts.net/repo",
            "https://203.0.113.9/repo",
        ] {
            assert!(normalize_repo(Lang::En, allowed).is_ok(), "{allowed}");
            assert!(Repo::from_stored(allowed).is_some(), "{allowed}");
        }
        assert_eq!(
            parse_package(Lang::En, " ws.xsoh.etar ").unwrap(),
            "ws.xsoh.etar"
        );
        for refused in [
            "etar",
            "ws.xsoh.",
            "ws..etar",
            "ws.xsoh.etar/1",
            "1ws.etar",
            "",
        ] {
            assert!(parse_package(Lang::En, refused).is_err(), "{refused}");
        }
    }

    /// f-droid.org takes the per-package API; every other repo the index alone.
    #[test]
    fn f_droid_org_takes_the_api_and_another_repo_the_index() {
        assert_eq!(
            Repo::from_stored("https://f-droid.org/repo"),
            Some(Repo {
                url: "https://f-droid.org/repo".to_string(),
                api: Some("https://f-droid.org/api/v1/packages".to_string()),
            })
        );
        assert_eq!(
            Repo::from_stored("https://apt.izzysoft.de/fdroid/repo"),
            Some(Repo {
                url: "https://apt.izzysoft.de/fdroid/repo".to_string(),
                api: None,
            })
        );
        assert_eq!(Repo::from_stored("http://f-droid.org/repo"), None);
        assert_eq!(Repo::from_stored("not a url"), None);
        assert_eq!(repo_label("https://f-droid.org/repo"), "F-Droid");
        assert_eq!(
            repo_label("https://apt.izzysoft.de/fdroid/repo"),
            "apt.izzysoft.de"
        );
        assert_eq!(
            package_page("https://f-droid.org/repo", "ws.xsoh.etar").as_deref(),
            Some("https://f-droid.org/packages/ws.xsoh.etar/")
        );
        assert_eq!(
            package_page("https://apt.izzysoft.de/fdroid/repo", "ws.xsoh.etar"),
            None
        );
    }

    #[test]
    fn a_version_name_is_the_tag() {
        assert_eq!(tag_of("1.0.57", 57), "v1.0.57");
        assert_eq!(tag_of("  ", 57), "v57");
        assert_eq!(tag_of("1.0\n57", 57), "v57");
        assert_eq!(tag_of(&"9".repeat(65), 57), "v57");
    }

    #[test]
    fn the_api_suggests_the_version() {
        let answer = |json: &str| serde_json::from_str::<ApiPackage>(json).unwrap();
        let etar = answer(
            r#"{"packageName":"ws.xsoh.etar","suggestedVersionCode":57,"packages":[
                {"versionName":"1.0.58-beta","versionCode":58},
                {"versionName":"1.0.57","versionCode":57},
                {"versionName":"1.0.56","versionCode":56}]}"#,
        );
        assert_eq!(
            pick_api(&etar, "ws.xsoh.etar", false).unwrap(),
            (57, "1.0.57".to_string())
        );
        let no_suggestion = answer(
            r#"{"packageName":"a.b","packages":[{"versionName":"2","versionCode":2},
                {"versionName":"3","versionCode":3}]}"#,
        );
        assert_eq!(
            pick_api(&no_suggestion, "a.b", false).unwrap(),
            (3, "3".to_string())
        );
        let empty = answer(r#"{"packageName":"a.b","packages":[]}"#);
        assert_eq!(
            pick_api(&empty, "a.b", false).unwrap_err().problem,
            SyncProblem::NoRelease
        );
        // "Newest" (2026-12-22): the highest listed code whatever F-Droid suggests - the beta here,
        // which only the index can tell ([the_newest_build_is_the_index_s_highest_stable_one]).
        assert_eq!(
            pick_api(&etar, "ws.xsoh.etar", true).unwrap(),
            (58, "1.0.58-beta".to_string())
        );
    }

    /// "Recommended" or "Newest" (2026-12-22) over the signed index: Newest is the highest build
    /// outside a release channel, never a beta even when the API lists one higher; Recommended the
    /// API's suggestion, but never below the stored release while the index lists it as stable.
    #[test]
    fn the_newest_build_is_the_index_s_highest_stable_one() {
        let sha = |n: u8| format!("{n:02x}").repeat(32);
        let file = |code: i64| format!("com.aurora.store_{code}.apk");
        let index = index_json(&[(
            "com.aurora.store",
            vec![
                (sha(1), 76, "4.8.4", file(76), false),
                (sha(2), 77, "4.8.5", file(77), false),
                (sha(3), 78, "4.8.6", file(78), false),
                (sha(4), 79, "4.9.0-beta", file(79), true),
            ],
        )]);
        let versions = package_versions(index.as_bytes(), "com.aurora.store")
            .unwrap()
            .unwrap();
        let picked = |api: Option<i64>, newest: bool, stored: Option<i64>| {
            let code = fdroid_target(api, newest, stored, &versions);
            pick(&versions, "com.aurora.store", code).unwrap().code
        };
        // Recommended: the suggested 76; Newest: 78, not the beta 79.
        assert_eq!(picked(Some(76), false, None), 76);
        assert_eq!(picked(Some(76), true, None), 78);
        assert_eq!(picked(Some(79), true, Some(78)), 78);
        assert_eq!(picked(None, true, None), 78, "the index path");
        // Newest turned off with 78 stored: 78 stays until the suggestion passes it.
        assert_eq!(picked(Some(76), false, Some(78)), 78);
        assert_eq!(picked(Some(78), false, Some(77)), 78);
        // A stored release the index no longer lists (or lists as a beta) holds nothing: the
        // suggestion, which the sync's own guard keeps from replacing a higher stored one.
        assert_eq!(
            fdroid_target(Some(76), false, Some(80), &versions),
            Some(76)
        );
        assert_eq!(
            fdroid_target(Some(76), false, Some(79), &versions),
            Some(76)
        );
    }

    #[test]
    fn entry_json_names_the_index() {
        let sha = "ab".repeat(32);
        let entry = format!(
            r#"{{"timestamp":1,"version":20002,"index":{{"name":"/index-v2.json","sha256":"{}","size":67000000,"numPackages":4500}},"diffs":{{}}}}"#,
            sha.to_uppercase()
        );
        assert_eq!(
            parse_entry(entry.as_bytes()).unwrap(),
            EntryIndex {
                name: "index-v2.json".to_string(),
                sha256: sha.clone(),
                size: 67_000_000,
                timestamp: 1,
            }
        );
        for (name, sha256, size) in [
            ("/../etc/passwd", sha.as_str(), 10),
            ("/sub/index-v2.json", sha.as_str(), 10),
            ("/index-v2.json", "abc", 10),
            ("/index-v2.json", sha.as_str(), MAX_INDEX_BYTES + 1),
        ] {
            let entry =
                format!(r#"{{"index":{{"name":"{name}","sha256":"{sha256}","size":{size}}}}}"#);
            assert_eq!(
                parse_entry(entry.as_bytes()).unwrap_err().problem,
                SyncProblem::RepoError,
                "{name} {sha256} {size}"
            );
        }
        assert_eq!(
            parse_entry(b"<html>").unwrap_err().problem,
            SyncProblem::RepoError
        );
    }

    /// One version in [index_json]: `(sha256, code, name, file, beta)`.
    pub(crate) type FakeVersion<'a> = (String, i64, &'a str, String, bool);

    /// An index-v2 document: `packages` maps each id to its versions.
    pub(crate) fn index_json(packages: &[(&str, Vec<FakeVersion>)]) -> String {
        let packages: serde_json::Map<String, serde_json::Value> = packages
            .iter()
            .map(|(id, versions)| {
                let versions: serde_json::Map<String, serde_json::Value> = versions
                    .iter()
                    .map(|(sha, code, name, file, beta)| {
                        let mut version = serde_json::json!({
                            "added": 1,
                            "file": {"name": format!("/{file}"), "sha256": sha, "size": 1000},
                            "manifest": {"versionCode": code, "versionName": name,
                                         "usesSdk": {"minSdkVersion": 21}},
                        });
                        if *beta {
                            version["releaseChannels"] = serde_json::json!(["Beta"]);
                        }
                        (sha.clone(), version)
                    })
                    .collect();
                (
                    id.to_string(),
                    serde_json::json!({"metadata": {"name": {"en-US": id}}, "versions": versions}),
                )
            })
            .collect();
        serde_json::json!({"repo": {"name": {"en-US": "Test"}, "timestamp": 1}, "packages": packages})
            .to_string()
    }

    /// The fake repos' signing key: a throwaway P-256 key made once per test run.
    pub(crate) static FAKE_REPO_KEY: std::sync::LazyLock<crate::jar_signature::tests::TestKey> =
        std::sync::LazyLock::new(|| {
            crate::jar_signature::tests::TestKey::new("Vibb fake F-Droid repo (throwaway)")
        });

    /// An in-process F-Droid repo (the GitHub tests' pattern: an axum server on 127.0.0.1): its
    /// entry.json (served in an entry.jar signed by [FAKE_REPO_KEY], or `jar` as it is), index,
    /// per-package API and APKs, and how often each was asked for.
    #[derive(Default)]
    pub(crate) struct FakeRepo {
        pub entry: std::sync::Mutex<String>,
        /// Served as entry.jar instead of the signed entry.json.
        pub jar: std::sync::Mutex<Option<Vec<u8>>>,
        /// The `timestamp` the next [FakeRepo::publish] puts in entry.json (0 by default).
        pub timestamp: std::sync::Mutex<i64>,
        pub index: std::sync::Mutex<Vec<u8>>,
        /// Package -> the API's answer; a package without one is a 404.
        pub api: std::sync::Mutex<HashMap<String, String>>,
        /// File name -> bytes, served at `/repo/<name>`.
        pub files: std::sync::Mutex<HashMap<String, Vec<u8>>>,
        pub entry_gets: std::sync::atomic::AtomicUsize,
        pub index_gets: std::sync::atomic::AtomicUsize,
        pub api_gets: std::sync::atomic::AtomicUsize,
        pub file_gets: std::sync::atomic::AtomicUsize,
        /// When set, an APK is served only after a `notify_one` (a download that takes its time).
        pub file_gate: std::sync::Mutex<Option<std::sync::Arc<tokio::sync::Notify>>>,
    }

    impl FakeRepo {
        /// Serves `index` with an entry.json naming its SHA-256 and size.
        pub fn publish(&self, index: &str) {
            let sha256 = hex::encode(Sha256::digest(index.as_bytes()));
            self.publish_as(index.as_bytes(), &sha256, index.len() as u64);
        }

        /// Serves `index` with an entry.json naming `sha256` and `size`, whatever the index is.
        pub fn publish_as(&self, index: &[u8], sha256: &str, size: u64) {
            let timestamp = *self.timestamp.lock().unwrap();
            *self.index.lock().unwrap() = index.to_vec();
            *self.entry.lock().unwrap() = format!(
                r#"{{"timestamp":{timestamp},"version":20002,"index":{{"name":"/index-v2.json","sha256":"{sha256}","size":{size},"numPackages":1}},"diffs":{{}}}}"#
            );
        }

        pub fn count(counter: &std::sync::atomic::AtomicUsize) -> usize {
            counter.load(std::sync::atomic::Ordering::SeqCst)
        }
    }

    /// Starts a fake repo; its address is `http://<host>:<port>/repo` - on `127.0.0.1` it has the
    /// per-package API ([API_HOSTS]), on `localhost` the sync takes the index path.
    pub(crate) async fn fake_repo(host: &str) -> (String, std::sync::Arc<FakeRepo>) {
        use axum::extract::{Path as UrlPath, State};
        use axum::http::StatusCode;
        use axum::response::IntoResponse;
        use std::sync::atomic::Ordering::SeqCst;
        let fake = std::sync::Arc::new(FakeRepo::default());
        let router =
            axum::Router::new()
                .route(
                    "/repo/{file}",
                    axum::routing::get(
                        |State(fake): State<std::sync::Arc<FakeRepo>>,
                         UrlPath(file): UrlPath<String>| async move {
                            match file.as_str() {
                                "entry.jar" => {
                                    fake.entry_gets.fetch_add(1, SeqCst);
                                    let jar = fake.jar.lock().unwrap().clone();
                                    jar.unwrap_or_else(|| {
                                        crate::jar_signature::tests::signed_jar(
                                            fake.entry.lock().unwrap().as_bytes(),
                                            &FAKE_REPO_KEY,
                                            false,
                                        )
                                    })
                                    .into_response()
                                }
                                "index-v2.json" => {
                                    fake.index_gets.fetch_add(1, SeqCst);
                                    fake.index.lock().unwrap().clone().into_response()
                                }
                                _ => {
                                    fake.file_gets.fetch_add(1, SeqCst);
                                    let gate = fake.file_gate.lock().unwrap().clone();
                                    if let Some(gate) = gate {
                                        gate.notified().await;
                                    }
                                    match fake.files.lock().unwrap().get(&file) {
                                        Some(bytes) => bytes.clone().into_response(),
                                        None => StatusCode::NOT_FOUND.into_response(),
                                    }
                                }
                            }
                        },
                    ),
                )
                .route(
                    "/api/v1/packages/{id}",
                    axum::routing::get(
                        |State(fake): State<std::sync::Arc<FakeRepo>>,
                         UrlPath(id): UrlPath<String>| async move {
                            fake.api_gets.fetch_add(1, SeqCst);
                            match fake.api.lock().unwrap().get(&id) {
                                Some(body) => body.clone().into_response(),
                                None => StatusCode::NOT_FOUND.into_response(),
                            }
                        },
                    ),
                )
                .with_state(fake.clone());
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        tokio::spawn(async move { axum::serve(listener, router).await.unwrap() });
        (format!("http://{host}:{port}/repo"), fake)
    }

    fn cached_files(dir: &Path) -> Vec<String> {
        let mut names: Vec<String> = std::fs::read_dir(dir)
            .map(|files| {
                files
                    .map(|f| f.unwrap().file_name().to_string_lossy().into_owned())
                    .collect()
            })
            .unwrap_or_default();
        names.sort();
        names
    }

    /// [index_file] of a repo without a pin yet: its path.
    async fn index_path(
        client: &reqwest::Client,
        repo: &Repo,
        cache: &Path,
        forced: bool,
    ) -> Result<PathBuf, Failure> {
        index_file(client, repo, cache, &RepoKey::FirstUse, 0, forced)
            .await
            .map(|(path, _, _)| path)
    }

    /// The pins (round S4): f-droid.org's and IzzyOnDroid's hosts take their known keys, any other
    /// repo its pin or the first use; a jar signed by another key than the pin is refused with
    /// both keys named, a bad signature as such - and nothing is downloaded or replaced either way.
    #[tokio::test]
    async fn a_repo_signed_by_another_key_is_refused() {
        assert_eq!(
            RepoKey::known("https://f-droid.org/repo"),
            Some(RepoKey::Known(KNOWN_REPO_KEYS[0].1))
        );
        assert_eq!(
            RepoKey::known("https://apt.izzysoft.de/fdroid/repo"),
            Some(RepoKey::Known(KNOWN_REPO_KEYS[1].1))
        );
        assert_eq!(RepoKey::known("https://fdroid.example.org/repo"), None);
        // The real jars against the known keys.
        for (jar, host) in [
            (crate::jar_signature::tests::FDROID_JAR, "f-droid.org"),
            (crate::jar_signature::tests::IZZY_JAR, "apt.izzysoft.de"),
        ] {
            let signer = crate::jar_signature::verify_entry_jar(jar)
                .unwrap()
                .signer_sha256;
            let key = RepoKey::known(&format!("https://{host}/repo")).unwrap();
            key.check(&signer).unwrap();
            assert_eq!(
                key.check(&FAKE_REPO_KEY.sha256()).unwrap_err().problem,
                SyncProblem::RepoKey
            );
        }
        RepoKey::FirstUse.check(&FAKE_REPO_KEY.sha256()).unwrap();

        let _ = rustls::crypto::ring::default_provider().install_default();
        let (url, fake) = fake_repo("localhost").await;
        let index = index_json(&[(
            "a.b",
            vec![("01".repeat(32), 1, "1", "a.b_1.apk".to_string(), false)],
        )]);
        fake.publish(&index);
        let dir = tempfile::tempdir().unwrap();
        let cache = dir.path().join(CACHE_DIR);
        let repo = Repo::from_stored(&url).unwrap();
        let client = client().unwrap();
        let pinned = RepoKey::Pinned(FAKE_REPO_KEY.sha256());
        let (good, signer, _) = index_file(&client, &repo, &cache, &pinned, 0, false)
            .await
            .unwrap();
        assert_eq!(signer, FAKE_REPO_KEY.sha256());

        // The same entry.json signed by another key: refused, both keys named.
        let other = crate::jar_signature::tests::TestKey::new("Vibb other fake repo (throwaway)");
        let entry = fake.entry.lock().unwrap().clone();
        *fake.jar.lock().unwrap() = Some(crate::jar_signature::tests::signed_jar(
            entry.as_bytes(),
            &other,
            true,
        ));
        let err = index_file(&client, &repo, &cache, &pinned, 0, true)
            .await
            .unwrap_err();
        assert_eq!(err.problem, SyncProblem::RepoKey, "{}", err.detail);
        assert!(
            err.detail.contains(&short_key(&other.sha256())),
            "{}",
            err.detail
        );
        assert!(
            err.detail.contains(&short_key(&FAKE_REPO_KEY.sha256())),
            "{}",
            err.detail
        );

        // A new index named by an entry.json whose jar doesn't verify: refused, never downloaded.
        let newer = index_json(&[(
            "a.b",
            vec![("02".repeat(32), 2, "2", "a.b_2.apk".to_string(), false)],
        )]);
        fake.publish(&newer);
        let jar = crate::jar_signature::tests::signed_jar(
            fake.entry.lock().unwrap().as_bytes(),
            &FAKE_REPO_KEY,
            false,
        );
        let unsigned = crate::jar_signature::tests::jar_of(&[(
            "entry.json",
            fake.entry.lock().unwrap().as_bytes(),
        )]);
        *fake.jar.lock().unwrap() = Some(unsigned);
        let err = index_file(&client, &repo, &cache, &pinned, 0, true)
            .await
            .unwrap_err();
        assert_eq!(err.problem, SyncProblem::RepoSignature, "{}", err.detail);
        assert!(err.detail.contains("isn't signed"), "{}", err.detail);
        assert_eq!(
            FakeRepo::count(&fake.index_gets),
            1,
            "the new index isn't downloaded"
        );
        assert_eq!(
            cached_files(&cache),
            vec![good.file_name().unwrap().to_string_lossy().into_owned()]
        );
        // Signed again: the new index is used.
        *fake.jar.lock().unwrap() = Some(jar);
        let (newest, _, _) = index_file(&client, &repo, &cache, &pinned, 0, false)
            .await
            .unwrap();
        assert_ne!(newest, good);
    }

    /// S4 fix round M1: a genuinely signed entry.json older than the newest one taken is refused
    /// as a rollback - nothing downloaded, the cached index stays; the same timestamp again and a
    /// newer one are taken, and the repo's read carries the timestamp to store.
    #[tokio::test]
    async fn an_older_signed_entry_is_refused() {
        let _ = rustls::crypto::ring::default_provider().install_default();
        let (url, fake) = fake_repo("localhost").await;
        let index = |code: i64| {
            index_json(&[(
                "a.b",
                vec![(
                    format!("{code:02x}").repeat(32),
                    code,
                    "1",
                    format!("a.b_{code}.apk"),
                    false,
                )],
            )])
        };
        let dir = tempfile::tempdir().unwrap();
        let cache = dir.path().join(CACHE_DIR);
        let repo = Repo::from_stored(&url).unwrap();
        let client = client().unwrap();
        let key = RepoKey::Pinned(FAKE_REPO_KEY.sha256());
        *fake.timestamp.lock().unwrap() = 1_760_000_000_000;
        fake.publish(&index(2));
        let read = repo_package(&client, &repo, &cache, "a.b", &key, 0, false)
            .await
            .unwrap();
        assert_eq!(
            (read.versions[0].code, read.timestamp),
            (2, 1_760_000_000_000)
        );
        let taken = cached_files(&cache);

        // The repo's older entry.jar, its signature good: refused, never downloaded.
        *fake.timestamp.lock().unwrap() = 1_750_000_000_000;
        fake.publish(&index(1));
        let err = repo_package(&client, &repo, &cache, "a.b", &key, read.timestamp, true)
            .await
            .unwrap_err();
        assert_eq!(err.problem, SyncProblem::RepoRollback, "{}", err.detail);
        assert!(err.detail.contains("2025-06-15"), "{}", err.detail);
        assert_eq!(FakeRepo::count(&fake.index_gets), 1, "not downloaded");
        assert_eq!(cached_files(&cache), taken, "the last good index stays");

        // The same timestamp is the same entry: taken; a newer one too.
        *fake.timestamp.lock().unwrap() = 1_760_000_000_000;
        fake.publish(&index(2));
        repo_package(&client, &repo, &cache, "a.b", &key, read.timestamp, false)
            .await
            .unwrap();
        *fake.timestamp.lock().unwrap() = 1_770_000_000_000;
        fake.publish(&index(3));
        let newer = repo_package(&client, &repo, &cache, "a.b", &key, read.timestamp, false)
            .await
            .unwrap();
        assert_eq!(
            (newer.versions[0].code, newer.timestamp),
            (3, 1_770_000_000_000)
        );
    }

    /// The index is downloaded only when entry.json names another SHA-256, checked against it
    /// before it is used, and the repo's older copy goes once a new one is in place.
    #[tokio::test]
    async fn the_index_is_cached_by_the_entrys_hash() {
        // As `main` (and `TestApp::new`) do: reqwest's rustls needs the process-wide provider.
        let _ = rustls::crypto::ring::default_provider().install_default();
        let (url, fake) = fake_repo("127.0.0.1").await;
        let sha = |n: u8| format!("{n:02x}").repeat(32);
        let v1 = index_json(&[(
            "a.b",
            vec![(sha(1), 1, "1", "a.b_1.apk".to_string(), false)],
        )]);
        fake.publish(&v1);
        let dir = tempfile::tempdir().unwrap();
        let cache = dir.path().join(CACHE_DIR);
        let repo = Repo::from_stored(&url).unwrap();
        let client = client().unwrap();

        let names = |paths: &[&PathBuf]| -> Vec<String> {
            let mut names: Vec<String> = paths
                .iter()
                .map(|p| p.file_name().unwrap().to_string_lossy().into_owned())
                .collect();
            names.sort();
            names
        };

        let first = index_path(&client, &repo, &cache, false).await.unwrap();
        assert_eq!(FakeRepo::count(&fake.index_gets), 1);
        let read = read_package(first.clone(), "a.b").await.unwrap().unwrap();
        assert_eq!(read[0].code, 1);
        // Unchanged: entry.json asked again, the index not.
        let again = index_path(&client, &repo, &cache, false).await.unwrap();
        assert_eq!(again, first);
        assert_eq!(FakeRepo::count(&fake.entry_gets), 2);
        assert_eq!(FakeRepo::count(&fake.index_gets), 1, "no re-download");

        // A new index: downloaded again; the older copy stays until a read of the new one is
        // done (Q-8: another sync may still read it), then goes.
        let v2 = index_json(&[(
            "a.b",
            vec![(sha(2), 2, "2", "a.b_2.apk".to_string(), false)],
        )]);
        fake.publish(&v2);
        let second = index_path(&client, &repo, &cache, false).await.unwrap();
        assert_ne!(second, first);
        assert_eq!(FakeRepo::count(&fake.index_gets), 2, "re-downloaded");
        assert_eq!(cached_files(&cache), names(&[&first, &second]));
        let read = repo_package(&client, &repo, &cache, "a.b", &RepoKey::FirstUse, 0, false)
            .await
            .unwrap();
        assert_eq!(read.versions[0].code, 2);
        assert_eq!(read.new_key, Some(FAKE_REPO_KEY.sha256()), "the key to pin");
        assert_eq!(cached_files(&cache), names(&[&second]));
        assert_eq!(FakeRepo::count(&fake.index_gets), 2, "the cached copy read");
        // A copy removed between the resolve and the read is resolved again (the race, Q-8).
        assert_eq!(read_package(first.clone(), "a.b").await.unwrap(), None);

        // An index that isn't what entry.json says: refused, nothing kept, the good copy stays.
        let tampered = v2.replace("\"2\"", "\"3\"");
        assert_eq!(tampered.len(), v2.len());
        fake.publish_as(tampered.as_bytes(), &sha(9), tampered.len() as u64);
        let err = index_path(&client, &repo, &cache, false).await.unwrap_err();
        assert_eq!(err.problem, SyncProblem::ChecksumMismatch, "{}", err.detail);
        assert!(err.detail.contains("entry.json says"), "{}", err.detail);
        assert_eq!(
            cached_files(&cache),
            names(&[&second]),
            "no .part file, no unverified index"
        );
        // Q-3: three mismatches in a row, then the hourly sync stops downloading it; Check Now
        // (forced) still tries.
        for _ in 0..2 {
            index_path(&client, &repo, &cache, false).await.unwrap_err();
        }
        assert_eq!(FakeRepo::count(&fake.index_gets), 5);
        let err = index_path(&client, &repo, &cache, false).await.unwrap_err();
        assert_eq!(err.problem, SyncProblem::ChecksumMismatch);
        assert!(err.detail.contains("3 checks in a row"), "{}", err.detail);
        assert_eq!(FakeRepo::count(&fake.index_gets), 5, "not downloaded again");
        index_path(&client, &repo, &cache, true).await.unwrap_err();
        assert_eq!(FakeRepo::count(&fake.index_gets), 6, "Check Now tries");
        // Longer or shorter than entry.json lists: refused too.
        let real = hex::encode(Sha256::digest(v2.as_bytes()));
        fake.publish_as(v2.as_bytes(), &real, v2.len() as u64 + 5);
        let err = index_path(&client, &repo, &cache, false).await.unwrap_err();
        assert_eq!(err.problem, SyncProblem::RepoError, "{}", err.detail);
        fake.publish_as(v2.as_bytes(), &real, v2.len() as u64 - 5);
        let err = index_path(&client, &repo, &cache, false).await.unwrap_err();
        assert_eq!(err.problem, SyncProblem::RepoError, "{}", err.detail);

        // Another repo's copy is its own file; removing the repos no app uses (Q-8) leaves the
        // other one's and files that aren't a cached index.
        let (other_url, other) = fake_repo("localhost").await;
        other.publish(&v1);
        let other_path = index_path(
            &client,
            &Repo::from_stored(&other_url).unwrap(),
            &cache,
            false,
        )
        .await
        .unwrap();
        assert_ne!(other_path, second);
        assert!(second.exists());
        std::fs::write(cache.join("notes.txt"), b"x").unwrap();
        remove_unused_indexes(&cache, std::slice::from_ref(&other_url)).await;
        assert!(!second.exists());
        assert!(other_path.exists());
        assert!(cache.join("notes.txt").exists());
        remove_unused_indexes(&cache, &[]).await;
        assert!(!other_path.exists());

        // No repo there: "the repo didn't answer"; a page without entry.json: not a repo.
        let gone = Repo::from_stored("http://127.0.0.1:9/repo").unwrap();
        assert_eq!(
            index_path(&client, &gone, &cache, false)
                .await
                .unwrap_err()
                .problem,
            SyncProblem::RepoUnreachable
        );
        let not_a_repo = Repo::from_stored(&url.replace("/repo", "/nothing")).unwrap();
        assert_eq!(
            index_path(&client, &not_a_repo, &cache, false)
                .await
                .unwrap_err()
                .problem,
            SyncProblem::RepoError
        );
    }

    /// Q-7 (M21): entry.jar or an API answer over 1 MiB is refused, not read on.
    #[tokio::test]
    async fn a_small_document_over_1_mib_is_refused() {
        let _ = rustls::crypto::ring::default_provider().install_default();
        let (url, fake) = fake_repo("127.0.0.1").await;
        let client = client().unwrap();
        let repo = Repo::from_stored(&url).unwrap();
        let big = format!(
            r#"{{"packageName":"a.b","suggestedVersionCode":1,"packages":[],"pad":"{}"}}"#,
            "x".repeat(MAX_SMALL_BYTES)
        );
        fake.api
            .lock()
            .unwrap()
            .insert("a.b".to_string(), big.clone());
        let err = api_package(&client, repo.api.as_deref().unwrap(), "a.b")
            .await
            .err()
            .unwrap();
        assert_eq!(err.problem, SyncProblem::RepoError);
        assert!(err.detail.contains("is over 1024 KB"), "{}", err.detail);
        *fake.jar.lock().unwrap() = Some(big.into_bytes());
        let dir = tempfile::tempdir().unwrap();
        let err = index_path(&client, &repo, dir.path(), false)
            .await
            .unwrap_err();
        assert_eq!(err.problem, SyncProblem::RepoError);
        assert!(err.detail.contains("is over 1024 KB"), "{}", err.detail);
        // Just under the cap is read (and is then just not an answer F-Droid gives).
        let fits = format!(
            r#"{{"packageName":"a.b","suggestedVersionCode":1,"packages":[{{"versionName":"1","versionCode":1}}],"pad":"{}"}}"#,
            "x".repeat(MAX_SMALL_BYTES - 200)
        );
        fake.api.lock().unwrap().insert("a.b".to_string(), fits);
        let answer = api_package(&client, repo.api.as_deref().unwrap(), "a.b")
            .await
            .ok()
            .unwrap();
        assert_eq!(
            pick_api(&answer, "a.b", false).unwrap(),
            (1, "1".to_string())
        );
    }

    /// Q-1: the redirect rule as the downloads use it, on the loopback fake - 5 hops are followed,
    /// a 6th is refused.
    #[tokio::test]
    async fn a_chain_of_six_redirects_is_refused() {
        let _ = rustls::crypto::ring::default_provider().install_default();
        let router = axum::Router::new().route(
            "/r/{n}",
            axum::routing::get(
                |axum::extract::Path(n): axum::extract::Path<u32>| async move {
                    use axum::response::IntoResponse;
                    if n == 0 {
                        "here".into_response()
                    } else {
                        axum::response::Redirect::temporary(&format!("/r/{}", n - 1))
                            .into_response()
                    }
                },
            ),
        );
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move { axum::serve(listener, router).await.unwrap() });
        let client = client().unwrap();
        let five = client
            .get(format!("http://{addr}/r/5"))
            .send()
            .await
            .unwrap();
        assert_eq!(five.text().await.unwrap(), "here");
        let six = client
            .get(format!("http://{addr}/r/6"))
            .send()
            .await
            .unwrap_err();
        assert!(six.is_redirect(), "{six:?}");
        assert!(
            format!("{six:?}").contains("more than 5 redirects"),
            "{six:?}"
        );
    }

    #[test]
    fn only_the_package_is_read_from_the_index() {
        let sha = |n: u8| format!("{n:02x}").repeat(32);
        let index = index_json(&[
            (
                "org.other",
                vec![(sha(1), 9, "9", "org.other_9.apk".to_string(), false)],
            ),
            (
                "ws.xsoh.etar",
                vec![
                    (
                        sha(2),
                        56,
                        "1.0.56",
                        "ws.xsoh.etar_56.apk".to_string(),
                        false,
                    ),
                    (
                        sha(3),
                        57,
                        "1.0.57",
                        "ws.xsoh.etar_57.apk".to_string(),
                        false,
                    ),
                    (
                        sha(4),
                        58,
                        "1.0.58-beta",
                        "ws.xsoh.etar_58.apk".to_string(),
                        true,
                    ),
                    // Not trusted: a key that isn't a hash, a file that's a path.
                    (
                        "nothex".to_string(),
                        99,
                        "x",
                        "ws.xsoh.etar_99.apk".to_string(),
                        false,
                    ),
                    (sha(5), 98, "x", "../ws.xsoh.etar_98.apk".to_string(), false),
                ],
            ),
        ]);
        let versions = package_versions(index.as_bytes(), "ws.xsoh.etar")
            .unwrap()
            .unwrap();
        assert_eq!(
            versions.iter().map(|v| v.code).collect::<Vec<_>>(),
            [58, 57, 56]
        );
        // The index path: the highest stable code; the API's code: that one.
        let newest = pick(&versions, "ws.xsoh.etar", None).unwrap();
        assert_eq!(
            (newest.code, newest.name.as_str(), newest.file.as_str()),
            (57, "1.0.57", "ws.xsoh.etar_57.apk")
        );
        assert_eq!(newest.sha256, sha(3));
        assert_eq!(
            pick(&versions, "ws.xsoh.etar", Some(56)).unwrap().sha256,
            sha(2)
        );
        assert_eq!(
            pick(&versions, "ws.xsoh.etar", Some(60))
                .unwrap_err()
                .problem,
            SyncProblem::RepoError
        );
        assert_eq!(package_versions(index.as_bytes(), "a.b").unwrap(), None);
        // Q-7 (M26): two APKs of one code - the one named <id>_<code>.apk is picked, whichever
        // comes first in the list.
        let two = index_json(&[(
            "ws.xsoh.etar",
            vec![
                (sha(6), 57, "1.0.57", "aaa_57.apk".to_string(), false),
                (
                    sha(3),
                    57,
                    "1.0.57",
                    "ws.xsoh.etar_57.apk".to_string(),
                    false,
                ),
            ],
        )]);
        let versions = package_versions(two.as_bytes(), "ws.xsoh.etar")
            .unwrap()
            .unwrap();
        assert_eq!(versions[0].file, "aaa_57.apk", "the other file first");
        assert_eq!(
            pick(&versions, "ws.xsoh.etar", Some(57)).unwrap().file,
            "ws.xsoh.etar_57.apk"
        );
        // A listed file hash that isn't the key: left out.
        let mismatched = index.replace(&format!(r#""sha256":"{}""#, sha(3)), r#""sha256":"00""#);
        let versions = package_versions(mismatched.as_bytes(), "ws.xsoh.etar")
            .unwrap()
            .unwrap();
        assert!(versions.iter().all(|v| v.code != 57));
    }
}

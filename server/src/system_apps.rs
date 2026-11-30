//! Design 149 (`docs/design/149-system-apps-on-the-parents-tick.md` at the monorepo root): a system app on the phone
//! but not installed for its user (an OEM setup's skip, a `pm uninstall --user 0`) is installed only on the parent's
//! tick. The ticks (`device_policy.install_system_apps_json`, migration 0190) are written only by Device › Apps' switch
//! ([set_parent_tick], in `devices::toggle_app`'s transaction); the policy serves them intersected with the allowlist
//! ([served]); every page that lists or counts allowed apps reads [allowed_on_phone].

use std::collections::{BTreeSet, HashSet};

use crate::models::{DevicePolicy, InstalledApp};

/// The ticks as stored: NULL is none; a corrupt value is read as none (logged; nothing is installed), and the next
/// toggle overwrites it with a valid list.
pub(crate) fn ticks_of(device_id: i64, json: Option<&str>) -> BTreeSet<String> {
    match json.map(serde_json::from_str::<BTreeSet<String>>) {
        None => BTreeSet::new(),
        Some(Ok(ticks)) => ticks,
        Some(Err(err)) => {
            tracing::warn!(device_id, %err, "the parent's install ticks are unreadable: read as none");
            BTreeSet::new()
        }
    }
}

/// [ticks_of] for a phone's policy row.
pub(crate) fn ticks(policy: &DevicePolicy) -> BTreeSet<String> {
    ticks_of(policy.device_id, policy.install_system_apps_json.as_deref())
}

/// Records (`on`) or drops the parent's tick of `package`, on a connection already in the caller's transaction (the
/// allowlist edit's `BEGIN IMMEDIATE`). Returns whether the set changed; a corrupt stored value is overwritten with a
/// valid list either way. A phone without a policy row changes nothing (the allowlist edit refuses it first).
pub(crate) async fn set_parent_tick(
    conn: &mut sqlx::SqliteConnection,
    device_id: i64,
    package: &str,
    on: bool,
) -> Result<bool, sqlx::Error> {
    let stored: Option<Option<String>> = sqlx::query_scalar(
        "SELECT install_system_apps_json FROM device_policy WHERE device_id = ?",
    )
    .bind(device_id)
    .fetch_optional(&mut *conn)
    .await?;
    let Some(stored) = stored else {
        return Ok(false);
    };
    let corrupt = stored
        .as_deref()
        .is_some_and(|json| serde_json::from_str::<BTreeSet<String>>(json).is_err());
    let mut ticks = ticks_of(device_id, stored.as_deref());
    let changed = if on {
        ticks.insert(package.to_string())
    } else {
        ticks.remove(package)
    };
    if !changed && !corrupt {
        return Ok(false);
    }
    let json = serde_json::to_string(&ticks).expect("a set of strings always serializes");
    sqlx::query(
        "UPDATE device_policy SET install_system_apps_json = ?, updated_at = datetime('now') \
         WHERE device_id = ?",
    )
    .bind(&json)
    .bind(device_id)
    .execute(&mut *conn)
    .await?;
    Ok(changed)
}

/// The policy's `install_system_apps`: the ticked packages of the allowlist, in its order, each once; `[]` for an
/// unmanaged phone (`None`). The phone installs those that are system apps not installed for its user.
pub(crate) fn served(allowlist: Option<&[String]>, ticks: &BTreeSet<String>) -> Vec<String> {
    let mut seen = HashSet::new();
    allowlist
        .unwrap_or_default()
        .iter()
        .filter(|package| ticks.contains(*package) && seen.insert(package.as_str()))
        .cloned()
        .collect()
}

/// Whether the last report leaves an allowlisted `package` allowed on the phone: it isn't reported `not_installed`,
/// or the parent ticked it (the phone installs it).
pub(crate) fn on_phone(
    package: &str,
    ticks: &BTreeSet<String>,
    installed: &[InstalledApp],
) -> bool {
    ticks.contains(package)
        || !installed
            .iter()
            .any(|app| app.not_installed && app.package_name == package)
}

/// §4's one rule: the allowlist minus every package the last report marks `not_installed` that the parent didn't tick.
/// A bootstrapped duplicate (the AOSP clock beside Google's) is then not allowed on any page; the stored list keeps it.
pub(crate) fn allowed_on_phone(
    allowlist: &[String],
    ticks: &BTreeSet<String>,
    installed: &[InstalledApp],
) -> HashSet<String> {
    allowlist
        .iter()
        .filter(|package| on_phone(package, ticks, installed))
        .cloned()
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn app(package: &str, not_installed: bool) -> InstalledApp {
        serde_json::from_value(serde_json::json!({
            "package_name": package,
            "label": package,
            "preinstalled": true,
            "not_installed": not_installed,
        }))
        .unwrap()
    }

    fn set(packages: &[&str]) -> BTreeSet<String> {
        packages.iter().map(|p| p.to_string()).collect()
    }

    fn list(packages: &[&str]) -> Vec<String> {
        packages.iter().map(|p| p.to_string()).collect()
    }

    #[test]
    fn allowed_on_phone_drops_an_unticked_not_installed_package() {
        let installed = [
            app("com.google.android.deskclock", false),
            app("com.android.deskclock", true),
            app("com.android.camera2", true),
        ];
        let allowlist = list(&[
            "com.google.android.deskclock",
            "com.android.deskclock",
            "com.android.camera2",
            "org.example.unreported",
        ]);
        let allowed = allowed_on_phone(&allowlist, &set(&["com.android.camera2"]), &installed);
        let mut allowed: Vec<_> = allowed.into_iter().collect();
        allowed.sort();
        assert_eq!(
            allowed,
            [
                "com.android.camera2",
                "com.google.android.deskclock",
                "org.example.unreported"
            ]
        );
        // A tick off the allowlist allows nothing.
        assert!(allowed_on_phone(&[], &set(&["com.android.deskclock"]), &installed).is_empty());
    }

    #[test]
    fn served_is_the_ticked_allowlist_in_its_order() {
        let ticks = set(&["b", "a", "z"]);
        assert_eq!(
            served(Some(&list(&["a", "c", "b", "a"])), &ticks),
            ["a", "b"]
        );
        assert!(served(None, &ticks).is_empty());
        assert!(served(Some(&list(&["a"])), &BTreeSet::new()).is_empty());
    }

    #[test]
    fn a_corrupt_or_missing_set_reads_as_none() {
        assert!(ticks_of(1, None).is_empty());
        assert!(ticks_of(1, Some("{\"a\":1}")).is_empty());
        assert!(ticks_of(1, Some("not json")).is_empty());
        assert_eq!(ticks_of(1, Some("[\"a\",\"b\"]")), set(&["a", "b"]));
    }
}

//! Updater logic, a port of Kotlin `UpdateChecker`: semantic versions, GitHub release JSON,
//! APK asset choice, newest release in a list, and the update pill state machine.

use serde_json::Value;

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord)]
pub struct Version {
    pub major: u64,
    pub minor: u64,
    pub patch: u64,
}

impl std::fmt::Display for Version {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{}.{}.{}", self.major, self.minor, self.patch)
    }
}

/// "v0.3.14", "0.3.14", "Swype 0.3.14", "0.3" -> Version. Suffixes ("-rc1", "+build") are dropped.
/// Tags that are not versions (e.g. "models-v1") give None.
pub fn parse_version(raw: Option<&str>) -> Option<Version> {
    let t = raw?.trim();
    let lower = t.to_lowercase();
    let mut s = lower.as_str();
    if let Some(rest) = s.strip_prefix("swype") {
        // regex `swype\s+`: at least one whitespace char required
        let trimmed = rest.trim_start();
        if trimmed.len() == rest.len() {
            return None;
        }
        s = trimmed;
    }
    if let Some(rest) = s.strip_prefix('v') {
        s = rest;
    }
    // optional suffix starting with '-' or '+'
    let core = match s.find(['-', '+']) {
        Some(i) => {
            let (c, suf) = s.split_at(i);
            let _ = suf; // suffix "[-+].*": a bare "-" or "+" is allowed, like Kotlin
            c
        }
        None => s,
    };
    // The regex suffix is `[-+].*`, which also allows a bare "-" ; handle that: if suffix is "-" only, fine.
    let core = if core.is_empty() { return None } else { core };
    let parts: Vec<&str> = core.split('.').collect();
    if parts.len() > 3 {
        return None;
    }
    let mut nums = [0u64; 3];
    for (i, p) in parts.iter().enumerate() {
        if p.is_empty() || !p.bytes().all(|b| b.is_ascii_digit()) {
            return None;
        }
        nums[i] = p.parse::<u64>().ok()?;
    }
    Some(Version {
        major: nums[0],
        minor: nums[1],
        patch: nums[2],
    })
}

pub fn is_newer(remote: Option<Version>, current: Option<Version>) -> bool {
    matches!((remote, current), (Some(r), Some(c)) if r > c)
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Release {
    pub version: Version,
    pub apk_url: String,
    pub apk_name: String,
    pub size: i64,
}

impl Release {
    pub fn to_json(&self) -> Value {
        serde_json::json!({
            "version": self.version.to_string(),
            "apkUrl": self.apk_url,
            "apkName": self.apk_name,
            "size": self.size,
        })
    }
}

fn truthy(o: &serde_json::Map<String, Value>, k: &str) -> bool {
    // org.json optBoolean: booleans, or strings "true" (ignore case)
    match o.get(k) {
        Some(Value::Bool(b)) => *b,
        Some(Value::String(s)) => s.eq_ignore_ascii_case("true"),
        _ => false,
    }
}

fn jstr(o: &serde_json::Map<String, Value>, k: &str) -> String {
    match o.get(k) {
        None | Some(Value::Null) => String::new(),
        Some(Value::String(s)) => s.clone(),
        Some(v) => v.to_string(),
    }
}

/// One GitHub release object -> the installable APK release, or None (drafts, pre-releases, no APK).
pub fn parse_release_value(v: &Value) -> Option<Release> {
    let o = v.as_object()?;
    if truthy(o, "draft") || truthy(o, "prerelease") {
        return None;
    }
    let tag = jstr(o, "tag_name");
    let name = jstr(o, "name");
    let version = parse_version(Some(&tag)).or_else(|| parse_version(Some(&name)))?;
    let assets = o.get("assets")?.as_array()?;
    let mut best: Option<&serde_json::Map<String, Value>> = None;
    for a in assets {
        let a = match a.as_object() {
            Some(a) => a,
            None => continue,
        };
        let an = jstr(a, "name");
        if !an.to_lowercase().ends_with(".apk") {
            continue;
        }
        let state = if a.contains_key("state") {
            jstr(a, "state")
        } else {
            "uploaded".to_string()
        };
        if state != "uploaded" {
            continue;
        }
        let prefer = match best {
            None => true,
            Some(b) => {
                an.to_lowercase().starts_with("swype")
                    && !jstr(b, "name").to_lowercase().starts_with("swype")
            }
        };
        if prefer {
            best = Some(a);
        }
    }
    let apk = best?;
    let url = jstr(apk, "browser_download_url");
    if !url.starts_with("https://") {
        return None;
    }
    let size = match apk.get("size") {
        Some(Value::Number(n)) => n
            .as_i64()
            .or_else(|| n.as_f64().map(|f| f as i64))
            .unwrap_or(-1),
        Some(Value::String(s)) => s.trim().parse::<i64>().unwrap_or(-1),
        _ => -1,
    };
    Some(Release {
        version,
        apk_url: url,
        apk_name: jstr(apk, "name"),
        size,
    })
}

pub fn parse_release(json: &str) -> Option<Release> {
    let v: Value = serde_json::from_str(json).ok()?;
    parse_release_value(&v)
}

/// A release list -> the highest-versioned APK release (robust if /releases/latest is the models release).
pub fn newest_in_list(json: &str) -> Option<Release> {
    let v: Value = serde_json::from_str(json).ok()?;
    let arr = v.as_array()?;
    // Kotlin maxByOrNull returns the FIRST maximal element; keep the first on ties.
    let mut best: Option<Release> = None;
    for r in arr.iter().filter_map(parse_release_value) {
        if best.as_ref().is_none_or(|b| r.version > b.version) {
            best = Some(r);
        }
    }
    best
}

// ---------- pill state machine ----------

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Phase {
    Hidden,
    Available,
    Downloading,
    Ready,
    NeedsPermission,
    Error,
}

impl Phase {
    pub fn name(self) -> &'static str {
        match self {
            Phase::Hidden => "HIDDEN",
            Phase::Available => "AVAILABLE",
            Phase::Downloading => "DOWNLOADING",
            Phase::Ready => "READY",
            Phase::NeedsPermission => "NEEDS_PERMISSION",
            Phase::Error => "ERROR",
        }
    }
    pub fn parse(s: &str) -> Option<Phase> {
        Some(match s {
            "HIDDEN" => Phase::Hidden,
            "AVAILABLE" => Phase::Available,
            "DOWNLOADING" => Phase::Downloading,
            "READY" => Phase::Ready,
            "NEEDS_PERMISSION" => Phase::NeedsPermission,
            "ERROR" => Phase::Error,
            _ => return None,
        })
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Ui {
    pub phase: Phase,
    pub version: Option<Version>,
    pub progress: i32,
}

impl Default for Ui {
    fn default() -> Self {
        Ui {
            phase: Phase::Hidden,
            version: None,
            progress: -1,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Event {
    Checked(Option<Version>),
    Tap,
    Progress(i32),
    Downloaded,
    Failed,
    NeedsPermission,
    PermissionGranted,
    Installed,
}

pub fn reduce(ui: Ui, e: Event) -> Ui {
    use Phase::*;
    match e {
        Event::Checked(newer) => {
            if matches!(ui.phase, Downloading | Ready | NeedsPermission) {
                ui
            } else if newer.is_none() {
                Ui::default()
            } else {
                Ui {
                    phase: Available,
                    version: newer,
                    progress: -1,
                }
            }
        }
        Event::Tap => match ui.phase {
            Available | Error => Ui {
                phase: Downloading,
                progress: -1,
                ..ui
            },
            _ => ui,
        },
        Event::Progress(p) => {
            if ui.phase == Downloading {
                Ui {
                    progress: p.clamp(-1, 100),
                    ..ui
                }
            } else {
                ui
            }
        }
        Event::Downloaded => {
            if ui.phase == Downloading {
                Ui {
                    phase: Ready,
                    progress: 100,
                    ..ui
                }
            } else {
                ui
            }
        }
        Event::Failed => {
            if ui.phase == Downloading {
                Ui {
                    phase: Error,
                    progress: -1,
                    ..ui
                }
            } else {
                ui
            }
        }
        Event::NeedsPermission => {
            if ui.phase == Ready {
                Ui {
                    phase: NeedsPermission,
                    ..ui
                }
            } else {
                ui
            }
        }
        Event::PermissionGranted => {
            if ui.phase == NeedsPermission {
                Ui { phase: Ready, ..ui }
            } else {
                ui
            }
        }
        Event::Installed => Ui::default(),
    }
}

/// Short label inside the pill.
pub fn label(ui: &Ui) -> String {
    let ver = || ui.version.map(|v| v.to_string()).unwrap_or_default();
    match ui.phase {
        Phase::Downloading => {
            if (0..=100).contains(&ui.progress) {
                format!("{}%", ui.progress)
            } else {
                ver()
            }
        }
        Phase::Error => "Retry".to_string(),
        Phase::NeedsPermission => "Allow".to_string(),
        _ => ver(),
    }
}

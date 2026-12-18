//! Accessibility screen scoring, pruning and compression for the model prompt.
//!
//! Kotlin `PhoneActions.describeForModel` prints the first 150 elements in walk order as
//! `[i] kind "label"`. On busy screens (long lists, feeds) that spends prompt tokens on repeated
//! rows and pushes useful controls past the cut. This module scores every element for the task,
//! drops invisible / off-screen / duplicate / empty elements, keeps the best `limit` and restores
//! walk order, and returns the mapping from prompt index back to the original element index so the
//! Kotlin side can still resolve `{"action":"tap","index":N}`.
//!
//! Input: JSON array of elements (or `{"elements":[...], "task": "...", "limit": 150, "screen": [w,h]}`).
//! Element keys: text, desc, hint, id, cls, pkg, clickable, editable, scrollable, password,
//! visible (default true), bounds [l, t, r, b].

use serde_json::{json, Value};
use std::collections::HashSet;

pub const DEFAULT_LIMIT: usize = 150;

#[derive(Debug, Clone, Default)]
pub struct Element {
    pub orig: usize,
    pub text: String,
    pub desc: String,
    pub hint: String,
    pub id: String,
    pub cls: String,
    pub pkg: String,
    pub clickable: bool,
    pub editable: bool,
    pub scrollable: bool,
    pub password: bool,
    pub visible: bool,
    pub bounds: Option<[i64; 4]>,
}

fn s(o: &serde_json::Map<String, Value>, k: &str) -> String {
    match o.get(k) {
        Some(Value::String(v)) => v.clone(),
        Some(Value::Number(n)) => n.to_string(),
        _ => String::new(),
    }
}
fn b(o: &serde_json::Map<String, Value>, k: &str, default: bool) -> bool {
    o.get(k).and_then(Value::as_bool).unwrap_or(default)
}
fn blank(x: &str) -> bool {
    x.trim().is_empty()
}

impl Element {
    fn from_value(v: &Value, orig: usize) -> Option<Element> {
        let o = v.as_object()?;
        let bounds = o.get("bounds").and_then(Value::as_array).and_then(|a| {
            if a.len() == 4 {
                let mut r = [0i64; 4];
                for (i, x) in a.iter().enumerate() {
                    r[i] = x.as_i64().or_else(|| x.as_f64().map(|f| f as i64))?;
                }
                Some(r)
            } else {
                None
            }
        });
        Some(Element {
            orig,
            text: s(o, "text"),
            desc: s(o, "desc"),
            hint: s(o, "hint"),
            id: s(o, "id"),
            cls: s(o, "cls"),
            pkg: s(o, "pkg"),
            clickable: b(o, "clickable", false),
            editable: b(o, "editable", false),
            scrollable: b(o, "scrollable", false),
            password: b(o, "password", false),
            visible: b(o, "visible", true),
            bounds,
        })
    }

    /// Same as Kotlin `UiElement.label()`.
    pub fn label(&self) -> String {
        for x in [&self.text, &self.desc, &self.hint] {
            if !blank(x) {
                return x.clone();
            }
        }
        self.id.rsplit('/').next().unwrap_or("").to_string()
    }

    /// Same as Kotlin `UiElement.kind()`.
    pub fn kind(&self) -> &'static str {
        if self.editable {
            "field"
        } else if self.cls.ends_with("Button") || self.cls.ends_with("ImageButton") {
            "button"
        } else if self.cls.ends_with("CheckBox") || self.cls.ends_with("Switch") {
            "toggle"
        } else if self.clickable {
            "clickable"
        } else if self.scrollable {
            "list"
        } else {
            "text"
        }
    }

    fn interactive(&self) -> bool {
        self.clickable || self.editable || self.scrollable
    }

    fn area(&self) -> i64 {
        match self.bounds {
            Some([l, t, r, b]) => (r - l).max(0) * (b - t).max(0),
            None => 1,
        }
    }
}

/// Lowercase alphanumeric word tokens (Unicode letters kept), for task relevance.
pub fn tokens(s: &str) -> Vec<String> {
    s.split(|c: char| !c.is_alphanumeric())
        .filter(|w| w.chars().count() >= 2)
        .map(|w| w.to_lowercase())
        .collect()
}

#[derive(Debug, Clone)]
pub struct Kept {
    pub index: usize,
    pub orig: usize,
    pub kind: &'static str,
    pub label: String,
    pub score: i64,
    pub line: String,
}

#[derive(Debug, Clone, Default)]
pub struct PruneStats {
    pub input: usize,
    pub dropped_invisible: usize,
    pub dropped_offscreen: usize,
    pub dropped_empty: usize,
    pub dropped_duplicate: usize,
    pub dropped_over_limit: usize,
}

#[derive(Debug, Clone)]
pub struct Pruned {
    pub kept: Vec<Kept>,
    pub stats: PruneStats,
    pub text: String,
}

impl Pruned {
    pub fn to_json(&self) -> Value {
        json!({
            "kept": self.kept.iter().map(|k| json!({
                "index": k.index, "orig": k.orig, "kind": k.kind, "label": k.label, "score": k.score
            })).collect::<Vec<_>>(),
            "map": self.kept.iter().map(|k| k.orig).collect::<Vec<_>>(),
            "text": self.text,
            "stats": {
                "input": self.stats.input,
                "kept": self.kept.len(),
                "droppedInvisible": self.stats.dropped_invisible,
                "droppedOffscreen": self.stats.dropped_offscreen,
                "droppedEmpty": self.stats.dropped_empty,
                "droppedDuplicate": self.stats.dropped_duplicate,
                "droppedOverLimit": self.stats.dropped_over_limit,
            }
        })
    }
}

fn line_for(index: usize, e: &Element, label: &str) -> String {
    // Mirrors Kotlin describeForModel formatting.
    let shown: String = if e.password {
        "(password field)".to_string()
    } else {
        label.chars().take(80).collect()
    };
    let mut out = format!("[{index}] {} \"{shown}\"", e.kind());
    if e.editable && !blank(&e.hint) && e.hint != label {
        let h: String = e.hint.chars().take(40).collect();
        out.push_str(&format!(" hint=\"{h}\""));
    }
    if e.scrollable {
        out.push_str(" scrollable");
    }
    out.push('\n');
    out
}

/// Score + prune. `screen` is optional (width, height) used to drop elements fully outside it.
pub fn prune(elements: &[Element], task: &str, limit: usize, screen: Option<(i64, i64)>) -> Pruned {
    let mut stats = PruneStats {
        input: elements.len(),
        ..Default::default()
    };
    let task_tokens: HashSet<String> = tokens(task).into_iter().collect();
    let mut seen: HashSet<String> = HashSet::new();
    let mut cand: Vec<(&Element, i64, String)> = Vec::new();

    for e in elements {
        if !e.visible {
            stats.dropped_invisible += 1;
            continue;
        }
        if let (Some([l, t, r, b]), Some((w, h))) = (e.bounds, screen) {
            if r <= l || b <= t || r <= 0 || b <= 0 || l >= w || t >= h {
                stats.dropped_offscreen += 1;
                continue;
            }
        } else if e.area() == 0 {
            stats.dropped_offscreen += 1;
            continue;
        }
        let label = e.label();
        if blank(&label) && !e.interactive() {
            stats.dropped_empty += 1;
            continue;
        }
        let key = format!(
            "{}|{}|{:?}|{}",
            e.kind(),
            label.trim().to_lowercase(),
            e.bounds,
            e.pkg
        );
        if !seen.insert(key) {
            stats.dropped_duplicate += 1;
            continue;
        }

        let mut score: i64 = 0;
        if e.editable {
            score += 40;
        }
        if e.clickable {
            score += 30;
        }
        if matches!(e.kind(), "button" | "toggle") {
            score += 10;
        }
        if e.scrollable {
            score += 8;
        }
        if !blank(&label) {
            score += 10;
        } else {
            score -= 10;
        }
        if e.password {
            score += 5;
        }
        if e.pkg == "com.android.systemui" {
            score -= 25;
        }
        let n = label.chars().count();
        if n > 120 {
            score -= 8;
        } // long paragraphs are rarely the target
        if !task_tokens.is_empty() {
            let lt: HashSet<String> = tokens(&format!("{label} {}", e.hint)).into_iter().collect();
            let hits = lt.intersection(&task_tokens).count() as i64;
            score += (hits * 25).min(75);
        }
        cand.push((e, score, label));
    }

    if cand.len() > limit {
        stats.dropped_over_limit = cand.len() - limit;
        // keep the best `limit` by score, ties -> earlier in walk order; then restore walk order
        let mut order: Vec<usize> = (0..cand.len()).collect();
        order.sort_by(|&a, &b| {
            cand[b]
                .1
                .cmp(&cand[a].1)
                .then(cand[a].0.orig.cmp(&cand[b].0.orig))
        });
        let mut keep: HashSet<usize> = order.into_iter().take(limit).collect();
        let mut i = 0;
        cand.retain(|_| {
            let k = keep.remove(&i) || false;
            i += 1;
            k
        });
    }

    let mut text = String::new();
    let kept: Vec<Kept> = cand
        .iter()
        .enumerate()
        .map(|(index, (e, score, label))| {
            let line = line_for(index, e, label);
            text.push_str(&line);
            Kept {
                index,
                orig: e.orig,
                kind: e.kind(),
                label: label.clone(),
                score: *score,
                line,
            }
        })
        .collect();
    Pruned { kept, stats, text }
}

/// JSON entry point. Returns the result JSON, or an error JSON `{"error": "..."}`.
pub fn prune_json(input: &str) -> String {
    let v: Value = match serde_json::from_str(input) {
        Ok(v) => v,
        Err(e) => return json!({"error": format!("bad JSON: {e}")}).to_string(),
    };
    let (arr, task, limit, screen) = match &v {
        Value::Array(a) => (a.clone(), String::new(), DEFAULT_LIMIT, None),
        Value::Object(o) => {
            let a = match o.get("elements").and_then(Value::as_array) {
                Some(a) => a.clone(),
                None => return json!({"error": "missing elements array"}).to_string(),
            };
            let task = o
                .get("task")
                .and_then(Value::as_str)
                .unwrap_or("")
                .to_string();
            let limit = o
                .get("limit")
                .and_then(Value::as_u64)
                .map(|x| x as usize)
                .unwrap_or(DEFAULT_LIMIT);
            let screen = o.get("screen").and_then(Value::as_array).and_then(|s| {
                if s.len() == 2 {
                    Some((s[0].as_i64()?, s[1].as_i64()?))
                } else {
                    None
                }
            });
            (a, task, limit, screen)
        }
        _ => return json!({"error": "expected an array or object"}).to_string(),
    };
    let elements: Vec<Element> = arr
        .iter()
        .enumerate()
        .filter_map(|(i, v)| Element::from_value(v, i))
        .collect();
    prune(&elements, &task, limit, screen).to_json().to_string()
}

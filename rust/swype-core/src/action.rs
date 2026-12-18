//! Agent action parsing, a port of Kotlin `AgentProtocol.parse` (same lenient rules),
//! plus a strict action-plan validator for multi-step plans.

use serde_json::{json, Map, Value};

/// Kotlin `AgentProtocol.MAX_STEPS`.
pub const MAX_STEPS: usize = 20;

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum AgentAction {
    Tap {
        index: Option<u32>,
        label: Option<String>,
    },
    Type {
        index: Option<u32>,
        text: String,
    },
    Scroll {
        down: bool,
    },
    Back,
    Home,
    Open {
        app: String,
    },
    Wait {
        seconds: u32,
    },
    Done {
        answer: String,
    },
    Invalid {
        reason: String,
    },
}

impl AgentAction {
    pub fn kind(&self) -> &'static str {
        match self {
            AgentAction::Tap { .. } => "tap",
            AgentAction::Type { .. } => "type",
            AgentAction::Scroll { .. } => "scroll",
            AgentAction::Back => "back",
            AgentAction::Home => "home",
            AgentAction::Open { .. } => "open",
            AgentAction::Wait { .. } => "wait",
            AgentAction::Done { .. } => "done",
            AgentAction::Invalid { .. } => "invalid",
        }
    }

    pub fn is_valid(&self) -> bool {
        !matches!(self, AgentAction::Invalid { .. })
    }

    /// Stable JSON form used across the C ABI / JNI boundary.
    pub fn to_json(&self) -> Value {
        match self {
            AgentAction::Tap { index, label } => {
                json!({"action": "tap", "index": index, "label": label})
            }
            AgentAction::Type { index, text } => {
                json!({"action": "type", "index": index, "text": text})
            }
            AgentAction::Scroll { down } => {
                json!({"action": "scroll", "direction": if *down { "down" } else { "up" }})
            }
            AgentAction::Back => json!({"action": "back"}),
            AgentAction::Home => json!({"action": "home"}),
            AgentAction::Open { app } => json!({"action": "open", "app": app}),
            AgentAction::Wait { seconds } => json!({"action": "wait", "seconds": seconds}),
            AgentAction::Done { answer } => json!({"action": "done", "answer": answer}),
            AgentAction::Invalid { reason } => json!({"action": "invalid", "reason": reason}),
        }
    }

    /// Human description, same wording as Kotlin `AgentAction.describe()`.
    pub fn describe(&self) -> String {
        match self {
            AgentAction::Tap { index, label } => {
                let mut s = String::from("Tap ");
                if let Some(i) = index {
                    s.push_str(&format!("[{i}] "));
                }
                if let Some(l) = label {
                    s.push_str(&format!("\"{l}\""));
                }
                s
            }
            AgentAction::Type { index, text } => {
                let mut s = format!("Type \"{text}\"");
                if let Some(i) = index {
                    s.push_str(&format!(" into [{i}]"));
                }
                s
            }
            AgentAction::Scroll { down } => {
                if *down { "Scroll down" } else { "Scroll up" }.to_string()
            }
            AgentAction::Back => "Go back".to_string(),
            AgentAction::Home => "Go home".to_string(),
            AgentAction::Open { app } => format!("Open \"{app}\""),
            AgentAction::Wait { seconds } => format!("Wait {seconds}s"),
            AgentAction::Done { .. } => "Done".to_string(),
            AgentAction::Invalid { reason } => format!("Invalid reply: {reason}"),
        }
    }
}

fn invalid(reason: &str) -> AgentAction {
    AgentAction::Invalid {
        reason: reason.to_string(),
    }
}

/// UTF-16 aware substring like Java `String.substring(start, end + 1)` on byte offsets found by
/// `indexOf`/`lastIndexOf`. Rust works on UTF-8, and '{'/'}' are ASCII so byte offsets are safe.
fn extract_object(raw: &str) -> Option<&str> {
    let start = raw.find('{')?;
    let end = raw.rfind('}')?;
    if end <= start {
        return None;
    }
    Some(&raw[start..=end])
}

/// Mimics org.json `JSONObject.optString`: strings as-is, numbers/bools stringified, objects/arrays
/// via toString, null/missing -> "".
fn opt_string(o: &Map<String, Value>, k: &str) -> String {
    match o.get(k) {
        None | Some(Value::Null) => String::new(),
        Some(Value::String(s)) => s.clone(),
        Some(Value::Number(n)) => n.to_string(),
        Some(Value::Bool(b)) => b.to_string(),
        Some(v) => v.to_string(),
    }
}

/// Mimics org.json `JSONObject.optInt(k, default)`: numbers truncated toward zero, numeric strings
/// parsed (decimal int or double), anything else -> default.
fn opt_int(o: &Map<String, Value>, k: &str, default: i64) -> i64 {
    match o.get(k) {
        Some(Value::Number(n)) => {
            if let Some(i) = n.as_i64() {
                i
            } else if let Some(u) = n.as_u64() {
                u.min(i64::MAX as u64) as i64
            } else {
                n.as_f64().map(|f| f.trunc() as i64).unwrap_or(default)
            }
        }
        Some(Value::String(s)) => {
            let t = s.trim();
            if let Ok(i) = t.parse::<i64>() {
                i
            } else if let Ok(f) = t.parse::<f64>() {
                if f.is_finite() {
                    f.trunc() as i64
                } else {
                    default
                }
            } else {
                default
            }
        }
        _ => default,
    }
}

fn has_non_null(o: &Map<String, Value>, k: &str) -> bool {
    matches!(o.get(k), Some(v) if !v.is_null())
}

fn str_field(o: &Map<String, Value>, k: &str) -> String {
    if has_non_null(o, k) {
        opt_string(o, k).trim().to_string()
    } else {
        String::new()
    }
}

/// Port of Kotlin `AgentProtocol.parse(raw)`.
pub fn parse(raw: &str) -> AgentAction {
    let obj = match extract_object(raw) {
        Some(s) => s,
        None => return invalid("no JSON object"),
    };
    let v: Value = match serde_json::from_str(obj) {
        Ok(v) => v,
        Err(_) => return invalid("bad JSON"),
    };
    let o = match v.as_object() {
        Some(o) => o,
        None => return invalid("bad JSON"),
    };
    let index: Option<u32> = if has_non_null(o, "index") {
        let i = opt_int(o, "index", -1);
        if i >= 0 {
            u32::try_from(i).ok()
        } else {
            None
        }
    } else {
        None
    };
    let action = str_field(o, "action").to_lowercase();
    match action.as_str() {
        "tap" | "click" | "press" => {
            let label = {
                let l = str_field(o, "label");
                let l = if l.is_empty() {
                    str_field(o, "text")
                } else {
                    l
                };
                if l.is_empty() {
                    None
                } else {
                    Some(l)
                }
            };
            if index.is_none() && label.is_none() {
                invalid("tap without index or label")
            } else {
                AgentAction::Tap { index, label }
            }
        }
        "type" | "input" | "write" => {
            if !o.contains_key("text") {
                invalid("type without text")
            } else {
                AgentAction::Type {
                    index,
                    text: opt_string(o, "text"),
                }
            }
        }
        "scroll" | "swipe" => AgentAction::Scroll {
            down: str_field(o, "direction").to_lowercase() != "up",
        },
        "back" => AgentAction::Back,
        "home" => AgentAction::Home,
        "open" | "launch" => {
            let app = {
                let a = str_field(o, "app");
                if a.is_empty() {
                    str_field(o, "name")
                } else {
                    a
                }
            };
            if app.is_empty() {
                invalid("open without app")
            } else {
                AgentAction::Open { app }
            }
        }
        "wait" => {
            let s = opt_int(o, "seconds", 2).clamp(1, 30);
            AgentAction::Wait { seconds: s as u32 }
        }
        "done" | "finish" | "answer" => {
            let a = str_field(o, "answer");
            AgentAction::Done {
                answer: if a.is_empty() {
                    str_field(o, "text")
                } else {
                    a
                },
            }
        }
        "" => invalid("missing action"),
        other => AgentAction::Invalid {
            reason: format!("unknown action {other}"),
        },
    }
}

// ---------------------------------------------------------------- strict plan validation

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PlanCheck {
    pub ok: bool,
    pub steps: Vec<AgentAction>,
    pub errors: Vec<String>,
}

impl PlanCheck {
    pub fn to_json(&self) -> Value {
        json!({
            "ok": self.ok,
            "steps": self.steps.iter().map(AgentAction::to_json).collect::<Vec<_>>(),
            "errors": self.errors,
        })
    }
}

const KNOWN: [&str; 8] = [
    "tap", "type", "scroll", "back", "home", "open", "wait", "done",
];

fn allowed_keys(action: &str) -> &'static [&'static str] {
    match action {
        "tap" => &["action", "index", "label"],
        "type" => &["action", "index", "text"],
        "scroll" => &["action", "direction"],
        "open" => &["action", "app"],
        "wait" => &["action", "seconds"],
        "done" => &["action", "answer"],
        _ => &["action"],
    }
}

fn strict_index(
    o: &Map<String, Value>,
    step: usize,
    errors: &mut Vec<String>,
    screen_len: Option<usize>,
) -> Option<u32> {
    match o.get("index") {
        None | Some(Value::Null) => None,
        Some(Value::Number(n)) => {
            match n.as_u64() {
                Some(u) if u <= u32::MAX as u64 => {
                    if let Some(len) = screen_len {
                        if u as usize >= len {
                            errors.push(format!("step {step}: index {u} is outside the screen list ({len} elements)"));
                        }
                    }
                    Some(u as u32)
                }
                _ => {
                    errors.push(format!("step {step}: index must be a non-negative integer"));
                    None
                }
            }
        }
        Some(_) => {
            errors.push(format!(
                "step {step}: index must be an integer, not a string"
            ));
            None
        }
    }
}

fn strict_step(
    v: &Value,
    step: usize,
    screen_len: Option<usize>,
    errors: &mut Vec<String>,
) -> AgentAction {
    let o = match v.as_object() {
        Some(o) => o,
        None => {
            errors.push(format!("step {step}: not a JSON object"));
            return invalid("not a JSON object");
        }
    };
    let action = match o.get("action") {
        Some(Value::String(s)) => s.clone(),
        Some(_) => {
            errors.push(format!("step {step}: \"action\" must be a string"));
            return invalid("action not a string");
        }
        None => {
            errors.push(format!("step {step}: missing \"action\""));
            return invalid("missing action");
        }
    };
    if !KNOWN.contains(&action.as_str()) {
        errors.push(format!("step {step}: unknown action \"{action}\" (strict mode allows only exact lowercase names)"));
        return invalid("unknown action");
    }
    for k in o.keys() {
        if !allowed_keys(&action).contains(&k.as_str()) {
            errors.push(format!(
                "step {step}: unexpected field \"{k}\" for action \"{action}\""
            ));
        }
    }
    let before = errors.len();
    let result = match action.as_str() {
        "tap" => {
            let index = strict_index(o, step, errors, screen_len);
            let label = match o.get("label") {
                None | Some(Value::Null) => None,
                Some(Value::String(s)) if !s.trim().is_empty() => Some(s.trim().to_string()),
                Some(Value::String(_)) => None,
                Some(_) => {
                    errors.push(format!("step {step}: label must be a string"));
                    None
                }
            };
            if index.is_none() && label.is_none() {
                errors.push(format!("step {step}: tap needs an index or a label"));
            }
            AgentAction::Tap { index, label }
        }
        "type" => {
            let index = strict_index(o, step, errors, screen_len);
            match o.get("text") {
                Some(Value::String(s)) => AgentAction::Type {
                    index,
                    text: s.clone(),
                },
                Some(_) => {
                    errors.push(format!("step {step}: text must be a string"));
                    invalid("type text not a string")
                }
                None => {
                    errors.push(format!("step {step}: type without text"));
                    invalid("type without text")
                }
            }
        }
        "scroll" => match o.get("direction") {
            Some(Value::String(s)) if s == "down" => AgentAction::Scroll { down: true },
            Some(Value::String(s)) if s == "up" => AgentAction::Scroll { down: false },
            None => {
                errors.push(format!(
                    "step {step}: scroll needs \"direction\" (\"up\" or \"down\")"
                ));
                invalid("scroll without direction")
            }
            Some(_) => {
                errors.push(format!("step {step}: direction must be \"up\" or \"down\""));
                invalid("bad direction")
            }
        },
        "back" => AgentAction::Back,
        "home" => AgentAction::Home,
        "open" => match o.get("app") {
            Some(Value::String(s)) if !s.trim().is_empty() => AgentAction::Open {
                app: s.trim().to_string(),
            },
            _ => {
                errors.push(format!(
                    "step {step}: open needs a non-empty \"app\" string"
                ));
                invalid("open without app")
            }
        },
        "wait" => match o.get("seconds") {
            None => AgentAction::Wait { seconds: 2 },
            Some(Value::Number(n)) => match n.as_u64() {
                Some(s) if (1..=30).contains(&s) => AgentAction::Wait { seconds: s as u32 },
                _ => {
                    errors.push(format!(
                        "step {step}: seconds must be an integer from 1 to 30"
                    ));
                    invalid("bad seconds")
                }
            },
            Some(_) => {
                errors.push(format!("step {step}: seconds must be an integer"));
                invalid("bad seconds")
            }
        },
        _ => match o.get("answer") {
            None | Some(Value::Null) => AgentAction::Done {
                answer: String::new(),
            },
            Some(Value::String(s)) => AgentAction::Done { answer: s.clone() },
            Some(_) => {
                errors.push(format!("step {step}: answer must be a string"));
                invalid("bad answer")
            }
        },
    };
    if errors.len() > before && result.is_valid() {
        // keep the parsed action for reporting, but the plan is not ok
    }
    result
}

/// Strict validation of an action plan. Accepts exactly one JSON document that is either a single
/// action object, an array of action objects, or `{"steps": [...]}`. No surrounding prose, no code
/// fences, no aliases, no unknown fields, at most `MAX_STEPS` steps, and indexes must be inside the
/// screen list when `screen_len` is given. `done` may only be the last step.
pub fn validate_plan(raw: &str, screen_len: Option<usize>) -> PlanCheck {
    let mut errors = Vec::new();
    let v: Value = match serde_json::from_str(raw.trim()) {
        Ok(v) => v,
        Err(e) => {
            errors.push(format!("not strict JSON: {e}"));
            return PlanCheck {
                ok: false,
                steps: vec![],
                errors,
            };
        }
    };
    let items: Vec<Value> = match v {
        Value::Array(a) => a,
        Value::Object(ref o) if o.contains_key("steps") => {
            for k in o.keys() {
                if k != "steps" {
                    errors.push(format!("unexpected top-level field \"{k}\""));
                }
            }
            match o.get("steps") {
                Some(Value::Array(a)) => a.clone(),
                _ => {
                    errors.push("\"steps\" must be an array".into());
                    vec![]
                }
            }
        }
        obj @ Value::Object(_) => vec![obj],
        _ => {
            errors.push("plan must be an action object or an array of actions".into());
            vec![]
        }
    };
    if items.is_empty() && errors.is_empty() {
        errors.push("plan has no steps".into());
    }
    if items.len() > MAX_STEPS {
        errors.push(format!(
            "plan has {} steps, max is {MAX_STEPS}",
            items.len()
        ));
    }
    let mut steps = Vec::with_capacity(items.len());
    for (i, item) in items.iter().enumerate() {
        let a = strict_step(item, i + 1, screen_len, &mut errors);
        if matches!(a, AgentAction::Done { .. }) && i + 1 != items.len() {
            errors.push(format!("step {}: \"done\" must be the last step", i + 1));
        }
        steps.push(a);
    }
    PlanCheck {
        ok: errors.is_empty(),
        steps,
        errors,
    }
}

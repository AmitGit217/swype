//! Differential parity check: reads a JSON array of model replies / version tags / release lists
//! and prints the Rust results, so a script can compare them with the Kotlin implementation.
use std::io::Read;
use swype_core::{action, update};

fn main() {
    let mut input = String::new();
    std::io::stdin().read_to_string(&mut input).unwrap();
    let v: serde_json::Value = serde_json::from_str(&input).unwrap();
    let mut out = serde_json::Map::new();
    let actions: Vec<serde_json::Value> = v["actions"]
        .as_array()
        .unwrap()
        .iter()
        .map(|s| {
            let a = action::parse(s.as_str().unwrap());
            let mut j = a.to_json();
            j["describe"] = serde_json::Value::String(a.describe());
            j
        })
        .collect();
    out.insert("actions".into(), actions.into());
    let versions: Vec<serde_json::Value> = v["versions"]
        .as_array()
        .unwrap()
        .iter()
        .map(|s| match update::parse_version(s.as_str()) {
            Some(x) => serde_json::Value::String(x.to_string()),
            None => serde_json::Value::Null,
        })
        .collect();
    out.insert("versions".into(), versions.into());
    let releases: Vec<serde_json::Value> = v["releases"]
        .as_array()
        .unwrap()
        .iter()
        .map(|s| {
            update::newest_in_list(s.as_str().unwrap())
                .map(|r| r.to_json())
                .unwrap_or(serde_json::Value::Null)
        })
        .collect();
    out.insert("releases".into(), releases.into());
    println!("{}", serde_json::Value::Object(out));
}

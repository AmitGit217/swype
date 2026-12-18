use swype_core::action::{parse, validate_plan, AgentAction::*};
use swype_core::screen::{prune_json, Element};
use swype_core::sha256::{sha256_hex, verify_hex};
use swype_core::update::*;

// ---------------- action parser: same cases as Kotlin AgentProtocolTest ----------------

#[test]
fn parses_model_replies_like_kotlin() {
    assert_eq!(
        parse(r#"{"action":"tap","index":3}"#),
        Tap {
            index: Some(3),
            label: None
        }
    );
    assert_eq!(
        parse(r#"Sure! {"action":"type","index":5,"text":"hola"}"#),
        Type {
            index: Some(5),
            text: "hola".into()
        }
    );
    assert_eq!(
        parse(r#"{"action":"scroll","direction":"up"}"#),
        Scroll { down: false }
    );
    assert_eq!(parse(r#"{"action":"back"}"#), Back);
    assert_eq!(
        parse("```json\n{\"action\":\"open\",\"app\":\"Maps\"}\n```json"),
        Open { app: "Maps".into() }
    );
    assert_eq!(
        parse(r#"{"action":"done","answer":"Sent"}"#),
        Done {
            answer: "Sent".into()
        }
    );
    assert_eq!(
        parse(r#"{"action":"wait","seconds":99}"#),
        Wait { seconds: 30 }
    );
}

#[test]
fn rejects_garbage_like_kotlin() {
    assert!(!parse("no idea").is_valid());
    assert_eq!(
        parse("no idea"),
        Invalid {
            reason: "no JSON object".into()
        }
    );
    assert_eq!(
        parse("{bad json}"),
        Invalid {
            reason: "bad JSON".into()
        }
    );
    assert_eq!(
        parse(r#"{"action":"fly"}"#),
        Invalid {
            reason: "unknown action fly".into()
        }
    );
    assert_eq!(
        parse(r#"{"action":"tap"}"#),
        Invalid {
            reason: "tap without index or label".into()
        }
    );
    assert_eq!(
        parse(r#"{"index":1}"#),
        Invalid {
            reason: "missing action".into()
        }
    );
    assert_eq!(
        parse(r#"{"action":"type"}"#),
        Invalid {
            reason: "type without text".into()
        }
    );
    assert_eq!(
        parse(r#"{"action":"open"}"#),
        Invalid {
            reason: "open without app".into()
        }
    );
}

#[test]
fn parser_aliases_and_edge_cases() {
    assert_eq!(
        parse(r#"{"action":"CLICK","label":"Send"}"#),
        Tap {
            index: None,
            label: Some("Send".into())
        }
    );
    assert_eq!(
        parse(r#"{"action":"tap","index":"4"}"#),
        Tap {
            index: Some(4),
            label: None
        }
    );
    assert_eq!(
        parse(r#"{"action":"tap","index":-2,"text":"OK"}"#),
        Tap {
            index: None,
            label: Some("OK".into())
        }
    );
    assert_eq!(parse(r#"{"action":"swipe"}"#), Scroll { down: true });
    assert_eq!(parse(r#"{"action":"wait"}"#), Wait { seconds: 2 });
    assert_eq!(
        parse(r#"{"action":"wait","seconds":0}"#),
        Wait { seconds: 1 }
    );
    assert_eq!(
        parse(r#"{"action":"launch","name":"WhatsApp"}"#),
        Open {
            app: "WhatsApp".into()
        }
    );
    assert_eq!(
        parse(r#"{"action":"answer","text":"hola"}"#),
        Done {
            answer: "hola".into()
        }
    );
    assert_eq!(parse(r#"{"action":"home"}"#).describe(), "Go home");
    assert_eq!(
        parse(r#"{"action":"tap","index":3}"#).describe(),
        "Tap [3] "
    );
    assert_eq!(
        parse("}{"),
        Invalid {
            reason: "no JSON object".into()
        }
    );
    // UTF-8 around the object must not break extraction
    assert_eq!(parse(r#"Aquí está: {"action":"back"} ✓"#), Back);
}

// ---------------- strict plan validator ----------------

#[test]
fn strict_plan_accepts_valid_plans() {
    let p = validate_plan(
        r#"[{"action":"open","app":"WhatsApp"},{"action":"tap","index":2},{"action":"type","text":"hola"},{"action":"done","answer":"ok"}]"#,
        Some(10),
    );
    assert!(p.ok, "{:?}", p.errors);
    assert_eq!(p.steps.len(), 4);
    let p = validate_plan(
        r#"{"steps":[{"action":"scroll","direction":"up"},{"action":"wait","seconds":3}]}"#,
        None,
    );
    assert!(p.ok, "{:?}", p.errors);
    let p = validate_plan(r#"{"action":"tap","label":"Send"}"#, Some(0));
    assert!(p.ok, "{:?}", p.errors);
}

#[test]
fn strict_plan_rejects_loose_or_unsafe_plans() {
    assert!(!validate_plan("Sure! {\"action\":\"back\"}", None).ok); // prose
    assert!(!validate_plan("```json\n{\"action\":\"back\"}\n```json", None).ok); // fences
    assert!(!validate_plan(r#"{"action":"click","index":1}"#, None).ok); // alias
    assert!(!validate_plan(r#"{"action":"tap","index":1,"foo":2}"#, None).ok); // unknown field
    assert!(!validate_plan(r#"{"action":"tap","index":"1"}"#, None).ok); // string index
    assert!(!validate_plan(r#"{"action":"tap","index":12}"#, Some(10)).ok); // outside screen
    assert!(!validate_plan(r#"{"action":"scroll"}"#, None).ok); // missing direction
    assert!(!validate_plan(r#"{"action":"wait","seconds":31}"#, None).ok);
    assert!(!validate_plan(r#"[{"action":"done"},{"action":"back"}]"#, None).ok); // done not last
    assert!(!validate_plan("[]", None).ok);
    let many: Vec<&str> = std::iter::repeat_n(r#"{"action":"back"}"#, 21).collect();
    assert!(!validate_plan(&format!("[{}]", many.join(",")), None).ok);
    assert!(!validate_plan("42", None).ok);
}

// ---------------- updater: same cases as Kotlin UpdateCheckerTest ----------------

fn v(s: &str) -> Version {
    parse_version(Some(s)).unwrap()
}

fn release(tag: &str, assets: &[&str], draft: bool, pre: bool) -> String {
    let a: Vec<String> = assets
        .iter()
        .map(|it| format!(r#"{{"name":"{it}","state":"uploaded","size":22411233,"browser_download_url":"https://github.com/AmitGit217/swype/releases/download/{tag}/{it}"}}"#))
        .collect();
    format!(
        r#"{{"tag_name":"{tag}","draft":{draft},"prerelease":{pre},"assets":[{}]}}"#,
        a.join(",")
    )
}

#[test]
fn parses_tags() {
    assert_eq!(
        v("v0.3.14"),
        Version {
            major: 0,
            minor: 3,
            patch: 14
        }
    );
    assert_eq!(
        v("0.3.14"),
        Version {
            major: 0,
            minor: 3,
            patch: 14
        }
    );
    assert_eq!(
        v("Swype 0.3.14"),
        Version {
            major: 0,
            minor: 3,
            patch: 14
        }
    );
    assert_eq!(
        v("v0.4"),
        Version {
            major: 0,
            minor: 4,
            patch: 0
        }
    );
    assert_eq!(
        v("v1.0.0-rc1"),
        Version {
            major: 1,
            minor: 0,
            patch: 0
        }
    );
    assert_eq!(v("v0.3.14").to_string(), "0.3.14");
    assert_eq!(
        v("2"),
        Version {
            major: 2,
            minor: 0,
            patch: 0
        }
    );
    assert_eq!(
        v("  Swype   v0.3.15 "),
        Version {
            major: 0,
            minor: 3,
            patch: 15
        }
    );
}

#[test]
fn rejects_non_version_tags() {
    for t in [
        "models-v1",
        "models-v2",
        "nightly",
        "",
        "swype",
        "Swype0.3",
        "1.2.3.4",
        "v",
        "1..2",
        "a.b",
    ] {
        assert_eq!(parse_version(Some(t)), None, "{t}");
    }
    assert_eq!(parse_version(None), None);
}

#[test]
fn compares_semver_numerically() {
    assert!(v("0.3.14") > v("0.3.9"));
    assert!(v("0.10.0") > v("0.9.12"));
    assert!(v("1.0.0") > v("0.99.99"));
    assert_eq!(v("0.3.13"), v("v0.3.13"));
    assert!(is_newer(Some(v("0.3.14")), Some(v("0.3.13"))));
    assert!(!is_newer(Some(v("0.3.13")), Some(v("0.3.13"))));
    assert!(!is_newer(Some(v("0.3.12")), Some(v("0.3.13"))));
    assert!(!is_newer(None, Some(v("0.3.13"))));
}

#[test]
fn parses_real_release_shape() {
    let r = parse_release(&release("v0.3.13", &["Swype-0.3.13.apk"], false, false)).unwrap();
    assert_eq!(r.version, v("0.3.13"));
    assert_eq!(r.apk_name, "Swype-0.3.13.apk");
    assert_eq!(
        r.apk_url,
        "https://github.com/AmitGit217/swype/releases/download/v0.3.13/Swype-0.3.13.apk"
    );
    assert_eq!(r.size, 22411233);
}

#[test]
fn skips_drafts_prereleases_and_releases_without_apk() {
    assert!(parse_release(&release("v0.3.14", &["Swype-0.3.14.apk"], true, false)).is_none());
    assert!(parse_release(&release("v0.3.14", &["Swype-0.3.14.apk"], false, true)).is_none());
    assert!(parse_release(&release(
        "models-v1",
        &["Qwen3-1.7B.litertlm", "swype-voice-pack-v1.zip"],
        false,
        false
    ))
    .is_none());
    assert!(parse_release("not json").is_none());
    assert!(parse_release("{}").is_none());
    let http = r#"{"tag_name":"v0.3.14","assets":[{"name":"Swype.apk","browser_download_url":"http://x/Swype.apk"}]}"#;
    assert!(parse_release(http).is_none());
}

#[test]
fn prefers_swype_apk_when_several() {
    let r = parse_release(&release(
        "v0.3.14",
        &["other.apk", "Swype-0.3.14.apk"],
        false,
        false,
    ))
    .unwrap();
    assert_eq!(r.apk_name, "Swype-0.3.14.apk");
}

#[test]
fn newest_in_list_ignores_models_release() {
    let json = format!(
        "[{}]",
        [
            release("models-v1", &["swype-voice-pack-v1.zip"], false, false),
            release("v0.3.9", &["Swype-0.3.9.apk"], false, false),
            release("v0.3.14", &["Swype-0.3.14.apk"], false, false),
            release("v0.3.15", &["Swype-0.3.15.apk"], true, false),
            release("v0.3.12", &["Swype-0.3.12.apk"], false, false),
        ]
        .join(",")
    );
    assert_eq!(newest_in_list(&json).unwrap().version, v("0.3.14"));
    assert!(newest_in_list("[]").is_none());
    assert!(newest_in_list("{}").is_none());
}

#[test]
fn pill_state_machine() {
    let mut ui = Ui::default();
    assert_eq!(ui.phase, Phase::Hidden);
    ui = reduce(ui, Event::Checked(None));
    assert_eq!(ui.phase, Phase::Hidden);
    ui = reduce(ui, Event::Checked(Some(v("0.3.14"))));
    assert_eq!(ui.phase, Phase::Available);
    assert_eq!(label(&ui), "0.3.14");
    ui = reduce(ui, Event::Tap);
    assert_eq!(ui.phase, Phase::Downloading);
    ui = reduce(ui, Event::Checked(None));
    assert_eq!(ui.phase, Phase::Downloading);
    ui = reduce(ui, Event::Progress(42));
    assert_eq!(label(&ui), "42%");
    ui = reduce(ui, Event::Failed);
    assert_eq!(ui.phase, Phase::Error);
    assert_eq!(label(&ui), "Retry");
    ui = reduce(ui, Event::Tap);
    assert_eq!(ui.phase, Phase::Downloading);
    ui = reduce(ui, Event::Downloaded);
    assert_eq!(ui.phase, Phase::Ready);
    ui = reduce(ui, Event::Tap);
    assert_eq!(ui.phase, Phase::Ready);
    ui = reduce(ui, Event::NeedsPermission);
    assert_eq!(ui.phase, Phase::NeedsPermission);
    assert_eq!(label(&ui), "Allow");
    ui = reduce(ui, Event::PermissionGranted);
    assert_eq!(ui.phase, Phase::Ready);
    ui = reduce(ui, Event::Installed);
    assert_eq!(ui.phase, Phase::Hidden);
}

#[test]
fn progress_is_ignored_outside_download() {
    let ui = Ui {
        phase: Phase::Available,
        version: Some(v("0.3.14")),
        progress: -1,
    };
    assert_eq!(reduce(ui, Event::Progress(50)), ui);
    assert_eq!(reduce(ui, Event::Downloaded), ui);
    assert_eq!(
        Phase::parse("NEEDS_PERMISSION"),
        Some(Phase::NeedsPermission)
    );
    assert_eq!(Phase::parse("nope"), None);
}

// ---------------- screen pruning ----------------

fn el(text: &str, clickable: bool, bounds: [i64; 4]) -> Element {
    Element {
        text: text.into(),
        clickable,
        visible: true,
        bounds: Some(bounds),
        ..Default::default()
    }
}

#[test]
fn prune_drops_noise_and_duplicates_and_maps_indexes() {
    let input = serde_json::json!({"screen":[1080, 2340], "elements":[
        {"text":"Status", "pkg":"com.android.systemui", "bounds":[0,0,1080,60]},
        {"text":"Hidden", "visible":false, "bounds":[0,100,100,150]},
        {"text":"Off", "bounds":[0,3000,100,3050]},
        {"text":"", "bounds":[0,200,100,250]},
        {"text":"Search", "clickable":true, "cls":"android.widget.Button", "bounds":[0,300,500,380]},
        {"text":"Search", "clickable":true, "cls":"android.widget.Button", "bounds":[0,300,500,380]},
        {"desc":"Password", "editable":true, "password":true, "hint":"Enter password", "bounds":[0,400,500,480]},
        {"text":"Chats", "bounds":[0,500,500,560]}
    ]}).to_string();
    let out: serde_json::Value = serde_json::from_str(&prune_json(&input)).unwrap();
    let st = &out["stats"];
    assert_eq!(st["droppedInvisible"], 1);
    assert_eq!(st["droppedOffscreen"], 1);
    assert_eq!(st["droppedEmpty"], 1);
    assert_eq!(st["droppedDuplicate"], 1);
    assert_eq!(out["map"], serde_json::json!([0, 4, 6, 7]));
    let text = out["text"].as_str().unwrap();
    assert!(text.contains("[1] button \"Search\""), "{text}");
    assert!(
        text.contains("[2] field \"(password field)\" hint=\"Enter password\""),
        "{text}"
    );
}

#[test]
fn prune_limit_keeps_task_relevant_and_interactive_in_walk_order() {
    let mut els = Vec::new();
    for i in 0..40 {
        els.push(el(
            &format!("Row item {i}"),
            false,
            [0, 10 * i, 500, 10 * i + 9],
        ));
    }
    els.push(el("Send message", true, [0, 900, 500, 960]));
    els.push(Element {
        text: "Type a message".into(),
        editable: true,
        visible: true,
        bounds: Some([0, 800, 500, 860]),
        ..Default::default()
    });
    let r = swype_core::screen::prune(&els, "send message to mom", 5, None);
    assert_eq!(r.kept.len(), 5);
    assert_eq!(r.stats.dropped_over_limit, 37);
    let labels: Vec<&str> = r.kept.iter().map(|k| k.label.as_str()).collect();
    assert!(labels.contains(&"Send message"), "{labels:?}");
    assert!(labels.contains(&"Type a message"), "{labels:?}");
    let origs: Vec<usize> = r.kept.iter().map(|k| k.orig).collect();
    let mut sorted = origs.clone();
    sorted.sort();
    assert_eq!(origs, sorted, "walk order restored");
    for (i, k) in r.kept.iter().enumerate() {
        assert_eq!(k.index, i);
    }
}

#[test]
fn prune_matches_kotlin_format_when_nothing_is_dropped() {
    let els = vec![
        Element {
            text: "Wi-Fi".into(),
            cls: "android.widget.Switch".into(),
            clickable: true,
            visible: true,
            bounds: Some([0, 0, 10, 10]),
            ..Default::default()
        },
        Element {
            cls: "android.widget.ScrollView".into(),
            scrollable: true,
            visible: true,
            bounds: Some([0, 0, 10, 10]),
            id: "com.x:id/list".into(),
            ..Default::default()
        },
    ];
    let r = swype_core::screen::prune(&els, "", 150, None);
    assert_eq!(
        r.text,
        "[0] toggle \"Wi-Fi\"\n[1] list \"list\" scrollable\n"
    );
}

#[test]
fn prune_bad_input_is_an_error_not_a_panic() {
    let out: serde_json::Value = serde_json::from_str(&prune_json("nope")).unwrap();
    assert!(out["error"].is_string());
    let out: serde_json::Value = serde_json::from_str(&prune_json("{}")).unwrap();
    assert!(out["error"].is_string());
}

// ---------------- sha256 ----------------

#[test]
fn sha256_known_vectors() {
    assert_eq!(
        sha256_hex(b""),
        "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
    );
    assert_eq!(
        sha256_hex(b"abc"),
        "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    );
    assert_eq!(
        sha256_hex(b"abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq"),
        "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1"
    );
    assert_eq!(
        sha256_hex(&[b'a'; 1000]),
        "41edece42d63e8d9bf515a9ba6932e1c20cbc9f5a5d134645adb5db1b9737ea3"
    );
    assert!(verify_hex(
        b"abc",
        "BA7816BF8F01CFEA414140DE5DAE2223B00361A396177A9CB410FF61F20015AD"
    ));
    assert!(!verify_hex(
        b"abd",
        "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    ));
    assert!(!verify_hex(b"abc", "ba78"));
}

// ---------------- C ABI ----------------

#[test]
fn c_abi_roundtrip() {
    use std::ffi::{CStr, CString};
    use swype_core::ffi::*;
    unsafe {
        let ver = CStr::from_ptr(swype_core_version()).to_str().unwrap();
        assert_eq!(ver, "0.1.0");
        let input = CString::new(r#"{"action":"tap","index":3}"#).unwrap();
        let p = swype_core_parse_action(input.as_ptr());
        let s = CStr::from_ptr(p).to_str().unwrap().to_string();
        swype_core_free(p);
        let j: serde_json::Value = serde_json::from_str(&s).unwrap();
        assert_eq!(j["action"], "tap");
        assert_eq!(j["index"], 3);

        let p = swype_core_parse_action(std::ptr::null());
        let s = CStr::from_ptr(p).to_str().unwrap().to_string();
        swype_core_free(p);
        assert!(s.contains("invalid"));

        let plan = CString::new(r#"[{"action":"tap","index":50}]"#).unwrap();
        let p = swype_core_validate_plan(plan.as_ptr(), 10);
        let s = CStr::from_ptr(p).to_str().unwrap().to_string();
        swype_core_free(p);
        assert!(s.contains("\"ok\":false"));

        let h = CString::new("abc").unwrap();
        let p = swype_core_sha256_hex(h.as_ptr());
        assert_eq!(
            CStr::from_ptr(p).to_str().unwrap(),
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        );
        swype_core_free(p);

        let list = CString::new(format!(
            "[{}]",
            release("v0.3.15", &["Swype-0.3.15.apk"], false, false)
        ))
        .unwrap();
        let cur = CString::new("0.3.14").unwrap();
        let p = swype_core_newest_release(list.as_ptr(), cur.as_ptr());
        let s = CStr::from_ptr(p).to_str().unwrap().to_string();
        swype_core_free(p);
        assert!(s.contains("\"newer\":true"), "{s}");
        swype_core_free(std::ptr::null_mut());
    }
}

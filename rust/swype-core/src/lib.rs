//! swype-core: native core for Swype (pure Rust, one dependency: serde_json).
//!
//! Modules:
//! - [action]: lenient model-reply parser (port of Kotlin AgentProtocol.parse) and a strict
//!   multi-step action-plan validator.
//! - [screen]: accessibility element scoring / pruning / prompt compression with index mapping.
//! - [update]: updater semver + GitHub release selection + pill state machine (port of Kotlin
//!   UpdateChecker).
//! - [sha256]: SHA-256 for download verification.
//! - [ffi]: stable C ABI (JSON in, JSON out) and JNI exports for com.draven.phonecontroller.SwypeCore.
//!
//! Nothing here is wired into the Android app yet; integration happens behind a fallback to the
//! existing Kotlin code so a missing or failing .so can never stop Swype from starting.

pub mod action;
pub mod ffi;
pub mod screen;
pub mod sha256;
pub mod update;

/// Crate version string.
pub const VERSION: &str = env!("CARGO_PKG_VERSION");

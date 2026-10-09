//! Bounded sticky error state: retain only fixed categories, never source payloads/IDs/URLs.
use std::{collections::VecDeque, sync::Mutex};
use once_cell::sync::Lazy;
use serde::Serialize;
use stremio_core::{models::ctx::CtxError, runtime::msg::Event};

const LIMIT: usize = 16;
#[derive(Clone, Serialize)]
pub struct SafeError { operation: &'static str, category: &'static str, key: &'static str }
#[derive(Default)]
struct ErrorState { entries: VecDeque<SafeError> }
static STATE: Lazy<Mutex<ErrorState>> = Lazy::new(Default::default);
fn source(event: &Event) -> (&'static str, &'static str) {
    match event {
        Event::ProfilePushedToStorage { .. } => ("STORAGE", "profile"),
        Event::LibraryItemsPushedToStorage { .. } => ("STORAGE", "library"),
        Event::StreamsPushedToStorage { .. } => ("STORAGE", "streams"),
        Event::SearchHistoryPushedToStorage { .. } => ("STORAGE", "search-history"),
        Event::NotificationsPushedToStorage { .. } => ("STORAGE", "notifications"),
        Event::DismissedEventsPushedToStorage { .. } => ("STORAGE", "dismissed"),
        Event::StreamingServerUrlsPushedToStorage { .. } => ("STORAGE", "servers"),
        Event::AddonInstalled { .. } | Event::AddonUpgraded { .. } | Event::AddonUninstalled { .. } => ("ADDONS", "addon-action"),
        Event::LibraryItemAdded { .. } | Event::LibraryItemRemoved { .. } | Event::LibraryItemRewinded { .. }
        | Event::LibraryItemMarkedAsWatched { .. } | Event::LibraryItemNotificationsToggled { .. } => ("LIBRARY", "library-action"),
        _ => ("RUNTIME", "runtime-action"),
    }
}
impl ErrorState {
    fn record(&mut self, event: &Event) {
        if let Event::Error { error, source: event_source } = event {
            let (operation, key) = source(event_source);
            let category = match error {
                CtxError::Env(error) if (4..=8).contains(&error.code()) => "STORAGE",
                CtxError::Env(error) if error.code() == 3 => "INVALID_RESPONSE",
                CtxError::Env(_) | CtxError::API(_) => "NETWORK",
                CtxError::Other(_) => "INVALID_INPUT",
            };
            self.entries.retain(|entry| entry.key != key);
            if self.entries.len() == LIMIT { self.entries.pop_front(); }
            self.entries.push_back(SafeError { operation, category, key });
        } else {
            let (_, key) = source(event);
            // Only a concrete matching successful operation acknowledges a prior failure.
            if key != "runtime-action" { self.entries.retain(|entry| entry.key != key); }
        }
    }
}
pub fn record(event: &Event) { STATE.lock().unwrap().record(event); }
pub fn snapshot() -> Vec<SafeError> { STATE.lock().unwrap().entries.iter().cloned().collect() }
pub fn clear() { STATE.lock().unwrap().entries.clear(); }

#[cfg(test)] mod tests {
    use super::*;
    use stremio_core::runtime::EnvError;
    #[test] fn errors_are_bounded_redacted_and_only_matching_success_clears() {
        let mut state = ErrorState::default();
        let event = Event::Error { error: CtxError::Env(EnvError::StorageWriteError("fixture-secret-token".into())), source: Box::new(Event::ProfilePushedToStorage { uid: None }) };
        for _ in 0..100 { state.record(&event); }
        assert_eq!(state.entries.len(), 1);
        assert!(!serde_json::to_string(&state.entries).unwrap().contains("fixture-secret-token"));
        assert_eq!(state.entries[0].category, "STORAGE");
        state.record(&Event::LibraryItemsPushedToStorage { ids: vec!["private-id".into()] });
        assert_eq!(state.entries.len(), 1);
        state.record(&Event::ProfilePushedToStorage { uid: None });
        assert!(state.entries.is_empty());
    }
}

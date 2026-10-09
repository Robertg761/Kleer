//! Private, bounded sidecar for fields unsupported by the pinned typed Stream.
//! Registered only by addon transport, using upstream's exact URL builder.
use std::collections::{HashMap, VecDeque};
use std::sync::Mutex;
use once_cell::sync::Lazy;
use serde_json::Value;
use stremio_core::{addon_transport::{AddonHTTPTransport, AddonTransport}, runtime::TryEnvFuture,
    types::addon::{Manifest, ResourcePath, ResourceResponse}};
use url::Url;
use super::AndroidEnv;

const MAX_ENTRIES: usize = 32;
const MAX_BODY: usize = 2 * 1024 * 1024;
const MAX_ROWS: usize = 512;
#[derive(Default)]
struct Entry { ticket: u64, rows: Option<Vec<Value>> }
#[derive(Default)]
struct Store { next: u64, entries: HashMap<String, Entry>, order: VecDeque<String> }
static STORE: Lazy<Mutex<Store>> = Lazy::new(Default::default);
pub fn clear() { let mut store = STORE.lock().unwrap(); store.next += 1; store.entries.clear(); store.order.clear(); }
fn register(url: String) {
    let mut store = STORE.lock().unwrap();
    if !store.entries.contains_key(&url) {
        while store.order.len() >= MAX_ENTRIES { if let Some(old) = store.order.pop_front() { store.entries.remove(&old); } }
        store.order.push_back(url.clone()); store.entries.insert(url, Entry::default());
    }
}
pub fn begin(url: &str) -> Option<u64> {
    let mut store = STORE.lock().unwrap();
    store.next += 1; let ticket = store.next;
    store.entries.get_mut(url).map(|entry| { entry.ticket = ticket; entry.rows = None; ticket })
}
pub fn finish(url: &str, ticket: Option<u64>, body: &[u8]) {
    let Some(ticket) = ticket else { return };
    if body.len() > MAX_BODY { return; }
    let rows = serde_json::from_slice::<Value>(body).ok().and_then(|value| value.get("streams").and_then(Value::as_array).cloned())
        .filter(|rows| rows.len() <= MAX_ROWS);
    let mut store = STORE.lock().unwrap();
    if let Some(entry) = store.entries.get_mut(url).filter(|entry| entry.ticket == ticket) { entry.rows = rows; }
}
pub fn rows(base: &Url, path: &ResourcePath) -> Option<Vec<Value>> {
    let url = AddonHTTPTransport::<AndroidEnv>::new(base.clone()).resource_url(path)?;
    STORE.lock().unwrap().entries.get(&url)?.rows.clone()
}
pub struct RecordingTransport { inner: AddonHTTPTransport<AndroidEnv> }
impl RecordingTransport { pub fn new(url: Url) -> Self { Self { inner: AddonHTTPTransport::new(url) } } }
impl AddonTransport for RecordingTransport {
    fn manifest(&self) -> TryEnvFuture<Manifest> { self.inner.manifest() }
    fn resource(&self, path: &ResourcePath) -> TryEnvFuture<ResourceResponse> {
        if path.resource == "stream" { if let Some(url) = self.inner.resource_url(path) { register(url); } }
        self.inner.resource(path)
    }
}
#[cfg(test)] mod tests {
    use super::*;
    #[test] fn upstream_resource_url_preserves_opaque_prefix_and_query() {
        let transport = AddonHTTPTransport::<AndroidEnv>::new(Url::parse("https://host/manifest.json/config%2Fwith%2Breserved%3D%E9%9B%AA/manifest.json?opaque=/manifest.json&token=a%2Fb%3D").unwrap());
        let path = ResourcePath::without_extra("stream", "series", "kitsu:123:7");
        assert_eq!(transport.resource_url(&path).unwrap(), "https://host/manifest.json/config%2Fwith%2Breserved%3D%E9%9B%AA/stream/series/kitsu%3A123%3A7.json?opaque=/manifest.json&token=a%2Fb%3D");
    }
    #[test] fn matching_order_bounds_and_generation_are_private() {
        clear(); register("exact-secret-url".into());
        let stale = begin("exact-secret-url"); let current = begin("exact-secret-url");
        finish("exact-secret-url", stale, br#"{"streams":[{"name":"stale"}]}"#);
        assert!(STORE.lock().unwrap().entries["exact-secret-url"].rows.is_none());
        finish("exact-secret-url", current, br#"{"streams":[{"url":"same","name":"A","future":1},{"url":"same","name":"B"},{"name":"Notice"}]}"#);
        let values = STORE.lock().unwrap().entries["exact-secret-url"].rows.clone().unwrap();
        assert_eq!(values.len(), 3); assert_eq!(values[0]["future"], 1); assert_eq!(values[2]["name"], "Notice");
        let over_rows = serde_json::json!({"streams": vec![serde_json::json!({"name":"x"}); MAX_ROWS + 1]}).to_string();
        let limit_ticket = begin("exact-secret-url"); finish("exact-secret-url", limit_ticket, over_rows.as_bytes());
        assert!(STORE.lock().unwrap().entries["exact-secret-url"].rows.is_none());
        let limit_ticket = begin("exact-secret-url"); finish("exact-secret-url", limit_ticket, &vec![b' '; MAX_BODY + 1]);
        assert!(STORE.lock().unwrap().entries["exact-secret-url"].rows.is_none());
        assert_eq!(begin("other-secret-url"), None);
        begin("exact-secret-url"); // a failed request leaves no old rows
        assert!(STORE.lock().unwrap().entries["exact-secret-url"].rows.is_none());
        for n in 0..100 { register(format!("url-{n}")); }
        assert_eq!(STORE.lock().unwrap().entries.len(), MAX_ENTRIES);
        clear(); finish("exact-secret-url", current, br#"{"streams":[{}]}"#);
        assert!(STORE.lock().unwrap().entries.is_empty());
    }
}

#[cfg(test)] mod typed_generation_tests {
    use super::*;
    use stremio_core::{models::common::{ResourceLoadable, ResourceAction, ResourcesAction, Loadable, resource_update_with_vector_content, resources_update_with_vector_content, DescriptorLoadable, DescriptorAction, descriptor_update}, runtime::EnvError, types::{addon::ResourceRequest, resource::Stream}};
    #[test] fn typed_resource_and_manifest_ignore_old_success_and_failure() {
        let request = ResourceRequest { base: Url::parse("http://127.0.0.1/manifest.json").unwrap(), path: ResourcePath::without_extra("stream", "movie", "opaque:id") };
        let success: Result<ResourceResponse, EnvError> = serde_json::from_value(serde_json::json!({"streams":[{"url":"https://new.invalid/video"}]})).map_err(|_| EnvError::Other("test".into()));
        let failure = Err(EnvError::Fetch("old failure".into()));
        let mut page: ResourceLoadable<Vec<Stream>> = ResourceLoadable { generation: 2, request: request.clone(), content: Some(Loadable::Loading) };
        for result in [&success, &failure] {
            let effects = resource_update_with_vector_content::<AndroidEnv, _>(&mut page, ResourceAction::ResourceRequestResult { request: &request, generation: &1, result });
            assert!(!effects.has_changed); assert!(matches!(page.content, Some(Loadable::Loading)));
        }
        let mut pages = vec![page.clone()];
        for result in [&success, &failure] {
            let effects = resources_update_with_vector_content::<AndroidEnv, _>(&mut pages, ResourcesAction::ResourceRequestResult { request: &request, generation: &1, result });
            assert!(!effects.has_changed); assert!(matches!(pages[0].content, Some(Loadable::Loading)));
        }
        resource_update_with_vector_content::<AndroidEnv, _>(&mut page, ResourceAction::ResourceRequestResult { request: &request, generation: &2, result: &success });
        assert!(matches!(page.content, Some(Loadable::Ready(_))));
        assert!(!serde_json::to_string(&page).unwrap().contains("generation"));
        let manifest: Manifest = serde_json::from_value(serde_json::json!({"id":"test","name":"Test","version":"1.0.0","resources":[],"types":[],"catalogs":[]})).unwrap();
        let mut descriptor = Some(DescriptorLoadable { generation: 4, transport_url: request.base.clone(), content: Loadable::Loading });
        for result in [Ok(manifest.clone()), Err(EnvError::Fetch("old failure".into()))] {
            let effects = descriptor_update::<AndroidEnv>(&mut descriptor, DescriptorAction::ManifestRequestResult { transport_url: &request.base, generation: &3, result: &result });
            assert!(!effects.has_changed); assert!(descriptor.as_ref().unwrap().content.is_loading());
        }
        descriptor_update::<AndroidEnv>(&mut descriptor, DescriptorAction::ManifestRequestResult { transport_url: &request.base, generation: &4, result: &Ok(manifest) });
        assert!(matches!(descriptor.unwrap().content, Loadable::Ready(_)));
    }
}

use std::{convert::TryFrom, time::Duration};

use futures::{future, TryFutureExt};
use http::{Method, Request};
use once_cell::sync::OnceCell;
use reqwest::{Body, Client};
use reqwest_middleware::{ClientBuilder, ClientWithMiddleware};
use serde::{Deserialize, Serialize};
use serde_json::Deserializer;
use stremio_core::runtime::{EnvError, EnvFutureExt, TryEnvFuture};

static CLIENT_WITHOUT_CACHE: OnceCell<ClientWithMiddleware> = OnceCell::new();

pub fn fetch<IN: Serialize + Send + 'static, OUT: for<'de> Deserialize<'de> + Send + 'static>(
    request: Request<IN>,
) -> TryEnvFuture<OUT> {
    let (parts, body) = request.into_parts();
    let body = match serde_json::to_string(&body) {
        Ok(body) if body != "null" && parts.method != Method::GET => Body::from(body),
        Ok(_) => Body::from(vec![]),
        Err(_) => return future::err(EnvError::Serde("Invalid response".to_owned())).boxed_env(),
    };
    let request = Request::from_parts(parts, body);
    let request = match reqwest::Request::try_from(request) {
        Ok(request) => request,
        Err(_) => return future::err(EnvError::Fetch("Network request failed".to_owned())).boxed_env(),
    };

    // Credentials can occur in request URLs, headers and JSON bodies. Never disk-cache.
    let client = CLIENT_WITHOUT_CACHE.get_or_init(|| ClientBuilder::new(
        Client::builder().connect_timeout(Duration::from_secs(30))
            .timeout(Duration::from_secs(35)).use_rustls_tls().build().unwrap_or_default()
    ).build());
    let request_url = request.url().as_str().to_owned();
    let ticket = super::raw_streams::begin(&request_url);

    let fut = async move {
        let resp = client
            .execute(request)
            .map_err(|_| EnvError::Fetch("Network request failed".to_owned()))
            .await?;

        let body = if !resp.status().is_success() {
            return Err(EnvError::Fetch(format!(
                "Unexpected HTTP status code {}",
                resp.status().as_u16(),
            )));
        } else {
            resp.bytes()
                .await
                .map_err(|_| EnvError::Fetch("Network request failed".to_owned()))?
        };

        super::raw_streams::finish(&request_url, ticket, body.as_ref());
        let mut deserializer = Deserializer::from_slice(body.as_ref());
        let result = serde_path_to_error::deserialize::<_, OUT>(&mut deserializer);

        result.map_err(|_| EnvError::Serde("Invalid response".to_owned()))
    };

    fut.boxed_env()
}

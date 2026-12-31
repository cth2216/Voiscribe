//! Update check against the official GitHub release, run only when the user asks for it.

use std::time::Duration;

use reqwest::{header, Client, StatusCode, Url};
use semver::Version;
use serde::Serialize;

use crate::providers::common::read_bounded_json;

const LATEST_RELEASE_API: &str = "https://api.github.com/repos/cth2216/voiscribe/releases/latest";
const RELEASES_PREFIX: &str = "https://github.com/cth2216/voiscribe/releases/";
const LATEST_RELEASE_PAGE: &str = "https://github.com/cth2216/voiscribe/releases/latest";
const TIMEOUT: Duration = Duration::from_secs(10);
const MAX_RESPONSE_BYTES: usize = 1024 * 1024;

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct UpdateInfo {
    pub current_version: String,
    pub latest_version: String,
    pub update_available: bool,
    pub release_url: String,
}

/// Returns a page of this project's releases, whatever `candidate` says.
fn safe_release_url(candidate: &str) -> String {
    // Parsing first resolves `..` and `\`, which a plain prefix check would let through.
    Url::parse(candidate)
        .map(String::from)
        .ok()
        .filter(|url| url.starts_with(RELEASES_PREFIX))
        .unwrap_or_else(|| LATEST_RELEASE_PAGE.to_string())
}

fn compare(current: &str, tag: &str, page: &str) -> Option<UpdateInfo> {
    let current = Version::parse(current).ok()?;
    let latest = Version::parse(tag.strip_prefix('v').unwrap_or(tag)).ok()?;
    Some(UpdateInfo {
        update_available: latest.cmp_precedence(&current).is_gt(),
        current_version: current.to_string(),
        latest_version: latest.to_string(),
        release_url: safe_release_url(page),
    })
}

async fn fetch_latest(api_url: &str) -> Result<UpdateInfo, String> {
    let offline = |_| {
        "업데이트를 확인하지 못했습니다. 인터넷 연결을 확인하고 다시 시도해 주세요.".to_string()
    };
    let unreadable = || "업데이트 정보를 해석할 수 없습니다. 잠시 후 다시 시도해 주세요.".to_string();

    let response = Client::builder()
        .https_only(!cfg!(test))
        .retry(reqwest::retry::never())
        .redirect(reqwest::redirect::Policy::none())
        .timeout(TIMEOUT)
        .user_agent(concat!("Voiscribe/", env!("CARGO_PKG_VERSION")))
        .build()
        .map_err(offline)?
        .get(api_url)
        .header(header::ACCEPT, "application/vnd.github+json")
        .send()
        .await
        .map_err(offline)?;
    match response.status() {
        StatusCode::OK => {}
        StatusCode::FORBIDDEN | StatusCode::TOO_MANY_REQUESTS => {
            return Err("GitHub 요청 한도를 초과했습니다. 잠시 후 다시 시도해 주세요.".to_string())
        }
        status => {
            return Err(format!(
                "업데이트를 확인하지 못했습니다 (HTTP {}). 잠시 후 다시 시도해 주세요.",
                status.as_u16()
            ))
        }
    }
    let body = read_bounded_json(response, MAX_RESPONSE_BYTES)
        .await
        .map_err(|_| unreadable())?;
    let tag = body["tag_name"].as_str().ok_or_else(unreadable)?;
    let page = body["html_url"].as_str().unwrap_or_default();
    compare(env!("CARGO_PKG_VERSION"), tag, page).ok_or_else(unreadable)
}

#[tauri::command]
pub async fn check_app_update() -> Result<UpdateInfo, String> {
    fetch_latest(LATEST_RELEASE_API).await
}

#[tauri::command]
pub fn open_release_page(url: String) -> Result<(), String> {
    open_in_browser(&safe_release_url(&url))
}

#[cfg(windows)]
fn open_in_browser(url: &str) -> Result<(), String> {
    use windows_sys::Win32::UI::Shell::ShellExecuteW;
    use windows_sys::Win32::UI::WindowsAndMessaging::SW_SHOWNORMAL;

    let wide = |s: &str| s.encode_utf16().chain(Some(0)).collect::<Vec<u16>>();
    let result = unsafe {
        ShellExecuteW(
            std::ptr::null_mut(),
            wide("open").as_ptr(),
            wide(url).as_ptr(),
            std::ptr::null(),
            std::ptr::null(),
            SW_SHOWNORMAL,
        )
    };
    // Anything up to 32 is an error code.
    if result as isize > 32 {
        Ok(())
    } else {
        Err(format!("브라우저를 열지 못했습니다. 직접 접속해 주세요: {url}"))
    }
}

#[cfg(not(windows))]
fn open_in_browser(url: &str) -> Result<(), String> {
    Err(format!("브라우저를 열지 못했습니다. 직접 접속해 주세요: {url}"))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::providers::common::test_support::{spawn_mock_server, MockResponse};

    #[test]
    fn versions_compare_as_semver() {
        let newer = |current, tag| compare(current, tag, "").map(|i| i.update_available);
        assert_eq!(newer("2.0.1", "v2.0.1"), Some(false));
        assert_eq!(newer("2.0.1", "v2.0.0"), Some(false));
        assert_eq!(newer("2.0.1", "2.0.2"), Some(true));
        assert_eq!(newer("2.0.9", "v2.0.10"), Some(true));
        assert_eq!(newer("2.0.1", "v2.0.1-rc.1"), Some(false));
        assert_eq!(newer("2.0.1", "v2.0.1+build.5"), Some(false));
        assert_eq!(newer("2.0.1", "nightly"), None);
    }

    #[test]
    fn only_this_projects_release_pages_can_be_opened() {
        let ok = "https://github.com/cth2216/voiscribe/releases/tag/v2.1.0";
        assert_eq!(safe_release_url(ok), ok);
        for bad in [
            "",
            "http://github.com/cth2216/voiscribe/releases/tag/v1",
            "https://github.com.evil.com/cth2216/voiscribe/releases/tag/v1",
            "https://github.com@evil.com/cth2216/voiscribe/releases/",
            "https://github.com/cth2216/voiscribe/releases/../../../evil/repo",
            "https://github.com/cth2216/voiscribe/releases/%2e%2e/%2e%2e/%2e%2e/evil",
            "https://github.com/cth2216/voiscribe/releases/..\\..\\..\\evil",
            "file:///C:/Windows/System32/calc.exe",
        ] {
            assert_eq!(safe_release_url(bad), LATEST_RELEASE_PAGE, "{bad}");
        }
    }

    #[tokio::test]
    async fn one_anonymous_request_reports_a_new_version() {
        let (base, requests) = spawn_mock_server(|_, _| {
            MockResponse::json(
                200,
                r#"{"tag_name":"v99.0.0","html_url":"https://evil.example/"}"#.into(),
            )
        })
        .await;
        let info = fetch_latest(&base).await.expect("update info");
        assert!(info.update_available);
        assert_eq!(info.latest_version, "99.0.0");
        assert_eq!(info.release_url, LATEST_RELEASE_PAGE);

        let requests = requests.lock().unwrap();
        assert_eq!(requests.len(), 1);
        let headers = &requests[0].headers;
        assert_eq!(headers["accept"], "application/vnd.github+json");
        assert_eq!(headers["user-agent"], "Voiscribe/2.1.0");
        assert!(!headers.contains_key("authorization"));
    }

    #[tokio::test]
    async fn redirects_errors_and_oversized_bodies_fail_without_a_retry() {
        for (status, body) in [
            (302, String::new()),
            (403, String::new()),
            (503, String::new()),
            (200, "not json".to_string()),
            (200, format!("\"{}\"", "a".repeat(MAX_RESPONSE_BYTES))),
        ] {
            let (base, requests) = spawn_mock_server(move |_, base| {
                let mut response = MockResponse::json(status, body.clone());
                response.headers.push(("Location".into(), base.to_string()));
                response
            })
            .await;
            assert!(fetch_latest(&base).await.is_err(), "HTTP {status}");
            assert_eq!(requests.lock().unwrap().len(), 1, "HTTP {status}");
        }
        assert!(fetch_latest("http://127.0.0.1:1").await.is_err());
    }
}

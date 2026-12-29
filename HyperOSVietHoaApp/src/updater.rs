use std::collections::HashMap;
use std::fs::{self, File};
use std::io::{BufRead, BufReader, Write};
use std::net::{TcpStream, ToSocketAddrs};
use std::path::Path;
use std::sync::Arc;
use std::time::Duration;

use rustls::pki_types::ServerName;
use rustls::{ClientConfig, ClientConnection, RootCertStore, StreamOwned};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

use crate::mtz_importer::{find_expected_sha256, is_newer_version, verify_sha256};

pub const REPO: &str = "PhamTriHien/HyperOS-VietHoa";
pub const LATEST_API_URL: &str = "https://api.github.com/repos/PhamTriHien/HyperOS-VietHoa/releases/latest";

const CONNECT_TIMEOUT: Duration = Duration::from_secs(12);
const META_IO_TIMEOUT: Duration = Duration::from_secs(12);
const DOWNLOAD_IO_TIMEOUT: Duration = Duration::from_secs(30);
const MAX_REDIRECTS: usize = 5;
const MAX_TEXT_BYTES: usize = 4 * 1024 * 1024;
const MAX_HEADER_BYTES: usize = 64 * 1024;

#[derive(Debug, Clone, Serialize)]
pub struct UpdateInfo {
    pub has_update: bool,
    pub current_version: String,
    pub latest_tag: String,
    pub release_url: String,
    pub notes: String,
    pub apk_name: String,
    pub apk_url: String,
    pub apk_size: u64,
    pub sums_url: String,
}

#[derive(Debug, Clone, Serialize)]
pub struct VerifiedUpdate {
    pub apk_path: String,
    pub sha256: String,
    pub tag_name: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
struct ParsedUrl {
    host: String,
    port: u16,
    path_and_query: String,
}

#[derive(Debug, Deserialize)]
struct GithubRelease {
    #[serde(default)]
    tag_name: String,
    #[serde(default)]
    html_url: String,
    #[serde(default)]
    body: String,
    #[serde(default)]
    assets: Vec<GithubAsset>,
}

#[derive(Debug, Deserialize)]
struct GithubAsset {
    #[serde(default)]
    name: String,
    #[serde(default)]
    browser_download_url: String,
    #[serde(default)]
    size: u64,
}

struct HttpResponse<R: BufRead> {
    reader: R,
    content_length: Option<u64>,
    chunked: bool,
}

fn parse_https_url(raw: &str) -> Result<ParsedUrl, String> {
    let trimmed = raw.trim();
    let Some(rest) = trimmed.strip_prefix("https://") else {
        return Err("Chỉ hỗ trợ liên kết HTTPS an toàn.".to_owned());
    };
    let rest = rest.split('#').next().unwrap_or(rest);
    let (authority, path_and_query) = match rest.find('/') {
        Some(idx) => (&rest[..idx], rest[idx..].to_owned()),
        None => match rest.find('?') {
            Some(qidx) => (&rest[..qidx], format!("/{}", &rest[qidx..])),
            None => (rest, "/".to_owned()),
        },
    };
    if authority.is_empty() || authority.contains('@') {
        return Err("Địa chỉ máy chủ không hợp lệ.".to_owned());
    }
    let (host, port) = if let Some(after_bracket) = authority.strip_prefix('[') {
        let end = after_bracket
            .find(']')
            .ok_or_else(|| "Địa chỉ IPv6 không hợp lệ.".to_owned())?;
        let ipv6 = &after_bracket[..end];
        let rem = &after_bracket[end + 1..];
        let p = if rem.is_empty() {
            443
        } else if let Some(p_str) = rem.strip_prefix(':') {
            p_str
                .parse::<u16>()
                .map_err(|_| "Cổng HTTPS không hợp lệ.".to_owned())?
        } else {
            return Err("Địa chỉ máy chủ không hợp lệ.".to_owned());
        };
        (ipv6.to_owned(), p)
    } else if let Some((h, p_str)) = authority.rsplit_once(':') {
        let p = p_str
            .parse::<u16>()
            .map_err(|_| "Cổng HTTPS không hợp lệ.".to_owned())?;
        (h.to_owned(), p)
    } else {
        (authority.to_owned(), 443)
    };
    if host.is_empty() || port == 0 {
        return Err("Địa chỉ máy chủ không hợp lệ.".to_owned());
    }
    Ok(ParsedUrl {
        host,
        port,
        path_and_query,
    })
}

fn format_host_header(host: &str, port: u16) -> String {
    let host_disp = if host.contains(':') {
        format!("[{host}]")
    } else {
        host.to_owned()
    };
    if port == 443 {
        host_disp
    } else {
        format!("{host_disp}:{port}")
    }
}

fn resolve_redirect_url(base: &ParsedUrl, location: &str) -> Result<String, String> {
    let loc = location.trim();
    if loc.is_empty() {
        return Err("Chuyển hướng tải xuống không hợp lệ.".to_owned());
    }
    if loc.starts_with("https://") {
        return Ok(loc.to_owned());
    }
    if loc.starts_with("http://") {
        return Err("Máy chủ chuyển hướng sang HTTP không an toàn.".to_owned());
    }
    if let Some(stripped) = loc.strip_prefix("//") {
        return Ok(format!("https://{stripped}"));
    }
    let origin = format!("https://{}", format_host_header(&base.host, base.port));
    if loc.starts_with('/') {
        return Ok(format!("{origin}{loc}"));
    }
    let base_path = base
        .path_and_query
        .split('?')
        .next()
        .unwrap_or("/");
    let parent = match base_path.rfind('/') {
        Some(idx) => &base_path[..=idx],
        None => "/",
    };
    Ok(format!("{origin}{parent}{loc}"))
}

fn build_https_tls_config() -> Result<Arc<ClientConfig>, String> {
    #[allow(deprecated)]
    let provider = Arc::new(rustls::crypto::ring::default_provider());
    let root_store = RootCertStore {
        roots: webpki_roots::TLS_SERVER_ROOTS.to_vec(),
    };
    let mut cfg = ClientConfig::builder_with_provider(provider)
        .with_safe_default_protocol_versions()
        .map_err(|e| format!("Lỗi cấu hình TLS: {e}"))?
        .with_root_certificates(root_store)
        .with_no_client_auth();
    cfg.resumption = rustls::client::Resumption::disabled();
    Ok(Arc::new(cfg))
}

fn connect_tcp(host: &str, port: u16, io_timeout: Duration) -> Result<TcpStream, String> {
    let addrs = (host, port)
        .to_socket_addrs()
        .map_err(|e| format!("Không phân giải được máy chủ {host}: {e}"))?;
    let mut last_err = None;
    for addr in addrs {
        match TcpStream::connect_timeout(&addr, CONNECT_TIMEOUT) {
            Ok(sock) => {
                let _ = sock.set_nodelay(true);
                let _ = sock.set_read_timeout(Some(io_timeout));
                let _ = sock.set_write_timeout(Some(io_timeout));
                return Ok(sock);
            }
            Err(e) => {
                last_err = Some(e);
            }
        }
    }
    Err(format!(
        "Không kết nối được máy chủ cập nhật: {}",
        last_err.map_or_else(|| "không có địa chỉ".to_owned(), |e| e.to_string())
    ))
}

fn read_response_headers<R: BufRead>(reader: &mut R) -> Result<(u16, HashMap<String, String>), String> {
    let mut total = 0usize;
    let mut status_line = String::new();
    let n = reader
        .read_line(&mut status_line)
        .map_err(|e| format!("Lỗi đọc phản hồi máy chủ: {e}"))?;
    if n == 0 {
        return Err("Máy chủ đóng kết nối sớm.".to_owned());
    }
    total += n;
    let code: u16 = status_line
        .split_whitespace()
        .nth(1)
        .ok_or_else(|| "Phản hồi HTTP không hợp lệ.".to_owned())?
        .parse()
        .map_err(|_| "Mã trạng thái HTTP không hợp lệ.".to_owned())?;

    let mut headers = HashMap::new();
    loop {
        let mut line = String::new();
        let read_n = reader
            .read_line(&mut line)
            .map_err(|e| format!("Lỗi đọc tiêu đề HTTP: {e}"))?;
        if read_n == 0 {
            break;
        }
        total += read_n;
        if total > MAX_HEADER_BYTES {
            return Err("Tiêu đề HTTP vượt giới hạn an toàn.".to_owned());
        }
        let trimmed = line.trim_end_matches(['\r', '\n']);
        if trimmed.is_empty() {
            break;
        }
        if let Some((k, v)) = trimmed.split_once(':') {
            headers.insert(k.trim().to_ascii_lowercase(), v.trim().to_owned());
        }
    }
    Ok((code, headers))
}

fn open_https_get(
    raw_url: &str,
    accept: &str,
    user_agent: &str,
    io_timeout: Duration,
) -> Result<HttpResponse<BufReader<StreamOwned<ClientConnection, TcpStream>>>, String> {
    let tls_cfg = build_https_tls_config()?;
    let mut current = raw_url.to_owned();

    for _ in 0..MAX_REDIRECTS {
        let parsed = parse_https_url(&current)?;
        let sock = connect_tcp(&parsed.host, parsed.port, io_timeout)?;
        let server_name = ServerName::try_from(parsed.host.clone())
            .map_err(|e| format!("Tên máy chủ TLS không hợp lệ: {e}"))?;
        let conn = ClientConnection::new(Arc::clone(&tls_cfg), server_name)
            .map_err(|e| format!("Lỗi khởi tạo kết nối TLS: {e}"))?;
        let mut tls_stream = StreamOwned::new(conn, sock);

        let host_hdr = format_host_header(&parsed.host, parsed.port);
        let req = format!(
            "GET {} HTTP/1.1\r\nHost: {host_hdr}\r\nUser-Agent: {user_agent}\r\nAccept: {accept}\r\nConnection: close\r\n\r\n",
            parsed.path_and_query
        );
        tls_stream
            .write_all(req.as_bytes())
            .map_err(|e| format!("Lỗi gửi yêu cầu HTTPS: {e}"))?;
        tls_stream
            .flush()
            .map_err(|e| format!("Lỗi gửi yêu cầu HTTPS: {e}"))?;

        let mut reader = BufReader::with_capacity(65536, tls_stream);
        let (code, headers) = read_response_headers(&mut reader)?;

        if matches!(code, 301 | 302 | 303 | 307 | 308) {
            let loc = headers
                .get("location")
                .ok_or_else(|| "Chuyển hướng tải xuống không hợp lệ.".to_owned())?;
            current = resolve_redirect_url(&parsed, loc)?;
            continue;
        }
        if code != 200 {
            return Err(format!("Không kết nối được máy chủ cập nhật (mã {code})."));
        }

        let chunked = headers
            .get("transfer-encoding")
            .is_some_and(|v| v.to_ascii_lowercase().contains("chunked"));
        let content_length = headers
            .get("content-length")
            .and_then(|v| v.parse::<u64>().ok());

        return Ok(HttpResponse {
            reader,
            content_length,
            chunked,
        });
    }

    Err("Quá nhiều lần chuyển hướng khi tải xuống.".to_owned())
}

fn stream_http_body<R: BufRead, F>(
    resp: &mut HttpResponse<R>,
    max_bytes: Option<u64>,
    mut on_chunk: F,
) -> Result<u64, String>
where
    F: FnMut(&[u8], u64) -> Result<(), String>,
{
    let mut total = 0u64;
    let mut buf = [0u8; 65536];

    if resp.chunked {
        loop {
            let mut size_line = String::new();
            let n = resp
                .reader
                .read_line(&mut size_line)
                .map_err(|e| format!("Lỗi đọc dữ liệu phân mảnh: {e}"))?;
            if n == 0 {
                return Err("Dữ liệu tải xuống bị ngắt giữa chừng.".to_owned());
            }
            let size_hex = size_line
                .trim()
                .split(';')
                .next()
                .unwrap_or("")
                .trim();
            let mut remaining = u64::from_str_radix(size_hex, 16)
                .map_err(|_| "Kích thước mảnh dữ liệu HTTP không hợp lệ.".to_owned())?;
            if remaining == 0 {
                break;
            }
            while remaining > 0 {
                let to_read = usize::try_from(remaining.min(buf.len() as u64)).unwrap_or(buf.len());
                let read_n = resp
                    .reader
                    .read(&mut buf[..to_read])
                    .map_err(|e| format!("Lỗi nhận dữ liệu: {e}"))?;
                if read_n == 0 {
                    return Err("Dữ liệu tải xuống bị ngắt giữa chừng.".to_owned());
                }
                total = total.saturating_add(read_n as u64);
                if let Some(limit) = max_bytes
                    && total > limit
                {
                    return Err("Phản hồi máy chủ vượt giới hạn kích thước.".to_owned());
                }
                on_chunk(&buf[..read_n], total)?;
                remaining -= read_n as u64;
            }
            let mut crlf = [0u8; 2];
            resp.reader
                .read_exact(&mut crlf)
                .map_err(|e| format!("Lỗi khung dữ liệu phân mảnh: {e}"))?;
            if crlf != *b"\r\n" {
                return Err("Khung dữ liệu phân mảnh HTTP không hợp lệ.".to_owned());
            }
        }
        return Ok(total);
    }

    loop {
        let limit_this_read = match resp.content_length {
            Some(cl) => {
                if total >= cl {
                    break;
                }
                usize::try_from((cl - total).min(buf.len() as u64)).unwrap_or(buf.len())
            }
            None => buf.len(),
        };
        let read_n = resp
            .reader
            .read(&mut buf[..limit_this_read])
            .map_err(|e| format!("Lỗi nhận dữ liệu: {e}"))?;
        if read_n == 0 {
            if let Some(cl) = resp.content_length
                && total < cl
            {
                return Err("Tải xuống chưa hoàn tất (kết nối bị đóng sớm).".to_owned());
            }
            break;
        }
        total = total.saturating_add(read_n as u64);
        if let Some(limit) = max_bytes
            && total > limit
        {
            return Err("Phản hồi máy chủ vượt giới hạn kích thước.".to_owned());
        }
        on_chunk(&buf[..read_n], total)?;
    }

    Ok(total)
}

fn read_https_text(url: &str, accept: &str, user_agent: &str) -> Result<String, String> {
    let mut resp = open_https_get(url, accept, user_agent, META_IO_TIMEOUT)?;
    let mut bytes = Vec::new();
    stream_http_body(&mut resp, Some(MAX_TEXT_BYTES as u64), |chunk, _| {
        bytes.extend_from_slice(chunk);
        Ok(())
    })?;
    String::from_utf8(bytes).map_err(|e| format!("Phản hồi máy chủ không đúng chuẩn UTF-8: {e}"))
}

pub fn clean_update_cache(updates_dir: &Path) {
    if !updates_dir.is_dir() {
        return;
    }
    let Ok(entries) = fs::read_dir(updates_dir) else {
        return;
    };
    for entry in entries.flatten() {
        let path = entry.path();
        if path.is_dir() {
            let _ = fs::remove_dir_all(&path);
        } else {
            let _ = fs::remove_file(&path);
        }
    }
}

pub fn sanitize_asset_filename(name: &str) -> Result<String, String> {
    let trimmed = name.trim();
    if trimmed.is_empty()
        || trimmed == "."
        || trimmed == ".."
        || trimmed.contains('/')
        || trimmed.contains('\\')
        || trimmed.contains('\0')
    {
        return Err("Tên tệp bản cập nhật không hợp lệ.".to_owned());
    }
    Ok(trimmed.to_owned())
}

pub fn parse_release_json(current_version: &str, json_str: &str) -> Result<UpdateInfo, String> {
    let release: GithubRelease =
        serde_json::from_str(json_str).map_err(|e| format!("Lỗi đọc thông tin bản phát hành: {e}"))?;
    let latest_tag = release.tag_name.trim().to_owned();
    let release_url = release.html_url;
    let notes = release.body.trim().to_owned();

    let mut apk_name = String::new();
    let mut apk_url = String::new();
    let mut apk_size = 0u64;
    let mut sums_url = String::new();

    for asset in release.assets {
        if asset.name == "SHA256SUMS.txt" {
            sums_url = asset.browser_download_url;
        } else if asset.name.to_ascii_lowercase().ends_with(".apk") {
            let prefer_this = apk_url.is_empty() || asset.name.to_ascii_lowercase().contains("arm64");
            if prefer_this {
                apk_name = asset.name;
                apk_url = asset.browser_download_url;
                apk_size = asset.size;
            }
        }
    }

    let has_update = !latest_tag.is_empty()
        && !apk_url.is_empty()
        && is_newer_version(current_version, &latest_tag);

    Ok(UpdateInfo {
        has_update,
        current_version: current_version.to_owned(),
        latest_tag,
        release_url,
        notes,
        apk_name,
        apk_url,
        apk_size,
        sums_url,
    })
}

pub fn check_for_update(current_version: &str) -> Result<UpdateInfo, String> {
    let ua = format!("HyperOS-VietHoa/{current_version}");
    let json_str = read_https_text(LATEST_API_URL, "application/vnd.github+json", &ua)?;
    parse_release_json(current_version, &json_str)
}

#[allow(clippy::too_many_arguments)]
pub fn download_and_verify_in_cache<F>(
    updates_dir: &Path,
    current_version: &str,
    latest_tag: &str,
    apk_name: &str,
    apk_url: &str,
    apk_size: u64,
    sums_url: &str,
    mut on_progress: F,
) -> Result<VerifiedUpdate, String>
where
    F: FnMut(i32, &str),
{
    if sums_url.trim().is_empty() {
        return Err("Bản cập nhật thiếu tệp xác minh toàn vẹn.".to_owned());
    }
    let safe_name = sanitize_asset_filename(apk_name)?;
    let ua = format!("HyperOS-VietHoa/{current_version}");

    on_progress(0, "Đang kiểm tra thông tin bản mới...");
    let sums_text = read_https_text(sums_url, "text/plain", &ua)?;
    let expected = find_expected_sha256(&sums_text, &safe_name)
        .ok_or_else(|| "Không tìm thấy mã xác minh cho bản cập nhật.".to_owned())?;

    fs::create_dir_all(updates_dir)
        .map_err(|e| format!("Không tạo được thư mục tạm cập nhật: {e}"))?;
    clean_update_cache(updates_dir);

    let part_file = updates_dir.join(format!("{safe_name}.part"));
    let verified_file = updates_dir.join(&safe_name);

    let download_res = (|| -> Result<String, String> {
        let mut resp = open_https_get(
            apk_url,
            "application/octet-stream",
            &ua,
            DOWNLOAD_IO_TIMEOUT,
        )?;
        let total_len = resp
            .content_length
            .filter(|&v| v > 0)
            .unwrap_or(apk_size);
        let mut out = File::create(&part_file)
            .map_err(|e| format!("Không tạo được tệp tạm cập nhật: {e}"))?;
        let mut hasher = Sha256::new();
        let mut last_pct: i32 = -1;

        stream_http_body(&mut resp, None, |chunk, total_read| {
            out.write_all(chunk)
                .map_err(|e| format!("Lỗi ghi tệp cập nhật: {e}"))?;
            hasher.update(chunk);
            if total_len > 0 {
                let pct = i32::try_from(
                    total_read
                        .saturating_mul(95)
                        .checked_div(total_len)
                        .unwrap_or(0)
                        .min(95),
                )
                .unwrap_or(95);
                if pct != last_pct {
                    last_pct = pct;
                    let label = format!("Đang tải bản cập nhật... {pct}%");
                    on_progress(pct, &label);
                }
            }
            Ok(())
        })?;
        out.flush()
            .map_err(|e| format!("Lỗi lưu tệp cập nhật: {e}"))?;
        drop(out);

        on_progress(96, "Đang xác minh toàn vẹn...");
        let actual_hex = format!("{:x}", hasher.finalize());
        if !actual_hex.eq_ignore_ascii_case(&expected)
            || !verify_sha256(&part_file, &expected)?
        {
            return Err("Tệp cập nhật không khớp mã xác minh, đã huỷ.".to_owned());
        }

        if verified_file.exists() {
            let _ = fs::remove_file(&verified_file);
        }
        fs::rename(&part_file, &verified_file)
            .map_err(|e| format!("Không hoàn tất tệp cập nhật: {e}"))?;

        on_progress(98, "Đã xác minh, chuẩn bị cài đặt...");
        Ok(expected.to_ascii_lowercase())
    })();

    match download_res {
        Ok(sha256) => Ok(VerifiedUpdate {
            apk_path: verified_file.to_string_lossy().into_owned(),
            sha256,
            tag_name: latest_tag.to_owned(),
        }),
        Err(err) => {
            let _ = fs::remove_file(&part_file);
            let _ = fs::remove_file(&verified_file);
            Err(err)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Cursor;

    #[test]
    fn test_https_tls_config_builds() {
        let cfg = build_https_tls_config().expect("build rustls client config");
        assert!(cfg.alpn_protocols.is_empty());
    }

    #[test]
    fn test_parse_https_url_and_redirects() {
        let parsed = parse_https_url("https://api.github.com/repos/a/b?x=1#frag").expect("valid");
        assert_eq!(parsed.host, "api.github.com");
        assert_eq!(parsed.port, 443);
        assert_eq!(parsed.path_and_query, "/repos/a/b?x=1");

        let custom = parse_https_url("https://example.com:8443/path").expect("valid");
        assert_eq!(custom.port, 8443);
        assert!(parse_https_url("http://example.com/a").is_err());

        assert_eq!(
            resolve_redirect_url(&parsed, "https://objects.githubusercontent.com/file.apk").unwrap(),
            "https://objects.githubusercontent.com/file.apk"
        );
        assert_eq!(
            resolve_redirect_url(&parsed, "//cdn.example.com/x.apk").unwrap(),
            "https://cdn.example.com/x.apk"
        );
        assert_eq!(
            resolve_redirect_url(&parsed, "/v2/latest").unwrap(),
            "https://api.github.com/v2/latest"
        );
        assert_eq!(
            resolve_redirect_url(&parsed, "c").unwrap(),
            "https://api.github.com/repos/a/c"
        );
        assert!(resolve_redirect_url(&parsed, "http://downgrade.example.com").is_err());
    }

    #[test]
    fn test_read_headers_and_chunked_body() {
        let raw = b"HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nContent-Type: text/plain\r\n\r\n5;ext=1\r\nhello\r\n6\r\n world\r\n0\r\n\r\n";
        let mut reader = BufReader::new(Cursor::new(raw.as_slice()));
        let (code, headers) = read_response_headers(&mut reader).expect("headers");
        assert_eq!(code, 200);
        assert!(headers.contains_key("transfer-encoding"));

        let mut resp = HttpResponse {
            reader,
            content_length: None,
            chunked: true,
        };
        let mut out = Vec::new();
        stream_http_body(&mut resp, Some(1024), |chunk, _| {
            out.extend_from_slice(chunk);
            Ok(())
        })
        .expect("chunked body");
        assert_eq!(out, b"hello world");
    }

    #[test]
    fn test_parse_release_json_and_sanitize_name() {
        let json = r#"{
            "tag_name": "v1.2.0",
            "html_url": "https://github.com/PhamTriHien/HyperOS-VietHoa/releases/tag/v1.2.0",
            "body": "  Notes  ",
            "assets": [
                {"name": "app-universal.apk", "browser_download_url": "https://example.com/u.apk", "size": 10},
                {"name": "HyperOS_VietHoa_Mi-v1.2.0-arm64.apk", "browser_download_url": "https://example.com/arm64.apk", "size": 20},
                {"name": "SHA256SUMS.txt", "browser_download_url": "https://example.com/SHA256SUMS.txt", "size": 5}
            ]
        }"#;
        let info = parse_release_json("1.0.8", json).expect("parse");
        assert!(info.has_update);
        assert_eq!(info.apk_name, "HyperOS_VietHoa_Mi-v1.2.0-arm64.apk");
        assert_eq!(info.apk_size, 20);
        assert_eq!(info.notes, "Notes");
        assert_eq!(info.sums_url, "https://example.com/SHA256SUMS.txt");

        assert!(sanitize_asset_filename("app.apk").is_ok());
        assert!(sanitize_asset_filename("../evil.apk").is_err());
        assert!(sanitize_asset_filename("sub/app.apk").is_err());
        assert!(sanitize_asset_filename("").is_err());
    }
}

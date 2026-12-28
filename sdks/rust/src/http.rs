use serde_json::Value;
use std::io::{BufRead, BufReader, Read, Write};
use std::net::TcpStream;
use std::time::Duration;

#[derive(Debug)]
pub struct HttpError {
    pub status: u16,
    pub message: String,
}

impl std::fmt::Display for HttpError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        if self.status > 0 {
            write!(f, "Kompile Harness error ({}): {}", self.status, self.message)
        } else {
            write!(f, "Kompile Harness transport error: {}", self.message)
        }
    }
}

impl std::error::Error for HttpError {}

fn parse_host_port(base_url: &str) -> Result<(String, String), HttpError> {
    let trimmed = base_url.trim().trim_end_matches('/');
    let rest = trimmed
        .strip_prefix("http://")
        .ok_or_else(|| HttpError {
            status: 0,
            message: format!("Only http:// URLs are supported by the zero-dep std transport: {base_url}"),
        })?;
    let (host_port, base_path) = match rest.find('/') {
        Some(idx) => (&rest[..idx], &rest[idx..]),
        None => (rest, ""),
    };
    let addr = if host_port.contains(':') {
        host_port.to_string()
    } else {
        format!("{host_port}:80")
    };
    Ok((addr, base_path.trim_end_matches('/').to_string()))
}

pub fn json_request(
    base_url: &str,
    token: Option<&str>,
    method: &str,
    path: &str,
    body: Option<&Value>,
) -> Result<Value, HttpError> {
    let (addr, base_path) = parse_host_port(base_url)?;
    let mut stream = TcpStream::connect(&addr).map_err(|e| HttpError {
        status: 0,
        message: format!("connect {addr}: {e}"),
    })?;
    let _ = stream.set_read_timeout(Some(Duration::from_secs(300)));

    let payload = body
        .map(|b| serde_json::to_vec(b).unwrap_or_default())
        .unwrap_or_default();
    let full_path = format!("{base_path}{path}");

    let mut req = format!(
        "{method} {full_path} HTTP/1.1\r\nHost: {addr}\r\nConnection: close\r\n"
    );
    if let Some(tok) = token {
        req.push_str(&format!("Authorization: Bearer {tok}\r\n"));
    }
    if body.is_some() {
        req.push_str(&format!(
            "Content-Type: application/json\r\nContent-Length: {}\r\n",
            payload.len()
        ));
    }
    req.push_str("\r\n");

    stream.write_all(req.as_bytes()).map_err(io_err)?;
    if !payload.is_empty() {
        stream.write_all(&payload).map_err(io_err)?;
    }
    stream.flush().map_err(io_err)?;

    let mut reader = BufReader::new(stream);
    let (status, chunked, content_length) = read_status_and_headers(&mut reader)?;
    let body_bytes = read_body(&mut reader, chunked, content_length)?;
    let text = String::from_utf8_lossy(&body_bytes).trim().to_string();
    let parsed: Value = if text.is_empty() {
        serde_json::json!({})
    } else {
        serde_json::from_str(&text).unwrap_or_else(|_| serde_json::json!({ "raw": text }))
    };

    if status >= 400 {
        let msg = parsed
            .get("error")
            .and_then(|v| v.as_str())
            .map(|s| s.to_string())
            .unwrap_or(text);
        return Err(HttpError { status, message: msg });
    }
    Ok(parsed)
}

pub fn stream_sse<F>(
    base_url: &str,
    token: Option<&str>,
    path: &str,
    body: &Value,
    mut on_event: F,
) -> Result<(), HttpError>
where
    F: FnMut(&str, Value) -> Result<(), HttpError>,
{
    let (addr, base_path) = parse_host_port(base_url)?;
    let mut stream = TcpStream::connect(&addr).map_err(|e| HttpError {
        status: 0,
        message: format!("connect {addr}: {e}"),
    })?;
    let _ = stream.set_read_timeout(Some(Duration::from_secs(300)));

    let payload = serde_json::to_vec(body).unwrap_or_default();
    let full_path = format!("{base_path}{path}");

    let mut req = format!(
        "POST {full_path} HTTP/1.1\r\nHost: {addr}\r\nAccept: text/event-stream\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n",
        payload.len()
    );
    if let Some(tok) = token {
        req.push_str(&format!("Authorization: Bearer {tok}\r\n"));
    }
    req.push_str("\r\n");

    stream.write_all(req.as_bytes()).map_err(io_err)?;
    stream.write_all(&payload).map_err(io_err)?;
    stream.flush().map_err(io_err)?;

    let mut reader = BufReader::new(stream);
    let (status, chunked, content_length) = read_status_and_headers(&mut reader)?;
    if status >= 400 {
        let err_bytes = read_body(&mut reader, chunked, content_length)?;
        return Err(HttpError {
            status,
            message: String::from_utf8_lossy(&err_bytes).to_string(),
        });
    }

    let mut event_type = String::from("message");
    let mut data_lines: Vec<String> = Vec::new();

    let mut handle_line = |line: &str| -> Result<(), HttpError> {
        let line = line.trim_end_matches(&['\r', '\n'][..]);
        if line.is_empty() {
            if !data_lines.is_empty() {
                let joined = data_lines.join("\n");
                data_lines.clear();
                let mut ev_type = std::mem::replace(&mut event_type, String::from("message"));
                let parsed: Value = serde_json::from_str(&joined).map_err(|e| HttpError {
                    status: 0,
                    message: format!("invalid SSE JSON: {e}"),
                })?;
                if let Some(t) = parsed.get("type").and_then(|v| v.as_str()) {
                    if !t.is_empty() {
                        ev_type = t.to_string();
                    }
                }
                on_event(&ev_type, parsed)?;
            }
        } else if line.starts_with(':') {
            // keepalive
        } else if let Some(rest) = line.strip_prefix("event:") {
            event_type = rest.trim().to_string();
        } else if let Some(rest) = line.strip_prefix("data:") {
            data_lines.push(rest.trim().to_string());
        }
        Ok(())
    };

    if chunked {
        let mut buf = String::new();
        loop {
            let mut size_line = String::new();
            if reader.read_line(&mut size_line).map_err(io_err)? == 0 {
                break;
            }
            let size_hex = size_line.trim().split(';').next().unwrap_or("0");
            let chunk_size = usize::from_str_radix(size_hex, 16).unwrap_or(0);
            if chunk_size == 0 {
                break;
            }
            let mut chunk = vec![0u8; chunk_size];
            reader.read_exact(&mut chunk).map_err(io_err)?;
            let mut crlf = [0u8; 2];
            let _ = reader.read_exact(&mut crlf);
            buf.push_str(&String::from_utf8_lossy(&chunk));
            while let Some(pos) = buf.find('\n') {
                let line = buf[..=pos].to_string();
                buf.drain(..=pos);
                handle_line(&line)?;
            }
        }
        if !buf.is_empty() {
            handle_line(&buf)?;
            handle_line("")?;
        }
    } else {
        let mut line = String::new();
        while reader.read_line(&mut line).map_err(io_err)? > 0 {
            handle_line(&line)?;
            line.clear();
        }
        handle_line("")?;
    }
    Ok(())
}

fn read_status_and_headers<R: BufRead>(reader: &mut R) -> Result<(u16, bool, Option<usize>), HttpError> {
    let mut status_line = String::new();
    reader.read_line(&mut status_line).map_err(io_err)?;
    let status: u16 = status_line
        .split_whitespace()
        .nth(1)
        .and_then(|s| s.parse().ok())
        .ok_or_else(|| HttpError {
            status: 0,
            message: format!("invalid HTTP status line: {status_line:?}"),
        })?;

    let mut chunked = false;
    let mut content_length = None;
    let mut line = String::new();
    loop {
        line.clear();
        let n = reader.read_line(&mut line).map_err(io_err)?;
        if n == 0 || line == "\r\n" || line == "\n" {
            break;
        }
        if let Some((k, v)) = line.split_once(':') {
            let key = k.trim().to_ascii_lowercase();
            let val = v.trim();
            if key == "transfer-encoding" && val.to_ascii_lowercase().contains("chunked") {
                chunked = true;
            } else if key == "content-length" {
                content_length = val.parse().ok();
            }
        }
    }
    Ok((status, chunked, content_length))
}

fn read_body<R: BufRead>(reader: &mut R, chunked: bool, content_length: Option<usize>) -> Result<Vec<u8>, HttpError> {
    if chunked {
        let mut out = Vec::new();
        loop {
            let mut size_line = String::new();
            if reader.read_line(&mut size_line).map_err(io_err)? == 0 {
                break;
            }
            let size_hex = size_line.trim().split(';').next().unwrap_or("0");
            let chunk_size = usize::from_str_radix(size_hex, 16).unwrap_or(0);
            if chunk_size == 0 {
                break;
            }
            let mut chunk = vec![0u8; chunk_size];
            reader.read_exact(&mut chunk).map_err(io_err)?;
            out.extend_from_slice(&chunk);
            let mut crlf = [0u8; 2];
            let _ = reader.read_exact(&mut crlf);
        }
        Ok(out)
    } else if let Some(len) = content_length {
        let mut out = vec![0u8; len];
        reader.read_exact(&mut out).map_err(io_err)?;
        Ok(out)
    } else {
        let mut out = Vec::new();
        reader.read_to_end(&mut out).map_err(io_err)?;
        Ok(out)
    }
}

fn io_err(e: std::io::Error) -> HttpError {
    HttpError {
        status: 0,
        message: e.to_string(),
    }
}

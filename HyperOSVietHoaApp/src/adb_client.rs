use std::io::{self, Read, Write};
use std::net::{IpAddr, SocketAddr, TcpStream};
use std::path::Path;
use std::time::Duration;

use rustls::pki_types::ServerName;
use rustls::{ClientConnection, StreamOwned};
use serde::Serialize;

use crate::adb_crypto::{build_rustls_client_config, ensure_identity, sign_adb_token};

const A_CNXN: u32 = 0x4e58_4e43;
const A_OPEN: u32 = 0x4e45_504f;
const A_OKAY: u32 = 0x5941_4b4f;
const A_CLSE: u32 = 0x4553_4c43;
const A_WRTE: u32 = 0x4554_5257;
const A_AUTH: u32 = 0x4854_5541;
const A_STLS: u32 = 0x534c_5453;

const A_VERSION: u32 = 0x0100_0001;
const A_STLS_VERSION: u32 = 0x0100_0000;
const MAX_PAYLOAD: u32 = 1024 * 1024;
const ADB_HEADER_LEN: usize = 24;

const ADB_AUTH_TOKEN: u32 = 1;
const ADB_AUTH_SIGNATURE: u32 = 2;
const ADB_AUTH_RSAPUBLICKEY: u32 = 3;

const SHELL_V2_STDOUT: u8 = 1;
const SHELL_V2_STDERR: u8 = 2;
const SHELL_V2_EXIT: u8 = 3;

const CONNECT_TIMEOUT: Duration = Duration::from_millis(600);
const PROBE_TIMEOUT: Duration = Duration::from_millis(2500);
const AUTH_PROMPT_TIMEOUT: Duration = Duration::from_secs(25);
const EXEC_TIMEOUT: Duration = Duration::from_secs(60);
const CLIENT_BANNER: &[u8] = b"host::features=shell_v2,cmd\0";

#[derive(Debug, Clone, Serialize)]
pub struct AdbProbeResult {
    pub status: String,
    pub banner: String,
    pub error: String,
}

#[derive(Debug, Clone, Serialize)]
pub struct AdbExecResult {
    pub exit_code: i32,
    pub stdout: String,
    pub stderr: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
struct AdbMessage {
    command: u32,
    arg0: u32,
    arg1: u32,
    payload: Vec<u8>,
}

impl AdbMessage {
    fn new(command: u32, arg0: u32, arg1: u32, payload: Vec<u8>) -> Self {
        Self {
            command,
            arg0,
            arg1,
            payload,
        }
    }

    fn checksum(payload: &[u8]) -> u32 {
        payload.iter().fold(0u32, |acc, &b| acc.wrapping_add(b as u32))
    }

    fn encode(&self) -> Vec<u8> {
        let mut buf = Vec::with_capacity(ADB_HEADER_LEN + self.payload.len());
        buf.extend_from_slice(&self.command.to_le_bytes());
        buf.extend_from_slice(&self.arg0.to_le_bytes());
        buf.extend_from_slice(&self.arg1.to_le_bytes());
        buf.extend_from_slice(&(self.payload.len() as u32).to_le_bytes());
        buf.extend_from_slice(&Self::checksum(&self.payload).to_le_bytes());
        buf.extend_from_slice(&(self.command ^ 0xffff_ffff).to_le_bytes());
        buf.extend_from_slice(&self.payload);
        buf
    }

    fn read_from<R: Read>(reader: &mut R) -> io::Result<Self> {
        let mut hdr = [0u8; ADB_HEADER_LEN];
        reader.read_exact(&mut hdr)?;
        let command = u32::from_le_bytes([hdr[0], hdr[1], hdr[2], hdr[3]]);
        let arg0 = u32::from_le_bytes([hdr[4], hdr[5], hdr[6], hdr[7]]);
        let arg1 = u32::from_le_bytes([hdr[8], hdr[9], hdr[10], hdr[11]]);
        let data_len = u32::from_le_bytes([hdr[12], hdr[13], hdr[14], hdr[15]]) as usize;
        let magic = u32::from_le_bytes([hdr[20], hdr[21], hdr[22], hdr[23]]);
        if magic != (command ^ 0xffff_ffff) {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "Invalid ADB message magic",
            ));
        }
        if data_len > MAX_PAYLOAD as usize {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "ADB payload exceeds max limit",
            ));
        }
        let mut payload = vec![0u8; data_len];
        if data_len > 0 {
            reader.read_exact(&mut payload)?;
        }
        Ok(Self {
            command,
            arg0,
            arg1,
            payload,
        })
    }

    fn write_to<W: Write>(&self, writer: &mut W) -> io::Result<()> {
        writer.write_all(&self.encode())?;
        writer.flush()
    }
}

enum AdbTransport {
    Plain(TcpStream),
    Tls(Box<StreamOwned<ClientConnection, TcpStream>>),
}

impl AdbTransport {
    fn set_read_timeout(&self, timeout: Duration) {
        match self {
            Self::Plain(sock) => {
                let _ = sock.set_read_timeout(Some(timeout));
            }
            Self::Tls(stream) => {
                let _ = stream.sock.set_read_timeout(Some(timeout));
            }
        }
    }

    fn set_write_timeout(&self, timeout: Duration) {
        match self {
            Self::Plain(sock) => {
                let _ = sock.set_write_timeout(Some(timeout));
            }
            Self::Tls(stream) => {
                let _ = stream.sock.set_write_timeout(Some(timeout));
            }
        }
    }

    fn write_msg(&mut self, msg: &AdbMessage) -> io::Result<()> {
        match self {
            Self::Plain(sock) => msg.write_to(sock),
            Self::Tls(stream) => msg.write_to(stream),
        }
    }

    fn read_msg(&mut self) -> io::Result<AdbMessage> {
        match self {
            Self::Plain(sock) => AdbMessage::read_from(sock),
            Self::Tls(stream) => AdbMessage::read_from(stream),
        }
    }
}

fn connect_and_auth(
    key_dir: &Path,
    host: &str,
    port: u16,
    allow_prompt: bool,
    io_timeout: Duration,
) -> Result<(AdbTransport, bool, String), AdbProbeResult> {
    let fail = |status: &str, err: String| AdbProbeResult {
        status: status.to_owned(),
        banner: String::new(),
        error: err,
    };

    let identity = ensure_identity(key_dir).map_err(|e| fail("ERROR", e))?;
    let addr: SocketAddr = format!("{host}:{port}")
        .parse()
        .map_err(|e| fail("ERROR", format!("Địa chỉ ADB không hợp lệ: {e}")))?;

    let tcp = TcpStream::connect_timeout(&addr, CONNECT_TIMEOUT)
        .map_err(|e| fail("UNREACHABLE", format!("Không kết nối được {host}:{port}: {e}")))?;
    let _ = tcp.set_nodelay(true);
    let _ = tcp.set_read_timeout(Some(io_timeout));
    let _ = tcp.set_write_timeout(Some(io_timeout));

    let mut transport = AdbTransport::Plain(tcp);
    let cnxn = AdbMessage::new(A_CNXN, A_VERSION, MAX_PAYLOAD, CLIENT_BANNER.to_vec());
    transport
        .write_msg(&cnxn)
        .map_err(|e| fail("UNREACHABLE", format!("Lỗi gửi CNXN: {e}")))?;

    let mut sent_signature = false;
    let mut sent_pubkey = false;
    let mut is_tls = false;

    loop {
        let msg = match transport.read_msg() {
            Ok(m) => m,
            Err(e) => {
                if is_tls {
                    return Err(fail("NEED_PAIRING", format!("Thiết bị từ chối kết nối bảo mật: {e}")));
                }
                return Err(fail("UNREACHABLE", format!("Lỗi đọc phản hồi ADB: {e}")));
            }
        };

        match msg.command {
            A_CNXN => {
                let banner = String::from_utf8_lossy(&msg.payload)
                    .trim_end_matches('\0')
                    .to_owned();
                return Ok((transport, is_tls, banner));
            }
            A_STLS => {
                if is_tls {
                    return Err(fail("NEED_PAIRING", "Phản hồi STLS lặp lại".to_owned()));
                }
                let reply = AdbMessage::new(A_STLS, A_STLS_VERSION, 0, Vec::new());
                transport
                    .write_msg(&reply)
                    .map_err(|e| fail("UNREACHABLE", format!("Lỗi gửi STLS: {e}")))?;

                let plain_sock = match transport {
                    AdbTransport::Plain(sock) => sock,
                    AdbTransport::Tls(_) => unreachable!(),
                };
                let tls_cfg =
                    build_rustls_client_config(&identity).map_err(|e| fail("ERROR", e))?;
                let server_ip: IpAddr = addr.ip();
                let conn = ClientConnection::new(tls_cfg, ServerName::IpAddress(server_ip.into()))
                    .map_err(|e| fail("ERROR", format!("Lỗi khởi tạo TLS ADB: {e}")))?;
                let mut tls_stream = StreamOwned::new(conn, plain_sock);
                while tls_stream.conn.is_handshaking() {
                    if let Err(e) = tls_stream.conn.complete_io(&mut tls_stream.sock) {
                        return Err(fail("NEED_PAIRING", format!("Chưa ghép nối thiết bị: {e}")));
                    }
                }
                transport = AdbTransport::Tls(Box::new(tls_stream));
                transport.set_read_timeout(io_timeout);
                transport.set_write_timeout(io_timeout);
                is_tls = true;
            }
            A_AUTH if msg.arg0 == ADB_AUTH_TOKEN => {
                if !sent_signature {
                    let sig = sign_adb_token(&identity.priv_key, &msg.payload)
                        .map_err(|e| fail("ERROR", e))?;
                    transport
                        .write_msg(&AdbMessage::new(A_AUTH, ADB_AUTH_SIGNATURE, 0, sig))
                        .map_err(|e| fail("UNREACHABLE", format!("Lỗi gửi chữ ký ADB: {e}")))?;
                    sent_signature = true;
                } else if !sent_pubkey {
                    if !allow_prompt {
                        return Err(fail(
                            "NEED_USB_AUTH",
                            "Cần xác nhận hộp thoại Cho phép Gỡ lỗi USB trên màn hình".to_owned(),
                        ));
                    }
                    let mut pub_payload = identity.adb_pubkey_str.as_bytes().to_vec();
                    pub_payload.push(0);
                    transport.set_read_timeout(AUTH_PROMPT_TIMEOUT);
                    transport
                        .write_msg(&AdbMessage::new(
                            A_AUTH,
                            ADB_AUTH_RSAPUBLICKEY,
                            0,
                            pub_payload,
                        ))
                        .map_err(|e| fail("UNREACHABLE", format!("Lỗi gửi khóa công khai ADB: {e}")))?;
                    sent_pubkey = true;
                } else {
                    return Err(fail("NEED_USB_AUTH", "Quyền Gỡ lỗi USB chưa được chấp nhận".to_owned()));
                }
            }
            other => {
                return Err(fail("UNREACHABLE", format!("Phản hồi ADB không mong đợi: 0x{other:08x}")));
            }
        }
    }
}

pub fn probe_adb(key_dir: &Path, host: &str, port: u16, allow_prompt: bool) -> AdbProbeResult {
    let timeout = if allow_prompt {
        AUTH_PROMPT_TIMEOUT
    } else {
        PROBE_TIMEOUT
    };
    match connect_and_auth(key_dir, host, port, allow_prompt, timeout) {
        Ok((_, is_tls, banner)) => AdbProbeResult {
            status: if is_tls {
                "READY_TLS".to_owned()
            } else {
                "READY_TCP".to_owned()
            },
            banner,
            error: String::new(),
        },
        Err(res) => res,
    }
}

struct ShellV2Decoder {
    buf: Vec<u8>,
    stdout: Vec<u8>,
    stderr: Vec<u8>,
    exit_code: Option<i32>,
}

impl ShellV2Decoder {
    fn new() -> Self {
        Self {
            buf: Vec::new(),
            stdout: Vec::new(),
            stderr: Vec::new(),
            exit_code: None,
        }
    }

    fn feed(&mut self, data: &[u8]) {
        self.buf.extend_from_slice(data);
        let mut cursor = 0usize;
        while self.buf.len() - cursor >= 5 {
            let id = self.buf[cursor];
            let len = u32::from_le_bytes([
                self.buf[cursor + 1],
                self.buf[cursor + 2],
                self.buf[cursor + 3],
                self.buf[cursor + 4],
            ]) as usize;
            if self.buf.len() - cursor < 5 + len {
                break;
            }
            let chunk = &self.buf[cursor + 5..cursor + 5 + len];
            match id {
                SHELL_V2_STDOUT => self.stdout.extend_from_slice(chunk),
                SHELL_V2_STDERR => self.stderr.extend_from_slice(chunk),
                SHELL_V2_EXIT => {
                    if let Some(&code) = chunk.first() {
                        self.exit_code = Some(code as i32);
                    }
                }
                _ => {}
            }
            cursor += 5 + len;
        }
        if cursor > 0 {
            self.buf.drain(..cursor);
        }
    }
}

pub fn exec_shell(key_dir: &Path, host: &str, port: u16, command: &str) -> Result<AdbExecResult, String> {
    let (mut transport, _is_tls, banner) = connect_and_auth(key_dir, host, port, false, PROBE_TIMEOUT)
        .map_err(|r| {
            if r.error.is_empty() {
                r.status
            } else {
                r.error
            }
        })?;
    transport.set_read_timeout(EXEC_TIMEOUT);
    transport.set_write_timeout(EXEC_TIMEOUT);

    let use_v2 = banner.contains("shell_v2");
    let local_id = 1u32;
    let open_dest = if use_v2 {
        format!("shell,v2,TERM=dumb:{command}\0")
    } else {
        format!("shell:{command}\0")
    };
    transport
        .write_msg(&AdbMessage::new(A_OPEN, local_id, 0, open_dest.into_bytes()))
        .map_err(|e| format!("Lỗi mở lệnh ADB: {e}"))?;

    let mut remote_id: Option<u32> = None;
    let mut decoder = ShellV2Decoder::new();
    let mut raw_stdout = Vec::new();

    loop {
        let msg = transport
            .read_msg()
            .map_err(|e| format!("Lỗi nhận kết quả lệnh ADB: {e}"))?;
        match msg.command {
            A_OKAY if msg.arg1 == local_id => {
                remote_id = Some(msg.arg0);
            }
            A_WRTE if msg.arg1 == local_id => {
                let rid = msg.arg0;
                remote_id = Some(rid);
                if use_v2 {
                    decoder.feed(&msg.payload);
                } else {
                    raw_stdout.extend_from_slice(&msg.payload);
                }
                transport
                    .write_msg(&AdbMessage::new(A_OKAY, local_id, rid, Vec::new()))
                    .map_err(|e| format!("Lỗi xác nhận dữ liệu ADB: {e}"))?;
            }
            A_CLSE if msg.arg1 == local_id || (remote_id.is_some() && Some(msg.arg0) == remote_id) => {
                let rid = remote_id.unwrap_or(msg.arg0);
                let _ = transport.write_msg(&AdbMessage::new(A_CLSE, local_id, rid, Vec::new()));
                break;
            }
            _ => {}
        }
    }

    if use_v2 {
        Ok(AdbExecResult {
            exit_code: decoder.exit_code.unwrap_or(0),
            stdout: String::from_utf8_lossy(&decoder.stdout).into_owned(),
            stderr: String::from_utf8_lossy(&decoder.stderr).into_owned(),
        })
    } else {
        Ok(AdbExecResult {
            exit_code: 0,
            stdout: String::from_utf8_lossy(&raw_stdout).into_owned(),
            stderr: String::new(),
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Cursor;

    #[test]
    fn test_adb_message_roundtrip_and_bad_magic() {
        let msg = AdbMessage::new(A_OPEN, 7, 0, b"shell,v2,TERM=dumb:id\0".to_vec());
        let encoded = msg.encode();
        let mut cursor = Cursor::new(encoded.clone());
        let decoded = AdbMessage::read_from(&mut cursor).expect("decode");
        assert_eq!(decoded, msg);

        let mut bad = encoded;
        bad[20] ^= 0xff;
        assert!(AdbMessage::read_from(&mut Cursor::new(bad)).is_err());
    }

    #[test]
    fn test_shell_v2_decoder_handles_split_chunks() {
        let mut stream = Vec::new();
        stream.push(SHELL_V2_STDOUT);
        stream.extend_from_slice(&5u32.to_le_bytes());
        stream.extend_from_slice(b"hello");
        stream.push(SHELL_V2_STDERR);
        stream.extend_from_slice(&3u32.to_le_bytes());
        stream.extend_from_slice(b"err");
        stream.push(SHELL_V2_EXIT);
        stream.extend_from_slice(&1u32.to_le_bytes());
        stream.push(0);

        let mut dec = ShellV2Decoder::new();
        dec.feed(&stream[..3]);
        dec.feed(&stream[3..11]);
        dec.feed(&stream[11..]);
        assert_eq!(String::from_utf8(dec.stdout).unwrap(), "hello");
        assert_eq!(String::from_utf8(dec.stderr).unwrap(), "err");
        assert_eq!(dec.exit_code, Some(0));
    }
}

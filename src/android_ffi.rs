use crate::library::verify_wal_ledger;
use crate::server::{
    serve_http_ui_with_shutdown, set_android_native_http, AndroidHttpFetchFn, AndroidHttpFreeFn,
};
use std::collections::BTreeMap;
use std::ffi::{CStr, CString};
use std::os::raw::c_char;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

static SERVERS: Mutex<Option<BTreeMap<i32, Arc<AtomicBool>>>> = Mutex::new(None);

#[no_mangle]
pub extern "C" fn kortube_register_http_cb(
    fetch_fn: AndroidHttpFetchFn,
    free_fn: AndroidHttpFreeFn,
) {
    set_android_native_http(fetch_fn, free_fn);
}

#[no_mangle]
pub extern "C" fn kortube_start_server(
    ws_dir: *const c_char,
    listen_addr: *const c_char,
) -> i32 {
    if ws_dir.is_null() {
        return -1;
    }
    let Ok(ws_str) = unsafe { CStr::from_ptr(ws_dir) }.to_str() else {
        return -1;
    };
    let listen_str = if listen_addr.is_null() {
        "127.0.0.1:0".to_string()
    } else {
        unsafe { CStr::from_ptr(listen_addr) }
            .to_str()
            .unwrap_or("127.0.0.1:0")
            .to_string()
    };

    let ws_path = PathBuf::from(ws_str);
    let slot = Arc::new(Mutex::new(None::<String>));
    let shutdown = Arc::new(AtomicBool::new(false));
    let slot_t = Arc::clone(&slot);
    let sd_t = Arc::clone(&shutdown);

    std::thread::spawn(move || {
        if serve_http_ui_with_shutdown(&ws_path, &listen_str, Some(Arc::clone(&slot_t)), Arc::clone(&sd_t)).is_err()
            && listen_str != "127.0.0.1:0"
        {
            let _ = serve_http_ui_with_shutdown(&ws_path, "127.0.0.1:0", Some(slot_t), sd_t);
        }
    });

    for _ in 0..150 {
        if let Some(addr) = slot.lock().unwrap().clone() {
            if let Some((_, p_str)) = addr.rsplit_once(':') {
                if let Ok(port) = p_str.parse::<i32>() {
                    let mut guard = SERVERS.lock().unwrap();
                    let map = guard.get_or_insert_with(BTreeMap::new);
                    map.insert(port, shutdown);
                    return port;
                }
            }
        }
        std::thread::sleep(Duration::from_millis(20));
    }
    shutdown.store(true, Ordering::SeqCst);
    -2
}

#[no_mangle]
pub extern "C" fn kortube_stop_server(port: i32) {
    let mut guard = SERVERS.lock().unwrap();
    if let Some(map) = guard.as_mut() {
        if let Some(sd) = map.remove(&port) {
            sd.store(true, Ordering::SeqCst);
        }
    }
}

#[no_mangle]
pub extern "C" fn kortube_verify_wal(
    ws_dir: *const c_char,
    out_buf: *mut c_char,
    cap: usize,
) -> i32 {
    if ws_dir.is_null() || out_buf.is_null() || cap == 0 {
        return -1;
    }
    let Ok(ws_str) = unsafe { CStr::from_ptr(ws_dir) }.to_str() else {
        return -1;
    };
    let msg = match verify_wal_ledger(PathBuf::from(ws_str).as_path()) {
        Ok((n, h)) => format!("WAL VALID ({n} ops, head={})", &h[..12.min(h.len())]),
        Err(e) => format!("WAL ERROR: {e}"),
    };
    if let Ok(c) = CString::new(msg) {
        let bytes = c.as_bytes_with_nul();
        let copy_len = bytes.len().min(cap);
        unsafe {
            std::ptr::copy_nonoverlapping(bytes.as_ptr(), out_buf as *mut u8, copy_len);
            *out_buf.add(cap - 1) = 0;
        }
        0
    } else {
        -1
    }
}

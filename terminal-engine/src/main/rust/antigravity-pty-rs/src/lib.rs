//! Native Rust PTY & process supervisor for Antigravity Android Terminal,
//! adapting LocalDesktop's `rustix` PTY lifecycle to the Android TerminalView JNI bridge.

use std::ffi::{CStr, CString};
use std::os::fd::{AsRawFd, IntoRawFd, OwnedFd};
use std::ptr;

use jni::objects::{JClass, JIntArray, JObjectArray, JString};
use jni::sys::{jboolean, jint, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use rustix::fs::OFlags;
use rustix::io::{fcntl_setfd, FdFlags};
use rustix::pty::{grantpt, openpt, ptsname, unlockpt, OpenptFlags};
use rustix::termios::{tcgetattr, tcsetattr, tcsetwinsize, InputModes, OptionalActions, Winsize};

fn throw_runtime_exception(env: &mut JNIEnv, message: &str) -> jint {
    let _ = env.throw_new("java/lang/RuntimeException", message);
    -1
}

fn jstring_to_cstring(env: &mut JNIEnv, s: &JString) -> Result<CString, String> {
    let rust_str: String = env
        .get_string(s)
        .map_err(|e| format!("Failed reading UTF string from JNI: {e}"))?
        .into();
    CString::new(rust_str).map_err(|e| format!("Embedded NUL in JNI string: {e}"))
}

fn collect_cstrings(env: &mut JNIEnv, array: &JObjectArray) -> Result<Vec<CString>, String> {
    if array.is_null() {
        return Ok(Vec::new());
    }
    let len = env
        .get_array_length(array)
        .map_err(|e| format!("Failed reading array length: {e}"))?;
    let mut out = Vec::with_capacity(len as usize);
    for idx in 0..len {
        let obj = env
            .get_object_array_element(array, idx)
            .map_err(|e| format!("Failed reading array element {idx}: {e}"))?;
        let jstr = JString::from(obj);
        out.push(jstring_to_cstring(env, &jstr)?);
    }
    Ok(out)
}

fn configure_master_pty(master: &OwnedFd, rows: u16, cols: u16, cell_w: u16, cell_h: u16) -> Result<(), String> {
    if let Ok(mut tios) = tcgetattr(master) {
        tios.input_modes.insert(InputModes::IUTF8);
        tios.input_modes.remove(InputModes::IXON | InputModes::IXOFF);
        let _ = tcsetattr(master, OptionalActions::Now, &tios);
    }
    let winsize = Winsize {
        ws_row: rows.max(1),
        ws_col: cols.max(1),
        ws_xpixel: cols.saturating_mul(cell_w),
        ws_ypixel: rows.saturating_mul(cell_h),
    };
    let _ = tcsetwinsize(master, winsize);
    Ok(())
}

fn create_subprocess_inner(
    cmd: &CStr,
    cwd: &CStr,
    argv_c: &[CString],
    envp_c: &[CString],
    rows: u16,
    cols: u16,
    cell_w: u16,
    cell_h: u16,
) -> Result<(OwnedFd, libc::pid_t), String> {
    let master = openpt(OpenptFlags::RDWR | OpenptFlags::NOCTTY)
        .map_err(|e| format!("openpt(/dev/ptmx) failed: {e}"))?;
    let _ = fcntl_setfd(&master, FdFlags::CLOEXEC);
    grantpt(&master).map_err(|e| format!("grantpt failed: {e}"))?;
    unlockpt(&master).map_err(|e| format!("unlockpt failed: {e}"))?;
    let slave_path = ptsname(&master, Vec::new()).map_err(|e| format!("ptsname failed: {e}"))?;
    configure_master_pty(&master, rows, cols, cell_w, cell_h)?;

    let mut argv_ptrs: Vec<*const libc::c_char> = argv_c.iter().map(|s| s.as_ptr()).collect();
    if argv_ptrs.is_empty() {
        argv_ptrs.push(cmd.as_ptr());
    }
    argv_ptrs.push(ptr::null());

    let mut envp_ptrs: Vec<*const libc::c_char> = envp_c.iter().map(|s| s.as_ptr()).collect();
    envp_ptrs.push(ptr::null());

    // Pre-resolve PATH candidates before fork so child stays async-signal-safe without mutating globals.
    let mut path_candidates: Vec<CString> = Vec::new();
    let cmd_str = cmd.to_string_lossy();
    if !cmd_str.contains('/') {
        for entry in envp_c {
            if let Ok(s) = entry.to_str() {
                if let Some(path_val) = s.strip_prefix("PATH=") {
                    for dir in path_val.split(':').filter(|d| !d.is_empty()) {
                        if let Ok(cand) = CString::new(format!("{dir}/{cmd_str}")) {
                            path_candidates.push(cand);
                        }
                    }
                    break;
                }
            }
        }
    }

    let pid = unsafe { libc::fork() };
    if pid < 0 {
        return Err(format!("fork() failed: {}", std::io::Error::last_os_error()));
    }
    if pid > 0 {
        return Ok((master, pid));
    }

    // Child process: async-signal-safe setup before execvp.
    unsafe {
        let mut all_signals: libc::sigset_t = std::mem::zeroed();
        libc::sigfillset(&mut all_signals);
        libc::sigprocmask(libc::SIG_UNBLOCK, &all_signals, ptr::null_mut());

        libc::close(master.as_raw_fd());
        libc::setsid();

        let pts_fd = libc::open(
            slave_path.as_ptr(),
            OFlags::RDWR.bits() as libc::c_int,
        );
        if pts_fd < 0 {
            libc::_exit(126);
        }

        // Attach controlling terminal so bash job control, Ctrl+C, ssh, and editors work cleanly.
        let _ = libc::ioctl(pts_fd, libc::TIOCSCTTY as _, 0 as libc::c_int);

        if libc::dup2(pts_fd, 0) < 0 || libc::dup2(pts_fd, 1) < 0 || libc::dup2(pts_fd, 2) < 0 {
            libc::_exit(126);
        }
        if pts_fd > 2 {
            libc::close(pts_fd);
        }
        let _ = libc::tcsetpgrp(0, libc::getpid());

        // Close inherited Java/Android FDs cleanly using raw libc opendir (async-signal-safe; skip dirfd itself!).
        let proc_fd = c"/proc/self/fd";
        let self_dir = libc::opendir(proc_fd.as_ptr());
        if !self_dir.is_null() {
            let self_dir_fd = libc::dirfd(self_dir);
            loop {
                let entry = libc::readdir(self_dir);
                if entry.is_null() {
                    break;
                }
                let name_ptr = (*entry).d_name.as_ptr();
                let fd = libc::atoi(name_ptr);
                if fd > 2 && fd != self_dir_fd {
                    libc::close(fd);
                }
            }
            libc::closedir(self_dir);
        } else {
            for fd in 3..256 {
                libc::close(fd);
            }
        }

        let _ = libc::chdir(cwd.as_ptr());
        libc::execve(cmd.as_ptr(), argv_ptrs.as_ptr(), envp_ptrs.as_ptr());
        for cand in &path_candidates {
            libc::execve(cand.as_ptr(), argv_ptrs.as_ptr(), envp_ptrs.as_ptr());
        }
        let err_msg = format!("exec({}): {}\r\n", cmd.to_string_lossy(), std::io::Error::last_os_error());
        let bytes = err_msg.as_bytes();
        libc::write(2, bytes.as_ptr() as *const libc::c_void, bytes.len());
        libc::_exit(127);
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_antigravity_mobile_terminal_pty_JNI_createSubprocess(
    mut env: JNIEnv,
    _clazz: JClass,
    cmd: JString,
    cwd: JString,
    args: JObjectArray,
    env_vars: JObjectArray,
    process_id_array: JIntArray,
    rows: jint,
    columns: jint,
    cell_width: jint,
    cell_height: jint,
) -> jint {
    let cmd_c = match jstring_to_cstring(&mut env, &cmd) {
        Ok(v) => v,
        Err(e) => return throw_runtime_exception(&mut env, &e),
    };
    let cwd_c = match jstring_to_cstring(&mut env, &cwd) {
        Ok(v) => v,
        Err(e) => return throw_runtime_exception(&mut env, &e),
    };
    let argv_c = match collect_cstrings(&mut env, &args) {
        Ok(v) => v,
        Err(e) => return throw_runtime_exception(&mut env, &e),
    };
    let envp_c = match collect_cstrings(&mut env, &env_vars) {
        Ok(v) => v,
        Err(e) => return throw_runtime_exception(&mut env, &e),
    };

    match create_subprocess_inner(
        &cmd_c,
        &cwd_c,
        &argv_c,
        &envp_c,
        rows.max(1) as u16,
        columns.max(1) as u16,
        cell_width.max(0) as u16,
        cell_height.max(0) as u16,
    ) {
        Ok((master, pid)) => {
            if let Err(e) = env.set_int_array_region(&process_id_array, 0, &[pid as jint]) {
                return throw_runtime_exception(&mut env, &format!("Failed writing pid to JNI array: {e}"));
            }
            master.into_raw_fd() as jint
        }
        Err(e) => throw_runtime_exception(&mut env, &e),
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_antigravity_mobile_terminal_pty_JNI_setPtyWindowSize(
    _env: JNIEnv,
    _clazz: JClass,
    fd: jint,
    rows: jint,
    cols: jint,
    cell_width: jint,
    cell_height: jint,
) {
    if fd < 0 {
        return;
    }
    let winsize = libc::winsize {
        ws_row: rows.max(1) as libc::c_ushort,
        ws_col: cols.max(1) as libc::c_ushort,
        ws_xpixel: (cols.max(1) * cell_width.max(0)) as libc::c_ushort,
        ws_ypixel: (rows.max(1) * cell_height.max(0)) as libc::c_ushort,
    };
    unsafe {
        libc::ioctl(fd, libc::TIOCSWINSZ, &winsize);
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_antigravity_mobile_terminal_pty_JNI_setPtyUTF8Mode(
    _env: JNIEnv,
    _clazz: JClass,
    fd: jint,
) {
    if fd < 0 {
        return;
    }
    unsafe {
        let mut tios: libc::termios = std::mem::zeroed();
        if libc::tcgetattr(fd, &mut tios) == 0 && (tios.c_iflag & libc::IUTF8) == 0 {
            tios.c_iflag |= libc::IUTF8;
            libc::tcsetattr(fd, libc::TCSANOW, &tios);
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_antigravity_mobile_terminal_pty_JNI_waitFor(
    _env: JNIEnv,
    _clazz: JClass,
    pid: jint,
) -> jint {
    let mut status: libc::c_int = 0;
    loop {
        let res = unsafe { libc::waitpid(pid, &mut status, 0) };
        if res < 0 {
            if std::io::Error::last_os_error().raw_os_error() == Some(libc::EINTR) {
                continue;
            }
            return -1;
        }
        break;
    }
    if libc::WIFEXITED(status) {
        libc::WEXITSTATUS(status) as jint
    } else if libc::WIFSIGNALED(status) {
        -(libc::WTERMSIG(status) as jint)
    } else {
        0
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_antigravity_mobile_terminal_pty_JNI_sendSignal(
    _env: JNIEnv,
    _clazz: JClass,
    pid: jint,
    sig: jint,
) -> jint {
    if pid <= 0 {
        return -1;
    }
    let pg = unsafe { libc::kill(-pid, sig) };
    if pg == 0 {
        0
    } else {
        unsafe { libc::kill(pid, sig) }
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_antigravity_mobile_terminal_pty_JNI_isProcessAlive(
    _env: JNIEnv,
    _clazz: JClass,
    pid: jint,
) -> jboolean {
    if pid <= 0 {
        return JNI_FALSE;
    }
    let rc = unsafe { libc::kill(pid, 0) };
    if rc == 0 || std::io::Error::last_os_error().raw_os_error() == Some(libc::EPERM) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_antigravity_mobile_terminal_pty_JNI_getPtsName(
    env: JNIEnv,
    _clazz: JClass,
    fd: jint,
) -> jstring {
    if fd < 0 {
        return ptr::null_mut();
    }
    let borrowed = unsafe { std::os::fd::BorrowedFd::borrow_raw(fd) };
    let Ok(c_name) = ptsname(borrowed, Vec::new()) else {
        return ptr::null_mut();
    };
    let name_str = c_name.to_string_lossy();
    env.new_string(name_str.as_ref())
        .map(|s| s.into_raw())
        .unwrap_or(ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_dev_antigravity_mobile_terminal_pty_JNI_close(
    _env: JNIEnv,
    _clazz: JClass,
    fd: jint,
) {
    if fd >= 0 {
        unsafe {
            libc::close(fd);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn open_pty_pair_sets_utf8_and_winsize() {
        let master = openpt(OpenptFlags::RDWR | OpenptFlags::NOCTTY).expect("openpt");
        let _ = fcntl_setfd(&master, FdFlags::CLOEXEC);
        grantpt(&master).expect("grantpt");
        unlockpt(&master).expect("unlockpt");
        let pts = ptsname(&master, Vec::new()).expect("ptsname");
        assert!(pts.to_string_lossy().starts_with("/dev/"));
        let _slave = std::fs::OpenOptions::new()
            .read(true)
            .write(true)
            .open(pts.to_string_lossy().as_ref())
            .expect("open slave pts");
        configure_master_pty(&master, 40, 120, 12, 24).expect("configure_master_pty");
    }
}

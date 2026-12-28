use std::env;
use std::fs::OpenOptions;
use std::io;
use std::net::UdpSocket;
use std::path::Path;
use std::process;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

use evdev::uinput::VirtualDevice;
use evdev::{AttributeSet, InputEvent, KeyCode, RelativeAxisCode};

const MAGIC: u16 = 0x434D;
const VERSION: u8 = 1;
const PACKET_SIZE: usize = 32;

const BTN_MASK_LMB: u8 = 1 << 0;
const BTN_MASK_RMB: u8 = 1 << 1;
const BTN_MASK_MMB: u8 = 1 << 2;

const UINPUT_PATH: &str = "/dev/uinput";

struct Config {
    bind: String,
    port: u16,
    dry_run: bool,
    verbose: bool,
    scale: f64,
    accel: f64,
}

struct Packet {
    buttons: u8,
    seq: u32,
    dx: f32,
    dy: f32,
    wheel: f32,
    confidence: f32,
    timestamp_ns: u64,
}

fn parse_args() -> Result<Config, String> {
    let mut cfg = Config {
        bind: "0.0.0.0".to_string(),
        port: 9000,
        dry_run: false,
        verbose: false,
        scale: 1.0,
        accel: 0.0,
    };

    let mut args = env::args().skip(1);
    while let Some(arg) = args.next() {
        match arg.as_str() {
            "--bind" => {
                cfg.bind = args
                    .next()
                    .ok_or_else(|| "Missing value for --bind".to_string())?;
            }
            "--port" => {
                let val = args
                    .next()
                    .ok_or_else(|| "Missing value for --port".to_string())?;
                cfg.port = val
                    .parse::<u16>()
                    .map_err(|_| format!("Invalid port: {val}"))?;
            }
            "--scale" => {
                let val = args
                    .next()
                    .ok_or_else(|| "Missing value for --scale".to_string())?;
                cfg.scale = val
                    .parse::<f64>()
                    .map_err(|_| format!("Invalid --scale value: {val}"))?;
                if !cfg.scale.is_finite() || cfg.scale < 0.0 {
                    return Err(format!("--scale must be a finite non-negative number: {val}"));
                }
            }
            "--accel" => {
                let val = args
                    .next()
                    .ok_or_else(|| "Missing value for --accel".to_string())?;
                cfg.accel = val
                    .parse::<f64>()
                    .map_err(|_| format!("Invalid --accel value: {val}"))?;
                if !cfg.accel.is_finite() || cfg.accel < 0.0 {
                    return Err(format!("--accel must be a finite non-negative number: {val}"));
                }
            }
            "--dry-run" => cfg.dry_run = true,
            "--verbose" => cfg.verbose = true,
            "-h" | "--help" => {
                println!(
                    "Usage: cam-mouse-host [--bind 0.0.0.0] [--port 9000] [--scale 1.0] [--accel 0.0] [--dry-run] [--verbose]\n\
                     \n\
                     Options:\n\
                       --bind ADDR     UDP bind address (default: 0.0.0.0)\n\
                       --port PORT     UDP port (default: 9000)\n\
                       --scale FLOAT   Extra host-side sensitivity multiplier (default: 1.0)\n\
                       --accel FLOAT   Velocity curve factor: mult = scale * (1 + accel * speed), capped at 6x (default: 0.0)\n\
                       --dry-run       Parse and log deltas without opening /dev/uinput\n\
                       --verbose       Print pkt/s, dropped seq, invalid count, and last confidence"
                );
                process::exit(0);
            }
            other => return Err(format!("Unknown argument: {other}")),
        }
    }
    Ok(cfg)
}

fn parse_packet(buf: &[u8]) -> Option<Packet> {
    if buf.len() != PACKET_SIZE {
        return None;
    }
    let magic = u16::from_le_bytes([buf[0], buf[1]]);
    let version = buf[2];
    if magic != MAGIC || version != VERSION {
        return None;
    }
    let buttons = buf[3];
    let seq = u32::from_le_bytes([buf[4], buf[5], buf[6], buf[7]]);
    let dx = f32::from_le_bytes([buf[8], buf[9], buf[10], buf[11]]);
    let dy = f32::from_le_bytes([buf[12], buf[13], buf[14], buf[15]]);
    let wheel = f32::from_le_bytes([buf[16], buf[17], buf[18], buf[19]]);
    let confidence = f32::from_le_bytes([buf[20], buf[21], buf[22], buf[23]]);
    let timestamp_ns = u64::from_le_bytes([
        buf[24], buf[25], buf[26], buf[27], buf[28], buf[29], buf[30], buf[31],
    ]);

    if !dx.is_finite() || !dy.is_finite() || !wheel.is_finite() || !confidence.is_finite() {
        return None;
    }

    Some(Packet {
        buttons,
        seq,
        dx,
        dy,
        wheel,
        confidence,
        timestamp_ns,
    })
}

fn print_uinput_fix(err: &io::Error) {
    if !Path::new(UINPUT_PATH).exists() {
        eprintln!(
            "error: {UINPUT_PATH} does not exist ({err}).\n\
             Fix (load uinput kernel module):\n  \
             sudo modprobe uinput"
        );
        return;
    }
    eprintln!(
        "error: cannot open {UINPUT_PATH} for read/write ({err}).\n\
         Fix (udev rule + input group, then log out/in or run `newgrp input`):\n  \
         echo 'KERNEL==\"uinput\", GROUP=\"input\", MODE=\"0660\", OPTIONS+=\"static_node=uinput\"' \
         | sudo tee /etc/udev/rules.d/99-uinput.rules \
         && sudo usermod -aG input \"$USER\" \
         && sudo udevadm control --reload-rules && sudo udevadm trigger\n\
         Quick temporary ACL fix (current boot only):\n  \
         sudo setfacl -m u:\"$USER\":rw {UINPUT_PATH}"
    );
}

fn create_virtual_mouse() -> Result<VirtualDevice, ()> {
    if let Err(err) = OpenOptions::new().read(true).write(true).open(UINPUT_PATH) {
        print_uinput_fix(&err);
        return Err(());
    }

    let mut rel = AttributeSet::<RelativeAxisCode>::new();
    rel.insert(RelativeAxisCode::REL_X);
    rel.insert(RelativeAxisCode::REL_Y);
    rel.insert(RelativeAxisCode::REL_WHEEL);

    let mut keys = AttributeSet::<KeyCode>::new();
    keys.insert(KeyCode::BTN_LEFT);
    keys.insert(KeyCode::BTN_RIGHT);
    keys.insert(KeyCode::BTN_MIDDLE);

    let builder = match VirtualDevice::builder() {
        Ok(b) => b,
        Err(err) => {
            print_uinput_fix(&err);
            return Err(());
        }
    };

    builder
        .name("cam-mouse-virtual-pointer")
        .with_relative_axes(&rel)
        .map_err(|e| eprintln!("error: with_relative_axes failed: {e}"))?
        .with_keys(&keys)
        .map_err(|e| eprintln!("error: with_keys failed: {e}"))?
        .build()
        .map_err(|e| {
            print_uinput_fix(&e);
        })
}

fn release_buttons(device: &mut VirtualDevice, mask: u8) {
    let mut events = Vec::with_capacity(3);
    if mask & BTN_MASK_LMB != 0 {
        events.push(InputEvent::new(evdev::EventType::KEY.0, KeyCode::BTN_LEFT.0, 0));
    }
    if mask & BTN_MASK_RMB != 0 {
        events.push(InputEvent::new(evdev::EventType::KEY.0, KeyCode::BTN_RIGHT.0, 0));
    }
    if mask & BTN_MASK_MMB != 0 {
        events.push(InputEvent::new(evdev::EventType::KEY.0, KeyCode::BTN_MIDDLE.0, 0));
    }
    if !events.is_empty() {
        let _ = device.emit(&events);
    }
}

fn main() {
    let cfg = match parse_args() {
        Ok(c) => c,
        Err(e) => {
            eprintln!("error: {e}");
            process::exit(2);
        }
    };

    let mut device: Option<VirtualDevice> = if cfg.dry_run {
        println!("Running in --dry-run mode (no /dev/uinput events will be emitted)");
        None
    } else {
        match create_virtual_mouse() {
            Ok(dev) => {
                println!("Created virtual mouse device: cam-mouse-virtual-pointer");
                Some(dev)
            }
            Err(()) => process::exit(1),
        }
    };

    let bind_addr = format!("{}:{}", cfg.bind, cfg.port);
    let socket = match UdpSocket::bind(&bind_addr) {
        Ok(s) => s,
        Err(e) => {
            eprintln!("error: failed to bind UDP {bind_addr}: {e}");
            process::exit(1);
        }
    };
    if let Err(e) = socket.set_read_timeout(Some(Duration::from_millis(250))) {
        eprintln!("error: failed to set socket timeout: {e}");
        process::exit(1);
    }
    println!(
        "Listening on UDP {bind_addr} (packet size={PACKET_SIZE} bytes, scale={:.2}, accel={:.3})",
        cfg.scale, cfg.accel
    );

    let running = Arc::new(AtomicBool::new(true));
    let r = Arc::clone(&running);
    if let Err(e) = ctrlc::set_handler(move || {
        r.store(false, Ordering::SeqCst);
    }) {
        eprintln!("warning: failed to install signal handler: {e}");
    }

    let mut buf = [0u8; 2048];
    let mut rem_x = 0.0_f64;
    let mut rem_y = 0.0_f64;
    let mut rem_wheel = 0.0_f64;

    let mut prev_buttons: u8 = 0;
    let mut last_seq: Option<u32> = None;
    let mut dropped: u64 = 0;
    let mut invalid: u64 = 0;
    let mut packets_window: u64 = 0;
    let mut last_conf: f32 = 0.0;
    let mut last_stats = Instant::now();

    let mut events = Vec::with_capacity(6);

    while running.load(Ordering::SeqCst) {
        match socket.recv_from(&mut buf) {
            Ok((len, addr)) => {
                let Some(pkt) = parse_packet(&buf[..len]) else {
                    invalid += 1;
                    if cfg.verbose {
                        println!("[drop] invalid packet len={len} from {addr}");
                    }
                    continue;
                };

                if let Some(prev) = last_seq {
                    let delta_seq = pkt.seq.wrapping_sub(prev);
                    if delta_seq > 1 && delta_seq <= 0x8000_0000 {
                        dropped += (delta_seq - 1) as u64;
                    }
                }
                last_seq = Some(pkt.seq);
                last_conf = pkt.confidence;
                packets_window += 1;

                let raw_dx = pkt.dx as f64;
                let raw_dy = pkt.dy as f64;
                let speed = raw_dx.hypot(raw_dy);
                let accel_mult = (1.0 + cfg.accel * speed).min(6.0);
                let gain = cfg.scale * accel_mult;

                rem_x += raw_dx * gain;
                rem_y += raw_dy * gain;
                rem_wheel += pkt.wheel as f64;

                let ix = rem_x.trunc() as i32;
                let iy = rem_y.trunc() as i32;
                let iw = rem_wheel.trunc() as i32;

                rem_x -= ix as f64;
                rem_y -= iy as f64;
                rem_wheel -= iw as f64;

                let btn_changed = pkt.buttons ^ prev_buttons;

                if cfg.dry_run {
                    if cfg.verbose || btn_changed != 0 || ix != 0 || iy != 0 || iw != 0 {
                        println!(
                            "seq={} btn=0x{:02x} raw=({:+.3},{:+.3}) int=({:+},{:+}) \
                             rem=({:+.3},{:+.3}) wheel={:+.3}({:+}) conf={:.3} ts={}",
                            pkt.seq,
                            pkt.buttons,
                            pkt.dx,
                            pkt.dy,
                            ix,
                            iy,
                            rem_x,
                            rem_y,
                            pkt.wheel,
                            iw,
                            pkt.confidence,
                            pkt.timestamp_ns
                        );
                    }
                } else if let Some(ref mut dev) = device {
                    events.clear();
                    if ix != 0 {
                        events.push(InputEvent::new(
                            evdev::EventType::RELATIVE.0,
                            RelativeAxisCode::REL_X.0,
                            ix,
                        ));
                    }
                    if iy != 0 {
                        events.push(InputEvent::new(
                            evdev::EventType::RELATIVE.0,
                            RelativeAxisCode::REL_Y.0,
                            iy,
                        ));
                    }
                    if iw != 0 {
                        events.push(InputEvent::new(
                            evdev::EventType::RELATIVE.0,
                            RelativeAxisCode::REL_WHEEL.0,
                            iw,
                        ));
                    }
                    if btn_changed & BTN_MASK_LMB != 0 {
                        let v = if pkt.buttons & BTN_MASK_LMB != 0 { 1 } else { 0 };
                        events.push(InputEvent::new(
                            evdev::EventType::KEY.0,
                            KeyCode::BTN_LEFT.0,
                            v,
                        ));
                    }
                    if btn_changed & BTN_MASK_RMB != 0 {
                        let v = if pkt.buttons & BTN_MASK_RMB != 0 { 1 } else { 0 };
                        events.push(InputEvent::new(
                            evdev::EventType::KEY.0,
                            KeyCode::BTN_RIGHT.0,
                            v,
                        ));
                    }
                    if btn_changed & BTN_MASK_MMB != 0 {
                        let v = if pkt.buttons & BTN_MASK_MMB != 0 { 1 } else { 0 };
                        events.push(InputEvent::new(
                            evdev::EventType::KEY.0,
                            KeyCode::BTN_MIDDLE.0,
                            v,
                        ));
                    }
                    if !events.is_empty() {
                        if let Err(e) = dev.emit(&events) {
                            eprintln!("warning: uinput emit failed: {e}");
                        }
                    }
                }

                prev_buttons = pkt.buttons;
            }
            Err(ref e)
                if e.kind() == io::ErrorKind::WouldBlock
                    || e.kind() == io::ErrorKind::TimedOut
                    || (e.kind() == io::ErrorKind::Interrupted
                        && !running.load(Ordering::SeqCst)) => {}
            Err(e) => {
                eprintln!("warning: UDP recv error: {e}");
            }
        }

        if cfg.verbose {
            let elapsed = last_stats.elapsed();
            if elapsed >= Duration::from_secs(1) {
                let pps = packets_window as f64 / elapsed.as_secs_f64();
                println!(
                    "[stats] {pps:6.1} pkt/s | dropped={dropped} | invalid={invalid} \
                     | last_conf={last_conf:.3} | rem=({rem_x:+.2},{rem_y:+.2})"
                );
                packets_window = 0;
                last_stats = Instant::now();
            }
        }
    }

    if let Some(ref mut dev) = device {
        if prev_buttons != 0 {
            release_buttons(dev, prev_buttons);
        }
    }
}

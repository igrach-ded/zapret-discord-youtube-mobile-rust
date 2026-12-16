//! zapret CLI: runs the anti-DPI engine standalone.
//!
//! Usage: zapret --port 1080 [--strategy general|alt|fake]

use std::process::exit;

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let mut port: u16 = 1080;
    let mut strategy = 0usize;

    let mut i = 1;
    while i < args.len() {
        match args[i].as_str() {
            "--port" => {
                i += 1;
                if i >= args.len() {
                    eprintln!("--port requires a value");
                    exit(2);
                }
                port = args[i].parse().unwrap_or(1080);
            }
            "--strategy" => {
                i += 1;
                if i >= args.len() {
                    eprintln!("--strategy requires general|alt|fake");
                    exit(2);
                }
                strategy = match args[i].to_lowercase().as_str() {
                    "general" | "g" | "0" => 0,
                    "alt" | "a" | "1" => 1,
                    "fake" | "f" | "2" => 2,
                    s => {
                        eprintln!("unknown strategy: {} (expected general|alt|fake)", s);
                        exit(2);
                    }
                };
            }
            "--help" | "-h" => {
                println!("zapret - anti-DPI SOCKS5 engine (Android port of zapret-discord-youtube)");
                println!("Usage: zapret [--port PORT] [--strategy general|alt|fake]");
                return;
            }
            unknown => {
                eprintln!("Unknown argument: {}", unknown);
                exit(2);
            }
        }
        i += 1;
    }

    let strat = zapret_core::strategy::Strategy::from_index(strategy);
    println!(
        "zapret: starting on 127.0.0.1:{} with strategy {}",
        port, strat.name
    );

    // The engine runs in background threads; keep the process alive.
    if zapret_core::engine::start(port, strategy, "") != 0 {
        eprintln!("zapret: failed to start on port {}", port);
        exit(1);
    }

    println!("zapret: listening (strategy {})", strat.name);
    // Keep alive until killed.
    loop {
        std::thread::sleep(std::time::Duration::from_secs(3600));
    }
}

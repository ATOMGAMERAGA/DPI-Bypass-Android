fn main() {
    let args: Vec<String> = std::env::args().collect();
    let engine = dpicore::args::parse(&args).and_then(|p| dpicore::engine::Engine::bind(p).map_err(|e| e.to_string()));
    if let Err(e) = engine.and_then(|e| e.run().map_err(|e| e.to_string())) {
        eprintln!("dpicore: {e}");
        std::process::exit(1);
    }
}

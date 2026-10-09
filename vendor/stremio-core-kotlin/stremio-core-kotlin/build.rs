fn main() {
    let manifest = std::path::PathBuf::from(std::env::var_os("CARGO_MANIFEST_DIR").unwrap());
    let root = manifest.join("../../..").canonicalize().unwrap();
    for input in ["scripts/android-clang.sh", "scripts/android-env.sh"] {
        println!("cargo:rerun-if-changed={}", root.join(input).display());
    }
}

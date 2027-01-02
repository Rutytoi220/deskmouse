#!/usr/bin/env bash
set -euo pipefail

REPO_URL="https://github.com/Rutytoi220/deskmouse"
BIN_DIR="${HOME}/.local/bin"

echo "Installing deskmouse Linux receiver from ${REPO_URL}..."
mkdir -p "${BIN_DIR}"

if ! command -v cargo >/dev/null 2>&1; then
    echo "Error: Rust/Cargo is required to build the deskmouse receiver." >&2
    exit 1
fi

TMP_DIR="$(mktemp -d)"
trap 'rm -rf "${TMP_DIR}"' EXIT

git clone --depth 1 "${REPO_URL}.git" "${TMP_DIR}/src"
(
    cd "${TMP_DIR}/src/host-rs"
    cargo build --release
    BIN_PATH=$(find target/release -maxdepth 1 -type f -executable | head -n 1)
    if [[ -z "${BIN_PATH}" ]]; then
        echo "Error: built binary not found in target/release" >&2
        exit 1
    fi
    install -m 755 "${BIN_PATH}" "${BIN_DIR}/$(basename "${BIN_PATH}")"
    echo "Installed ${BIN_DIR}/$(basename "${BIN_PATH}")."
)

echo ""
echo "Done! Build/install the Android app separately from android/."

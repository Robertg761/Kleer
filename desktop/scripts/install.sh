#!/usr/bin/env bash
# Builds the self-contained Kleer desktop app and installs it for the current user:
#   ~/.local/opt/kleer/                      the app (bundled Java runtime, Stremio core, libtorrent)
#   ~/.local/bin/kleer                       launcher; accepts a stremio:// addon link, magnet: link or .torrent path
#   ~/.local/share/applications/kleer.desktop and the hicolor icon
# Runtime requirement from the system: libmpv (Arch: mpv).
#   --no-build   install the last build as is
# In a release archive (kleer-linux-x86_64.tar.gz) this script sits next to the built Kleer/ and installs that.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
if [ -x "$here/Kleer/bin/Kleer" ]; then
  built="$here/Kleer"; png="$here/kleer.png"; svg="$here/kleer.svg"
else
  desktop="$(cd "$here/.." && pwd)"
  if [ "${1:-}" != "--no-build" ]; then
    source "$desktop/../scripts/android-env.sh"
    "$desktop/../gradlew" -p "$desktop" createDistributable --console=plain -q
  fi
  built="$desktop/build/compose/binaries/main/app/Kleer"; png="$desktop/packaging/kleer.png"; svg="$desktop/src/main/resources/kleer.svg"
fi
[ -x "$built/bin/Kleer" ] || { echo "No build at $built" >&2; exit 1; }
ldconfig -p | grep 'libmpv\.so' >/dev/null || echo "Warning: libmpv was not found; install mpv for playback." >&2

target="$HOME/.local/opt/kleer"
staging="$target.new"
rm -rf "$staging"; mkdir -p "$(dirname "$target")"
cp -a "$built" "$staging"
rm -rf "$target.old"; [ -d "$target" ] && mv "$target" "$target.old"
mv "$staging" "$target"; rm -rf "$target.old"

mkdir -p "$HOME/.local/bin" "$HOME/.local/share/applications" "$HOME/.local/share/icons/hicolor/512x512/apps" \
  "$HOME/.local/share/icons/hicolor/scalable/apps"
cat > "$HOME/.local/bin/kleer" <<'LAUNCHER'
#!/usr/bin/env bash
exec "$HOME/.local/opt/kleer/bin/Kleer" "$@"
LAUNCHER
chmod +x "$HOME/.local/bin/kleer"
install -m 0644 "$png" "$HOME/.local/share/icons/hicolor/512x512/apps/kleer.png"
install -m 0644 "$svg" "$HOME/.local/share/icons/hicolor/scalable/apps/kleer.svg"
cat > "$HOME/.local/share/applications/kleer.desktop" <<DESKTOP
[Desktop Entry]
Type=Application
Name=Kleer
GenericName=Media Player
Comment=Stream movies and series through Stremio addons
Exec=$HOME/.local/bin/kleer %u
Icon=kleer
Terminal=false
Categories=AudioVideo;Video;Player;
StartupWMClass=kleer
MimeType=x-scheme-handler/stremio;
DESKTOP
command -v update-desktop-database >/dev/null && update-desktop-database -q "$HOME/.local/share/applications" || true
command -v gtk-update-icon-cache >/dev/null && gtk-update-icon-cache -q -t "$HOME/.local/share/icons/hicolor" 2>/dev/null || true
echo "Installed Kleer in $target; run 'kleer' or open it from the app launcher."

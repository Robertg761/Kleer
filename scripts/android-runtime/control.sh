#!/usr/bin/env bash
# Disposable unprivileged KVM guest. All administrator operations are guest-only.
set -euo pipefail
ROOT=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)
RUNTIME="$ROOT/.toolchains/android-runtime"
export LD_LIBRARY_PATH="$RUNTIME/host/usr/lib:$ROOT/.toolchains/host/usr/lib${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
ssh_options=(-F /dev/null -o IdentityAgent=none -o ForwardAgent=no -i "$RUNTIME/state/id_ed25519" -p 22222 -o IdentitiesOnly=yes -o UserKnownHostsFile="$RUNTIME/state/known_hosts" -o StrictHostKeyChecking=accept-new -o ConnectTimeout=5)
case "${1:-status}" in
 start)
  if [[ -f "$RUNTIME/state/vm.pid" ]] && kill -0 "$(cat "$RUNTIME/state/vm.pid")" 2>/dev/null; then echo 'VM already running'; exit 0; fi
  exec "$RUNTIME/host/usr/bin/qemu-system-aarch64" \
   -name kleer-android-runtime -machine virt,accel=kvm,gic-version=host -cpu host -smp 2 -m 1536 \
   -nodefaults -display none -monitor none -serial "file:$RUNTIME/state/serial.log" \
   -bios "$RUNTIME/host/usr/share/qemu-efi-aarch64/QEMU_EFI.fd" \
   -drive "if=none,file=$RUNTIME/state/ubuntu.qcow2,format=qcow2,id=os" -device virtio-blk-pci,drive=os \
   -drive "if=none,file=$RUNTIME/state/seed.iso,format=raw,readonly=on,id=seed" -device virtio-blk-pci,drive=seed \
   -netdev user,id=net0,hostfwd=tcp:127.0.0.1:22222-:22,hostfwd=tcp:127.0.0.1:15555-:5555 \
   -device virtio-net-pci,netdev=net0 -device virtio-rng-pci \
   -pidfile "$RUNTIME/state/vm.pid" -daemonize
  ;;
 ssh) shift; exec ssh "${ssh_options[@]}" ubuntu@127.0.0.1 "$@" ;;
 stop) ssh "${ssh_options[@]}" ubuntu@127.0.0.1 sudo poweroff ;;
 status)
  if [[ -f "$RUNTIME/state/vm.pid" ]]; then ps -p "$(cat "$RUNTIME/state/vm.pid")" -o pid,user,rss,args; else echo 'VM stopped'; fi
  ;;
 *) echo 'Usage: control.sh start|ssh [command...]|stop|status' >&2; exit 2 ;;
esac

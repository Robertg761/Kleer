#!/usr/bin/env bash
# Run ONLY inside this disposable VM. Never execute this on the host.
set -euo pipefail
[[ $(hostname) == kleer-runtime ]] || { echo 'Refusing: expected disposable kleer-runtime guest' >&2; exit 1; }
[[ $(systemd-detect-virt) == qemu || $(systemd-detect-virt) == kvm ]] || { echo 'Refusing: expected QEMU/KVM guest' >&2; exit 1; }
[[ $(id -u) == 0 ]] || { echo 'Guest administrator required' >&2; exit 1; }
printf '%s\n' binder_linux > /etc/modules-load.d/kleer-redroid.conf
printf '%s\n' 'options binder_linux devices=binder,hwbinder,vndbinder' > /etc/modprobe.d/kleer-redroid.conf
modprobe binder_linux devices=binder,hwbinder,vndbinder
IMAGE=redroid/redroid@sha256:46478a567194aed24cd0877d4434a9e58b534d4aad30931eb21999a52f2ce131
docker pull "$IMAGE"
if docker container inspect kleer-redroid >/dev/null 2>&1; then
  docker start kleer-redroid
  exit 0
fi
docker run -d --name kleer-redroid --privileged --restart unless-stopped \
  -p 5555:5555 "$IMAGE" \
  androidboot.use_memfd=true androidboot.redroid_gpu_mode=guest \
  androidboot.redroid_width=960 androidboot.redroid_height=540 androidboot.redroid_dpi=160 \
  androidboot.redroid_fps=15

# Disposable local Android runtime

This optional ARM64-host runtime runs Redroid 14/API 34 inside an unprivileged QEMU/KVM Ubuntu VM. All guest state, downloads, SSH keys, and logs stay under ignored `.toolchains/android-runtime/`. It needs the existing workspace Android toolchain and readable/writable `/dev/kvm`. It does not install host packages or use host Docker/root. Host networking uses QEMU user networking with SSH/ADB forwarded only to loopback.

The tested configuration is 1536 MiB RAM, 2 vCPUs, 16 GiB sparse guest disk, and software rendering at 960×540. Check host memory before starting; parallel builds compete for RAM. This runtime is useful for Android instrumentation but does not validate Google TV hardware, GMS, hardware codecs/GPU, or HDR.

Prepare and start (preparation refuses while the VM is running):

```sh
python3 scripts/android-runtime/prepare.py
free -m
scripts/android-runtime/control.sh start
scripts/android-runtime/control.sh status
scripts/android-runtime/control.sh ssh 'cloud-init status --wait'
```

The first SSH attempt may fail until boot/cloud-init completes. Inspect `.toolchains/android-runtime/state/serial.log` if needed. Preparation verifies pinned SHA256 host/VM downloads. Older pinned archives may disappear from mirrors; preparation fails explicitly rather than choosing another version. The guest APT step below resolves packages from mutable Ubuntu repositories and is not pinned, so the complete guest is **not bit-reproducible**. Future provisioning can install different Docker/module dependencies even with the same VM and Redroid images.

Provision packages **inside the guest** and start its pinned Redroid container:

```sh
scripts/android-runtime/control.sh ssh \
  'sudo apt-get update && sudo env DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends docker.io linux-modules-extra-$(uname -r)'
scripts/android-runtime/control.sh ssh 'sudo bash -s' \
  < scripts/android-runtime/guest-redroid.sh
source scripts/android-env.sh
adb connect 127.0.0.1:15555
adb -s 127.0.0.1:15555 shell getprop sys.boot_completed
```

Observed Ubuntu 24.04 ARM64 guest versions on 2026-10-09:

| Component | Observed version |
| --- | --- |
| Running kernel | `6.8.0-142-generic` |
| `linux-modules-extra-6.8.0-142-generic` | `6.8.0-142.142` |
| `docker.io` | `29.1.3-0ubuntu3~24.04.2` |
| `containerd` | `2.2.1-0ubuntu1~24.04.3` |
| `runc` | `1.3.4-0ubuntu1~24.04.1` |

These are recorded observations, not constraints on the APT command. The [runtime report](../../.superpowers/sdd/2026-10-09-kleer-foundation/android-runtime-report.md) records image pins and boot evidence; the package installation log is `.toolchains/android-runtime/state/guest-provision.log`. The collected preparation script has not yet been replayed end to end. Core JNI/Keystore instrumentation subsequently passed; [foundation validation](../../docs/validation/foundation.md) keeps that scoped result separate from pending app/player/TV acceptance.

Wait for `sys.boot_completed` to print `1`, then set `ANDROID_SERIAL=127.0.0.1:15555` for connected tests. The image is pinned to the official ARM64 platform manifest, uses `memfd`, and software graphics. The `--privileged` container exists only in the disposable guest; the guest script refuses the host by hostname and virtualization checks. No host directory or device is passed into the guest.

Stop gracefully with `scripts/android-runtime/control.sh stop`. Redroid restarts on subsequent VM boots. If SSH cannot respond, inspect `control.sh status`, verify the PID belongs to this runtime's QEMU, and send that process `SIGTERM`. Delete `.toolchains/android-runtime/` only after its VM has exited. This destroys the disposable Android/Ubuntu data and key; do not remove the main `.toolchains/` directory.

# Virtualizaiton

Spring Boot API for defining and starting QEMU/KVM virtual machines through libvirt.

## Prerequisites

- Linux host with KVM, QEMU, and libvirt installed and running.
- On macOS, Homebrew QEMU/libvirt and the built-in `hdiutil` are used.
- The process running this API must be allowed to connect to the configured libvirt URI and access the requested disk image.
- A bootable qcow2 image, for example `/var/lib/libvirt/images/ubuntu.qcow2`.
- SSH-key provisioning requires the API to run on the local QEMU host (`qemu:///`) and requires `hdiutil` on macOS.

This service controls the host hypervisor. Bind it only to a trusted network and protect it with authentication before any non-local deployment.

## Run

```bash
mvn spring-boot:run
```

The macOS default is `qemu:///session`, which connects to Homebrew libvirt without root privileges. Set `LIBVIRT_URI` to use a remote host or another libvirt URI. The default disk image is `/Users/charles/Downloads/ubuntu-arm64.qcow2`; override it with `LIBVIRT_DEFAULT_DISK_IMAGE_PATH`. The default domain uses HVF acceleration with host CPU passthrough, `aarch64`, the `virt` machine type, and UEFI firmware. On Linux, set `LIBVIRT_DOMAIN_TYPE=qemu`; override `LIBVIRT_ARCHITECTURE` and `LIBVIRT_MACHINE` for a remote host. Homebrew's native library path defaults to `/opt/homebrew/lib`; override it with `LIBVIRT_NATIVE_LIBRARY_PATH` when libvirt is installed elsewhere.

## Start A VM

```bash
curl -X POST http://localhost:8092/api/vms \
  -H 'Content-Type: application/json' \
  -d '{
    "name": "demo-vm",
    "memoryMiB": 2048,
    "vcpus": 2,
    "sshPublicKey": "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAA... charles@mac",
    "sshHostPort": 2222
  }'
```

The endpoint defines a persistent QEMU domain with a virtio qcow2 disk, then calls libvirt to start it. It returns `201 Created` after QEMU has been started. Omit `networkName` on macOS to use QEMU user-mode networking; the `default` libvirt network is not available through `qemu:///session`.

Request fields:

| Field | Required | Description |
|---|---|---|
| `name` | Yes | Libvirt domain name and cloud-init instance ID |
| `memoryMiB` | Yes | Guest memory in MiB |
| `vcpus` | Yes | Number of virtual CPUs |
| `diskImagePath` | No | Overrides the configured default qcow2 image |
| `networkName` | No | Uses a libvirt network instead of QEMU user networking |
| `sshPublicKey` | No | Full SSH public key line for cloud-init provisioning |
| `sshHostPort` | No | Host port forwarded to guest SSH; defaults to `2222` |

## Cloud-init, SSH, and the CD-ROM

When `sshPublicKey` is supplied, the service creates a NoCloud `cidata` ISO and attaches it to the VM as a read-only SATA CD-ROM (`sda`). The ISO is generated on the host at:

```text
~/.local/share/virtualizaiton/cloud-init/<vm-name>.iso
```

The ISO contains cloud-init `user-data` and `meta-data`:

- `meta-data` sets `instance-id` and `local-hostname` to the VM name.
- `user-data` installs the supplied SSH public key.
- `user-data` writes `/opt/bootstrap/init.sh` and runs it with `runcmd`.

The VM uses QEMU user networking and forwards:

```text
127.0.0.1:<sshHostPort> -> guest:22
```

The default host port is `2222`.

Connect with:

```bash
ssh -i ~/.ssh/id_ed25519 -p 2222 ubuntu@127.0.0.1
```

Use the full contents of `~/.ssh/id_ed25519.pub` as `sshPublicKey`; placeholders such as `AAAA...` will not authenticate.

## Verify cloud-init and the bootstrap script

After the guest boots:

```bash
ssh -i ~/.ssh/id_ed25519 -p 2222 ubuntu@127.0.0.1 \
  'cloud-init status --long; cat /var/lib/vm-bootstrap-demo.txt'
```

Expected bootstrap marker:

```text
cloud-init init.sh completed
```

Useful guest-side checks:

```bash
hostnamectl
cloud-init query instance-id
sudo cloud-init query userdata
sudo tail -n 100 /var/log/cloud-init-output.log
```

Cloud-init runs `runcmd` once per instance ID. Reusing the same VM name with the same base image may skip provisioning. Use a unique VM name or a fresh disk image for each new instance.

## CD-ROM cleanup

The generated ISO is removed by the delete endpoint. The ISO is not part of the qcow2 disk and is not needed after first boot.

## Shut Down A VM

```bash
curl -X POST http://localhost:8092/api/vms/demo-vm/shutdown
```

The endpoint requests a graceful ACPI shutdown and returns `202 Accepted`. The guest OS must respond to the shutdown request; use `virsh -c qemu:///session domstate demo-vm` to confirm it has stopped.

## Remove A VM

After the VM stops, remove its persistent domain definition, UEFI NVRAM, managed save, snapshot/checkpoint metadata, TPM state, and generated cloud-init ISO:

```bash
curl -X DELETE http://localhost:8092/api/vms/demo-vm
```

The VM disk is not deleted.

Use `virsh list --all` and `virsh console demo-vm` on the host to inspect the resulting domain.

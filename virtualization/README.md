# Virtualization

Spring Boot API for defining and starting QEMU/KVM virtual machines through libvirt.

## Prerequisites

- Linux host with KVM, QEMU, and libvirt installed and running.
- On macOS, Homebrew QEMU/libvirt and the built-in `hdiutil` are used.
- The process running this API must be allowed to connect to the configured libvirt URI and access the requested disk image.
- A bootable qcow2 image, for example `/var/lib/libvirt/images/ubuntu.qcow2`.
- SSH-key provisioning requires the API to run on the local QEMU host (`qemu:///`) and requires `hdiutil` on macOS.

This service controls the host hypervisor. Bind it only to a trusted network and protect it with authentication before any non-local deployment
## Run

```bash
mvn spring-boot:run
```

The macOS default is `qemu:///session`, which connects to Homebrew libvirt without root privileges. Set `LIBVIRT_URI` to use a remote host or another libvirt URI. The default disk image is `/Users/charles/Downloads/ubuntu-arm64.qcow2`; override it with `LIBVIRT_DEFAULT_DISK_IMAGE_PATH`. This image is treated as the read-only golden base. Each VM gets a writable overlay under `/Users/charles/.local/share/virtualization/vms`; override that with `LIBVIRT_OVERLAY_DIRECTORY`. The service creates and uses a libvirt directory storage pool named `virtualization-vms`; override the name with `LIBVIRT_STORAGE_POOL`. The default domain uses HVF acceleration with host CPU passthrough, `aarch64`, the `virt` machine type, and UEFI firmware. On Linux, set `LIBVIRT_DOMAIN_TYPE=qemu`; override `LIBVIRT_ARCHITECTURE` and `LIBVIRT_MACHINE` for a remote host. Homebrew's native library path defaults to `/opt/homebrew/lib`; override it with `LIBVIRT_NATIVE_LIBRARY_PATH` when libvirt is installed elsewhere.

## Ubuntu cloud image and cloud-init

An Ubuntu cloud image is a prebuilt, bootable Ubuntu disk image for clouds and virtual machines. It does not run an interactive installer. On first boot, cloud-init configures the instance: default `ubuntu` user, SSH keys, hostname, networking, root filesystem growth, and provisioning commands.

Cloud images are headless by default: they do not include a GUI, desktop environment, display manager, or graphical session. Access is through SSH, the serial console, and cloud-init. A desktop environment can be installed manually, but that is not the default image contract.

Cloud-init is the upstream first-boot initialization agent used by cloud images. It reads configuration from a datasource and applies it. This project uses the **NoCloud** datasource, delivered as a CD-ROM with:

- Volume label: `cidata`
- `user-data`: SSH key, bootstrap script, and `runcmd`
- `meta-data`: `instance-id` and hostname

This `cidata` contract is defined by cloud-init, not Ubuntu. Ubuntu cloud images include cloud-init and consume it automatically. A non-cloud image without cloud-init will still boot with the CD-ROM attached, but will ignore its contents.

Cloud-init applies provisioning once per `instance-id`. Reusing the same VM name with the same base image may skip provisioning.

Verify inside the guest:

```bash
cloud-init --version
dpkg -l cloud-init
cloud-init status --long
sudo cloud-init query --all
lsblk
sudo blkid | grep cidata
```

An Ubuntu Server ISO is an installer, while an Ubuntu cloud image is already installed and ready to boot. Both can use cloud-init, but only the cloud image is intended to be started directly.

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

The endpoint creates a writable qcow2 overlay from the configured golden image, defines a persistent QEMU domain with that overlay as its virtio disk, then starts it. It returns `201 Created` after QEMU has been started. Omit `networkName` on macOS to use QEMU user-mode networking; the `default` libvirt network is not available through `qemu:///session`.

Request fields:

| Field | Required | Description |
|---|---|---|
| `name` | Yes | Libvirt domain name and cloud-init instance ID |
| `memoryMiB` | Yes | Guest memory in MiB |
| `vcpus` | Yes | Number of virtual CPUs |
| `diskImagePath` | No | Overrides the configured golden base qcow2 image |
| `networkName` | No | Uses a libvirt network instead of QEMU user networking |
| `sshPublicKey` | No | Full SSH public key line for cloud-init provisioning |
| `sshHostPort` | No | Host port forwarded to guest SSH; defaults to `2222` |

## Disk layout: golden image plus overlay

The configured qcow2 image is used as a read-only golden base. For each new VM, the service creates a writable overlay through the libvirt storage API by defining a volume with a `<backingStore>`:

```xml
<volume>
  <name>&lt;vm-name&gt;.qcow2</name>
  <capacity unit="bytes">&lt;golden-image-virtual-size&gt;</capacity>
  <target><format type="qcow2"/></target>
  <backingStore>
    <path>/Users/charles/Downloads/ubuntu-arm64.qcow2</path>
    <format type="qcow2"/>
  </backingStore>
</volume>
```

The service ensures the directory storage pool exists and is started, then calls `storageVolCreateXML`. The golden image remains unmodified because the overlay is its backing store.

The overlay directory defaults to `/Users/charles/.local/share/virtualization/vms` and can be changed with `LIBVIRT_OVERLAY_DIRECTORY`. The pool name defaults to `virtualization-vms` and can be changed with `LIBVIRT_STORAGE_POOL`. Deleting a VM removes its overlay through the storage pool; the golden base image is retained.

Use a pristine image as the golden base. An image that has already booted contains cloud-init state and instance-specific changes. Do not edit or replace the golden image while overlays still reference it.

## Cloud-init, SSH, and the CD-ROM

When `sshPublicKey` is supplied, the service creates a NoCloud `cidata` ISO and attaches it to the VM as a read-only SATA CD-ROM (`sda`). The ISO is generated on the host at:

```text
~/.local/share/virtualization/cloud-init/<vm-name>.iso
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

After the VM stops, remove its persistent domain definition, UEFI NVRAM, managed save, snapshot/checkpoint metadata, TPM state, writable overlay, and generated cloud-init ISO:

```bash
curl -X DELETE http://localhost:8092/api/vms/demo-vm
```

The read-only golden base image is not deleted.

Use `virsh list --all` and `virsh console demo-vm` on the host to inspect the resulting domain.

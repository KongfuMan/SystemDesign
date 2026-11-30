package com.webapps.virtualization;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class VmServiceTest {
    @Test
    void buildsQemuDomainXml() {
        String xml = VmService.domainXml(new StartVmRequest("demo-vm", 2048, 2, null, "default", null, null),
                "/Users/charles/Downloads/ubuntu-arm64.qcow2", "aarch64", "virt", "qemu", null, null);

        assertThat(xml).contains("<name>demo-vm</name>", "<memory unit='MiB'>2048</memory>",
                "<domain type='qemu' xmlns:qemu='http://libvirt.org/schemas/domain/qemu/1.0'>", "arch='aarch64' machine='virt'", "<source file='/Users/charles/Downloads/ubuntu-arm64.qcow2'/>",
                "<source network='default'/>");
    }

    @Test
    void usesUserModeNetworkingWhenNoNetworkIsRequested() {
        String xml = VmService.domainXml(new StartVmRequest("demo-vm", 2048, 2, null, null, null, null),
                "/Users/charles/Downloads/ubuntu-arm64.qcow2", "aarch64", "virt", "qemu", null, null);

        assertThat(xml).contains("<interface type='user'>", "<model type='virtio'/>");
    }

    @Test
    void attachesCloudInitAndForwardsSsh() {
        StartVmRequest request = new StartVmRequest("demo-vm", 2048, 2, null, null, "ssh-ed25519 key", 2222);

        String xml = VmService.domainXml(request, "/Users/charles/Downloads/ubuntu-arm64.qcow2", "aarch64", "virt",
                "qemu", "/Users/charles/.local/share/virtualization/cloud-init/demo-vm.iso", 2222);

        assertThat(xml).contains("device='cdrom'", "<source file='/Users/charles/.local/share/virtualization/cloud-init/demo-vm.iso'/>",
                "<qemu:commandline>", "user,id=sshnet,hostfwd=tcp:127.0.0.1:2222-:22",
                "virtio-net-pci,netdev=sshnet,bus=pcie.0,addr=0x1e");
    }

    @Test
    void usesWritableOverlayInsteadOfBaseImage() {
        StartVmRequest request = new StartVmRequest("demo-vm", 2048, 2,
                "/Users/charles/Downloads/ubuntu-arm64.qcow2", null, null, null);

        String xml = VmService.domainXml(request, "/Users/charles/.local/share/virtualization/vms/demo-vm.qcow2",
                "aarch64", "virt", "qemu", null, null);

        assertThat(xml).contains("<source file='/Users/charles/.local/share/virtualization/vms/demo-vm.qcow2'/>")
                .doesNotContain("<source file='/Users/charles/Downloads/ubuntu-arm64.qcow2'/>");
    }

    @Test
    void usesHostCpuWithHvfAcceleration() {
        String xml = VmService.domainXml(new StartVmRequest("demo-vm", 2048, 2, null, null, null, null),
                "/Users/charles/Downloads/ubuntu-arm64.qcow2", "aarch64", "virt", "hvf", null, null);

        assertThat(xml).contains("<domain type='hvf'", "<cpu mode='host-passthrough' check='none'/>");
    }

    @Test
    void readsQcow2VirtualSizeFromHeader() throws Exception {
        byte[] header = new byte[32];
        ByteBuffer buffer = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN);
        buffer.putInt(0, 0x514649fb);
        buffer.putInt(4, 3);
        buffer.putLong(24, 8L * 1024 * 1024 * 1024);
        Path image = Files.createTempFile("qcow2-", ".qcow2");

        try {
            Files.write(image, header);
            assertThat(VmService.qcow2VirtualSize(image)).isEqualTo(8L * 1024 * 1024 * 1024);
        } finally {
            Files.deleteIfExists(image);
        }
    }

    @Test
    void provisionsSshAndRunsBootstrapScript() {
        String userData = VmService.cloudInitUserData("ssh-ed25519 key");

        assertThat(userData).contains("ssh-ed25519 key", "path: /opt/bootstrap/init.sh",
                "runcmd:", "/opt/bootstrap/init.sh", "/var/lib/vm-bootstrap-demo.txt");
    }

}

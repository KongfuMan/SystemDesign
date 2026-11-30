package com.webapps.virtualization;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.libvirt.Connect;
import org.libvirt.Domain;
import org.libvirt.LibvirtException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class VmService {
    private static final int UNDEFINE_MANAGED_SAVE = 1;
    private static final int UNDEFINE_SNAPSHOTS_METADATA = 1 << 1;
    private static final int UNDEFINE_NVRAM = 1 << 2;
    private static final int UNDEFINE_CHECKPOINTS_METADATA = 1 << 4;
    private static final int UNDEFINE_TPM = 1 << 5;
    private static final int UNDEFINE_ALL = UNDEFINE_MANAGED_SAVE | UNDEFINE_SNAPSHOTS_METADATA | UNDEFINE_NVRAM
            | UNDEFINE_CHECKPOINTS_METADATA | UNDEFINE_TPM;
    private final String libvirtUri;
    private final String defaultDiskImagePath;
    private final String architecture;
    private final String machine;
    private final String domainType;
    private final String nativeLibraryPath;
    private final Path cloudInitDirectory;

    public VmService(@Value("${libvirt.uri:qemu:///session}") String libvirtUri,
                     @Value("${libvirt.default-disk-image-path:/Users/charles/Downloads/ubuntu-arm64.qcow2}") String defaultDiskImagePath,
                     @Value("${libvirt.architecture:aarch64}") String architecture,
                     @Value("${libvirt.machine:virt}") String machine,
                     @Value("${libvirt.domain-type:hvf}") String domainType,
                     @Value("${libvirt.native-library-path:/opt/homebrew/lib}") String nativeLibraryPath,
                     @Value("${libvirt.cloud-init-directory:/Users/charles/.local/share/virtualizaiton/cloud-init}") Path cloudInitDirectory) {
        this.libvirtUri = libvirtUri;
        this.defaultDiskImagePath = defaultDiskImagePath;
        this.architecture = architecture;
        this.machine = machine;
        this.domainType = domainType;
        this.nativeLibraryPath = nativeLibraryPath;
        this.cloudInitDirectory = cloudInitDirectory;
    }

    public VmResponse defineAndStart(StartVmRequest request) {
        Connect connection = null;
        try {
            String cloudInitIso = createCloudInitIso(request);
            Integer sshHostPort = sshHostPort(request);
            configureNativeLibraryPath();

            // Open a writable connection to the configured QEMU/libvirt daemon.
            connection = new Connect(libvirtUri, false);

            // Persist the generated domain definition before asking libvirt to boot it.
            Domain domain = connection.domainDefineXML(
                    domainXml(request, defaultDiskImagePath, architecture, machine, domainType, cloudInitIso, sshHostPort));
            domain.create();
            return new VmResponse(request.name(), "running", libvirtUri, sshHostPort);
        } catch (LibvirtException exception) {
            // A libvirt or QEMU failure is outside the HTTP service and is reported as an upstream error.
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "libvirt could not define or start the virtual machine: " + exception.getMessage(), exception);
        } finally {
            if (connection != null) {
                try {
                    // Domain definitions persist independently of this short-lived client connection.
                    connection.close();
                } catch (LibvirtException ignored) {
                    // The request has already completed; closing a libvirt connection is best effort.
                }
            }
        }
    }

    public VmResponse shutdown(String name) {
        Connect connection = null;
        try {
            validName(name);
            configureNativeLibraryPath();
            connection = new Connect(libvirtUri, false);
            Domain domain = connection.domainLookupByName(name);
            domain.shutdown();
            return new VmResponse(name, "shutdown-requested", libvirtUri, null);
        } catch (LibvirtException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "libvirt could not shut down the virtual machine: " + exception.getMessage(), exception);
        } finally {
            if (connection != null) {
                try {
                    connection.close();
                } catch (LibvirtException ignored) {
                    // The shutdown request is already submitted; closing a libvirt connection is best effort.
                }
            }
        }
    }

    public void remove(String name) {
        Connect connection = null;
        try {
            validName(name);
            configureNativeLibraryPath();
            connection = new Connect(libvirtUri, false);
            Domain domain = connection.domainLookupByName(name);
            if (domain.isActive() == 1) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "shut down the virtual machine before removing it");
            }
            domain.undefine(UNDEFINE_ALL);
            Files.deleteIfExists(cloudInitIso(name));
        } catch (LibvirtException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "libvirt could not remove the virtual machine: " + exception.getMessage(), exception);
        } catch (IOException exception) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "could not remove the cloud-init ISO", exception);
        } finally {
            if (connection != null) {
                try {
                    connection.close();
                } catch (LibvirtException ignored) {
                    // The domain is already removed; closing a libvirt connection is best effort.
                }
            }
        }
    }

    static String domainXml(StartVmRequest request) {
        return domainXml(request, request.diskImagePath(), "aarch64", "virt", "qemu", null, null);
    }

    static String domainXml(StartVmRequest request, String defaultDiskImagePath, String architecture, String machine,
                            String domainType, String cloudInitIso, Integer sshHostPort) {
        String diskImagePath = request.diskImagePath() == null || request.diskImagePath().isBlank()
                ? defaultDiskImagePath
                : request.diskImagePath();
        boolean useUserNetworking = request.networkName() == null || request.networkName().isBlank();
        String networkInterface = useUserNetworking && sshHostPort == null
                ? """
                  <interface type='user'>
                    <model type='virtio'/>
                  </interface>
                """
                : useUserNetworking ? "" : "<interface type='network'><source network='%s'/><model type='virtio'/></interface>"
                        .formatted(xml(request.networkName()));
        String sshPortForward = sshHostPort == null || !useUserNetworking ? "" : """
                <qemu:commandline>
                  <qemu:arg value='-netdev'/>
                  <qemu:arg value='user,id=sshnet,hostfwd=tcp:127.0.0.1:%d-:22'/>
                  <qemu:arg value='-device'/>
                  <qemu:arg value='virtio-net-pci,netdev=sshnet,bus=pcie.0,addr=0x1e'/>
                </qemu:commandline>
                """.formatted(sshHostPort);
        String cloudInitDisk = cloudInitIso == null ? "" : """
                    <disk type='file' device='cdrom'>
                      <driver name='qemu' type='raw'/>
                      <source file='%s'/>
                      <target dev='sda' bus='sata'/>
                      <readonly/>
                    </disk>
                """.formatted(xml(cloudInitIso));
        String cpu = "hvf".equalsIgnoreCase(domainType) ? "<cpu mode='host-passthrough' check='none'/>" : "";
        return """
                <domain type='%s' xmlns:qemu='http://libvirt.org/schemas/domain/qemu/1.0'>
                  <name>%s</name>
                  <memory unit='MiB'>%d</memory>
                  <currentMemory unit='MiB'>%d</currentMemory>
                  <vcpu placement='static'>%d</vcpu>
                  <os firmware='efi'><type arch='%s' machine='%s'>hvm</type></os>
                  <features><acpi/></features>
                  %s
                  <devices>
                    <disk type='file' device='disk'>
                      <driver name='qemu' type='qcow2'/>
                      <source file='%s'/>
                      <target dev='vda' bus='virtio'/>
                    </disk>
                %s
                    %s
                    <console type='pty'/>
                  </devices>
                %s
                </domain>
                """.formatted(xml(domainType), xml(request.name()), request.memoryMiB(), request.memoryMiB(), request.vcpus(),
                xml(architecture), xml(machine), cpu, xml(diskImagePath), cloudInitDisk, networkInterface, sshPortForward);
    }

    private String createCloudInitIso(StartVmRequest request) {
        if (request.sshPublicKey() == null || request.sshPublicKey().isBlank()) return null;
        if (!libvirtUri.startsWith("qemu:///")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "sshPublicKey provisioning requires the API to run on the QEMU host");
        }

        Path workDirectory = null;
        try {
            Files.createDirectories(cloudInitDirectory);
            workDirectory = Files.createTempDirectory("cloud-init-");
            Path userData = workDirectory.resolve("user-data");
            Path metaData = workDirectory.resolve("meta-data");
            Path iso = cloudInitIso(request.name());
            Files.deleteIfExists(iso);
            Files.writeString(userData, cloudInitUserData(request.sshPublicKey()));
            Files.writeString(metaData, "instance-id: " + request.name() + "\nlocal-hostname: " + request.name() + "\n");

            Process process = new ProcessBuilder("hdiutil", "makehybrid", "-o", iso.toString(), "-iso", "-joliet",
                    "-default-volume-name", "cidata", workDirectory.toString())
                    .redirectErrorStream(true)
                    .start();
            if (!process.waitFor(30, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "cloud-init ISO creation timed out");
            }
            if (process.exitValue() != 0) {
                throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                        "cloud-init ISO creation failed: " + new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
            }
            return iso.toString();
        } catch (IOException exception) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "could not create the cloud-init ISO", exception);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "cloud-init ISO creation was interrupted", exception);
        } finally {
            if (workDirectory != null) {
                try {
                    Files.deleteIfExists(workDirectory.resolve("user-data"));
                    Files.deleteIfExists(workDirectory.resolve("meta-data"));
                    Files.deleteIfExists(workDirectory);
                } catch (IOException ignored) {
                    // Temporary cloud-init input is safe to remove later if cleanup is interrupted.
                }
            }
        }
    }

    private Integer sshHostPort(StartVmRequest request) {
        if (request.sshPublicKey() == null || request.sshPublicKey().isBlank()) return null;
        return request.sshHostPort() == null ? 2222 : request.sshHostPort();
    }

    static String cloudInitUserData(String sshPublicKey) {
        return """
                #cloud-config
                ssh_pwauth: false
                ssh_authorized_keys:
                  - |
                    %s
                write_files:
                  - path: /opt/bootstrap/init.sh
                    permissions: '0700'
                    content: |
                      #!/bin/sh
                      set -eu
                      printf 'cloud-init init.sh completed\\n' > /var/lib/vm-bootstrap-demo.txt
                runcmd:
                  - /opt/bootstrap/init.sh
                """.formatted(sshPublicKey);
    }

    private Path cloudInitIso(String name) {
        return cloudInitDirectory.resolve(name + ".iso");
    }

    private void configureNativeLibraryPath() {
        // Homebrew installs libvirt outside macOS's default dynamic-library search path.
        if (System.getProperty("jna.library.path") == null) System.setProperty("jna.library.path", nativeLibraryPath);
    }

    private static void validName(String name) {
        if (!name.matches("[a-zA-Z0-9][a-zA-Z0-9-]{0,62}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid virtual machine name");
        }
    }

    private static String xml(String value) {
        return value.replace("&", "&amp;").replace("'", "&apos;").replace("<", "&lt;")
                .replace(">", "&gt;").replace("\"", "&quot;");
    }
}

package com.webapps.virtualization;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.TimeUnit;
import org.libvirt.Connect;
import org.libvirt.Domain;
import org.libvirt.LibvirtException;
import org.libvirt.StoragePool;
import org.libvirt.StorageVol;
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
    private final Path overlayDirectory;
    private final String storagePoolName;

    public VmService(@Value("${libvirt.uri}") String libvirtUri,
                     @Value("${libvirt.default-disk-image-path}") String defaultDiskImagePath,
                     @Value("${libvirt.architecture}") String architecture,
                     @Value("${libvirt.machine}") String machine,
                     @Value("${libvirt.domain-type}") String domainType,
                     @Value("${libvirt.native-library-path}") String nativeLibraryPath,
                     @Value("${libvirt.cloud-init-directory}") Path cloudInitDirectory,
                     @Value("${libvirt.overlay-directory}") Path overlayDirectory,
                     @Value("${libvirt.storage-pool}") String storagePoolName) {
        this.libvirtUri = libvirtUri;
        this.defaultDiskImagePath = defaultDiskImagePath;
        this.architecture = architecture;
        this.machine = machine;
        this.domainType = domainType;
        this.nativeLibraryPath = nativeLibraryPath;
        this.cloudInitDirectory = cloudInitDirectory;
        this.overlayDirectory = overlayDirectory;
        this.storagePoolName = storagePoolName;
    }

    public VmResponse defineAndStart(StartVmRequest request) {
        Connect connection = null;
        Domain domain = null;
        Path overlay = null;
        String cloudInitIso = null;
        try {
            Path baseImage = baseImagePath(request);
            configureNativeLibraryPath();

            // Open a writable connection to the configured QEMU/libvirt daemon.
            connection = new Connect(libvirtUri, false);
            overlay = createOverlayImage(connection, request.name(), baseImage);
            cloudInitIso = createCloudInitIso(request);
            Integer sshHostPort = sshHostPort(request);

            // Persist the generated domain definition before asking libvirt to boot it.
            domain = connection.domainDefineXML(
                    domainXml(request, overlay.toString(), architecture, machine, domainType, cloudInitIso, sshHostPort));
            domain.create();
            domain = null;
            return new VmResponse(request.name(), "running", libvirtUri, sshHostPort);
        } catch (LibvirtException exception) {
            cleanupPartialCreate(domain, overlay, cloudInitIso);
            // A libvirt or QEMU failure is outside the HTTP service and is reported as an upstream error.
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "libvirt could not define or start the virtual machine: " + exception.getMessage(), exception);
        } catch (RuntimeException exception) {
            cleanupPartialCreate(domain, overlay, cloudInitIso);
            throw exception;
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
            deleteOverlayImage(connection, name);
            Files.deleteIfExists(cloudInitIso(name));
        } catch (LibvirtException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "libvirt could not remove the virtual machine: " + exception.getMessage(), exception);
        } catch (IOException exception) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "could not remove generated VM resources", exception);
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

    static String domainXml(StartVmRequest request, String diskImagePath, String architecture, String machine,
                            String domainType, String cloudInitIso, Integer sshHostPort) {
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

    private Path baseImagePath(StartVmRequest request) {
        String configuredPath = request.diskImagePath() == null || request.diskImagePath().isBlank()
                ? defaultDiskImagePath
                : request.diskImagePath();
        Path baseImage = Path.of(configuredPath).toAbsolutePath().normalize();
        if (!Files.isRegularFile(baseImage) || !Files.isReadable(baseImage)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "base disk image is not readable");
        }
        return baseImage;
    }

    private Path createOverlayImage(Connect connection, String name, Path baseImage) throws LibvirtException {
        String volumeName = name + ".qcow2";
        try {
            Files.createDirectories(overlayDirectory);
        } catch (IOException exception) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "could not create the overlay directory", exception);
        }
        long virtualSize;
        try {
            virtualSize = qcow2VirtualSize(baseImage);
        } catch (IOException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "base disk image is not a valid qcow2 image", exception);
        }
        StoragePool pool = storagePool(connection);
        pool.refresh(0);
        for (String volume : pool.listVolumes()) {
            if (volume.equals(volumeName)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "overlay image already exists for the virtual machine");
            }
        }
        StorageVol volume = pool.storageVolCreateXML(overlayVolumeXml(volumeName, virtualSize, baseImage), 0);
        return Path.of(volume.getPath()).toAbsolutePath().normalize();
    }

    private StoragePool storagePool(Connect connection) throws LibvirtException {
        for (String name : connection.listStoragePools()) {
            if (storagePoolName.equals(name)) return connection.storagePoolLookupByName(name);
        }
        for (String name : connection.listDefinedStoragePools()) {
            if (storagePoolName.equals(name)) {
                StoragePool pool = connection.storagePoolLookupByName(name);
                pool.create(0);
                return pool;
            }
        }
        StoragePool pool = connection.storagePoolDefineXML("""
                <pool type='dir'>
                  <name>%s</name>
                  <target>
                    <path>%s</path>
                  </target>
                </pool>
                """.formatted(xml(storagePoolName), xml(overlayDirectory.toAbsolutePath().normalize().toString())), 0);
        pool.create(0);
        pool.setAutostart(1);
        return pool;
    }

    private void deleteOverlayImage(Connect connection, String name) throws LibvirtException, IOException {
        String volumeName = name + ".qcow2";
        for (String poolName : connection.listStoragePools()) {
            if (!storagePoolName.equals(poolName)) continue;
            StoragePool pool = connection.storagePoolLookupByName(poolName);
            pool.refresh(0);
            for (String volume : pool.listVolumes()) {
                if (volume.equals(volumeName)) {
                    pool.storageVolLookupByName(volumeName).delete(0);
                    return;
                }
            }
        }
        Files.deleteIfExists(overlayImage(name));
    }

    private static String overlayVolumeXml(String volumeName, long virtualSize, Path baseImage) {
        return """
                <volume>
                  <name>%s</name>
                  <capacity unit='bytes'>%d</capacity>
                  <target>
                    <format type='qcow2'/>
                  </target>
                  <backingStore>
                    <path>%s</path>
                    <format type='qcow2'/>
                  </backingStore>
                </volume>
                """.formatted(xml(volumeName), virtualSize, xml(baseImage.toString()));
    }

    static long qcow2VirtualSize(Path image) throws IOException {
        byte[] header = new byte[32];
        try (FileChannel channel = FileChannel.open(image, StandardOpenOption.READ)) {
            ByteBuffer buffer = ByteBuffer.wrap(header);
            while (buffer.hasRemaining() && channel.read(buffer) != -1) {
                // Read the fixed-size qcow2 header, which may arrive in more than one chunk.
            }
            if (buffer.position() < header.length) throw new IOException("qcow2 header is truncated");
        }
        ByteBuffer headerBuffer = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN);
        if (headerBuffer.getInt(0) != 0x514649fb) throw new IOException("base image is not a qcow2 image");
        long virtualSize = headerBuffer.getLong(24);
        if (virtualSize <= 0) throw new IOException("qcow2 image has an invalid virtual size");
        return virtualSize;
    }

    private void cleanupPartialCreate(Domain domain, Path overlay, String cloudInitIso) {
        if (domain != null) {
            try {
                if (domain.isActive() == 1) domain.destroy();
            } catch (LibvirtException ignored) {
                // The failed domain may already be stopped.
            }
            try {
                domain.undefine(UNDEFINE_ALL);
            } catch (LibvirtException ignored) {
                // Failed creation may leave the domain undefined already.
            }
        }
        deleteQuietly(overlay);
        if (cloudInitIso != null) deleteQuietly(Path.of(cloudInitIso));
    }

    private Path overlayImage(String name) {
        return overlayDirectory.resolve(name + ".qcow2").toAbsolutePath().normalize();
    }

    private static void deleteQuietly(Path path) {
        if (path == null) return;
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // Best-effort cleanup; the domain removal response still reports the primary operation.
        }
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

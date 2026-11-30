package com.webapps.virtualization;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record StartVmRequest(
        @NotBlank @Pattern(regexp = "[a-zA-Z0-9][a-zA-Z0-9-]{0,62}") String name,
        @Min(128) @Max(1048576) int memoryMiB,
        @Min(1) @Max(64) int vcpus,
        String diskImagePath,
        String networkName,
        @Pattern(regexp = "[^\\r\\n]+") @Size(max = 16384) String sshPublicKey,
        @Min(1024) @Max(65535) Integer sshHostPort) {
}

package com.webapps.virtualization;

public record VmResponse(String name, String state, String libvirtUri, Integer sshHostPort) {
}

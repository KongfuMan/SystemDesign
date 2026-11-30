package com.webapps.virtualization;

import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/vms")
public class VmController {
    private final VmService vmService;

    public VmController(VmService vmService) {
        this.vmService = vmService;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public VmResponse start(@Valid @RequestBody StartVmRequest request) {
        return vmService.defineAndStart(request);
    }

    @PostMapping("/{name}/shutdown")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public VmResponse shutdown(@PathVariable String name) {
        return vmService.shutdown(name);
    }

    @DeleteMapping("/{name}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void remove(@PathVariable String name) {
        vmService.remove(name);
    }
}

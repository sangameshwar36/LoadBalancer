package com.smartlb.gateway.server;

import com.smartlb.gateway.server.dto.BackendServerResponse;
import com.smartlb.gateway.server.dto.CreateBackendServerRequest;
import com.smartlb.gateway.server.dto.UpdateBackendServerRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/websites/{websiteId}/servers")
@RequiredArgsConstructor
public class BackendServerController {

    private final BackendServerService serverService;

    @PostMapping
    public ResponseEntity<BackendServerResponse> add(@PathVariable UUID websiteId,
                                                     @Valid @RequestBody CreateBackendServerRequest request) {
        BackendServerResponse body = serverService.add(websiteId, request);
        var location = ServletUriComponentsBuilder.fromCurrentRequest()
                .path("/{id}").buildAndExpand(body.id()).toUri();
        return ResponseEntity.created(location).body(body);
    }

    @GetMapping
    public List<BackendServerResponse> list(@PathVariable UUID websiteId) {
        return serverService.list(websiteId);
    }

    @GetMapping("/{serverId}")
    public BackendServerResponse get(@PathVariable UUID websiteId, @PathVariable UUID serverId) {
        return serverService.get(websiteId, serverId);
    }

    @PutMapping("/{serverId}")
    public BackendServerResponse update(@PathVariable UUID websiteId, @PathVariable UUID serverId,
                                        @Valid @RequestBody UpdateBackendServerRequest request) {
        return serverService.update(websiteId, serverId, request);
    }

    @DeleteMapping("/{serverId}")
    public ResponseEntity<Void> delete(@PathVariable UUID websiteId, @PathVariable UUID serverId) {
        serverService.delete(websiteId, serverId);
        return ResponseEntity.noContent().build();
    }
}

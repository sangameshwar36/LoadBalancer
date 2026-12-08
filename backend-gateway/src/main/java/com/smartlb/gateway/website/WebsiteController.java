package com.smartlb.gateway.website;

import com.smartlb.gateway.website.dto.CreateWebsiteRequest;
import com.smartlb.gateway.website.dto.UpdateWebsiteRequest;
import com.smartlb.gateway.website.dto.WebsiteDetailResponse;
import com.smartlb.gateway.website.dto.WebsiteSummaryResponse;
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
@RequestMapping("/api/websites")
@RequiredArgsConstructor
public class WebsiteController {

    private final WebsiteService websiteService;

    @PostMapping
    public ResponseEntity<WebsiteDetailResponse> create(@Valid @RequestBody CreateWebsiteRequest request) {
        WebsiteDetailResponse body = websiteService.create(request);
        var location = ServletUriComponentsBuilder.fromCurrentRequest()
                .path("/{id}").buildAndExpand(body.id()).toUri();
        return ResponseEntity.created(location).body(body);
    }

    @GetMapping
    public List<WebsiteSummaryResponse> list() {
        return websiteService.list();
    }

    @GetMapping("/{websiteId}")
    public WebsiteDetailResponse get(@PathVariable UUID websiteId) {
        return websiteService.get(websiteId);
    }

    @PutMapping("/{websiteId}")
    public WebsiteDetailResponse update(@PathVariable UUID websiteId,
                                        @Valid @RequestBody UpdateWebsiteRequest request) {
        return websiteService.update(websiteId, request);
    }

    @DeleteMapping("/{websiteId}")
    public ResponseEntity<Void> delete(@PathVariable UUID websiteId) {
        websiteService.delete(websiteId);
        return ResponseEntity.noContent().build();
    }
}
